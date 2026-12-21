package io.github.xblocker.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.*

class BlueVerifiedFilterTest {
    private fun webUser(
        handle: String = "blueuser",
        name: String = "Blue User",
        blue: Boolean = true,
        following: Boolean? = false,
        verifiedType: String = "",
        isSelf: Boolean = false,
    ): JSONObject {
        val legacy = JSONObject().put("name", name).put("screen_name", handle)
        if (following != null) legacy.put("following", following)
        if (verifiedType.isNotEmpty()) legacy.put("verified_type", verifiedType)
        return JSONObject().put("__typename", "User")
            .put("is_blue_verified", blue)
            .apply { if (isSelf) put("is_self", true) }
            .put("legacy", legacy)
    }

    private fun androidUser(
        handle: String = "androidblue",
        name: String = "Android Blue",
        blue: Boolean = true,
        following: Boolean? = false,
        verifiedType: String = "",
        camelCase: Boolean = false,
        wrappedVisibility: Boolean = false,
    ): JSONObject {
        val verification = JSONObject().apply {
            put(if (camelCase) "isBlueVerified" else "is_blue_verified", blue)
            if (verifiedType.isNotEmpty()) put(if (camelCase) "verifiedType" else "verified_type", verifiedType)
        }
        val perspectives = JSONObject().apply {
            if (following != null) put(if (camelCase) "is_following" else "following", following)
        }
        val user = JSONObject().put("__typename", "User")
            .put("core", JSONObject().put("name", name).put("screen_name", handle))
            .put("verification", verification)
            .put(if (camelCase) "relationshipPerspectives" else "relationship_perspectives", perspectives)
        return if (wrappedVisibility) JSONObject().put("__typename", "UserWithVisibilityResults").put("user", user) else user
    }

    private fun tweetObj(
        id: String,
        user: JSONObject,
        text: String = "hello",
        inReplyTo: String? = null,
        androidUserKey: Boolean = false,
    ): JSONObject {
        val legacy = JSONObject().put("full_text", text)
        if (inReplyTo != null) legacy.put("in_reply_to_status_id_str", inReplyTo)
        val userHolder = JSONObject().put("result", user)
        val core = JSONObject().put(if (androidUserKey) "user_result" else "user_results", userHolder)
        return JSONObject().put("__typename", "Tweet").put("rest_id", id)
            .put("legacy", legacy)
            .put("core", core)
    }

    private fun entry(
        tweet: JSONObject,
        id: String = tweet.optString("rest_id"),
        displayType: String? = null,
        socialContextRetweet: Boolean = false,
    ): JSONObject {
        val itemContent = JSONObject().put("tweet_results", JSONObject().put("result", tweet))
        if (displayType != null) itemContent.put("tweetDisplayType", displayType)
        if (socialContextRetweet) {
            itemContent.put("socialContext", JSONObject().put("generalContext", JSONObject().put("contextType", "Retweet")))
        }
        return JSONObject().put("entryId", "tweet-$id").put("content", JSONObject().put("itemContent", itemContent))
    }

    private fun conversationModule(id: String, vararg items: JSONObject): JSONObject =
        JSONObject().put("entryId", id).put("content", JSONObject().put("items", JSONArray(
            items.map { tweet ->
                JSONObject().put("entryId", "tweet-${tweet.optString("rest_id")}")
                    .put("item", JSONObject().put("itemContent", JSONObject().put("tweet_results", JSONObject().put("result", tweet))))
            }
        )))

    private fun envelope(vararg entries: JSONObject): String = JSONObject().put("data", JSONObject().put("home",
        JSONObject().put("timeline", JSONObject().put("instructions", JSONArray().put(JSONObject().put("entries", JSONArray(entries.toList()))))))).toString()

    private fun filter(settings: FilterSettings = FilterSettings(blockNonFollowedBlue = true, cloudEnabled = false)) =
        TimelineFilter(RuleEngine(settings, ""))

    @Test fun `blocks non-followed blue-verified posts and replies on web and android payloads`() {
        val webTop = tweetObj("1", webUser(handle = "wblue", blue = true, following = false))
        val androidReply = tweetObj("2", androidUser(handle = "ablue", blue = true, following = false), inReplyTo = "99", androidUserKey = true)
        val androidCamel = tweetObj("3", androidUser(handle = "cblue", blue = true, following = null, camelCase = true, wrappedVisibility = true), androidUserKey = true)
        val normal = tweetObj("4", webUser(handle = "normal", blue = false, following = false))

        val result = filter().filter(envelope(entry(webTop), entry(androidReply), entry(androidCamel), entry(normal)))
        assertEquals(setOf("wblue", "ablue", "cblue"), result.events.map { it.handle }.toSet())
        assertTrue(result.events.all { it.category == "蓝色认证" && it.reason == "未关注蓝色认证" && it.rule == "is_blue_verified" })
        assertEquals(3L, filter().also { it.filter(envelope(entry(webTop), entry(androidReply), entry(androidCamel), entry(normal))) }.stats.blueVerified.get())
        assertTrue(result.json.contains("\"tweet-4\""))
        assertFalse(result.json.contains("\"tweet-1\""))
    }

    @Test fun `preserves followed blue, non-blue, business, government, self, allowlisted, focal, and profile posts`() {
        val followedBlue = tweetObj("1", webUser(handle = "fblue", blue = true, following = true))
        val androidFollowed = tweetObj("2", androidUser(handle = "afblue", blue = true, following = true, camelCase = true), androidUserKey = true)
        val nonBlue = tweetObj("3", webUser(handle = "plain", blue = false, following = false))
        val business = tweetObj("4", webUser(handle = "biz", blue = true, following = false, verifiedType = "Business"))
        val government = tweetObj("5", androidUser(handle = "gov", blue = true, following = false, verifiedType = "Government"), androidUserKey = true)
        val selfTweet = tweetObj("6", webUser(handle = "me", blue = true, following = false, isSelf = true))
        val allowlisted = tweetObj("7", webUser(handle = "vip", blue = true, following = false))
        val focal = tweetObj("8", webUser(handle = "focal", blue = true, following = false))

        val input = envelope(
            entry(followedBlue), entry(androidFollowed), entry(nonBlue), entry(business),
            entry(government), entry(selfTweet), entry(allowlisted), entry(focal, displayType = "FocalTweet"),
        )
        val f = filter(FilterSettings(blockNonFollowedBlue = true, cloudEnabled = false, whitelist = setOf("@VIP")))
        val output = f.filter(input)
        assertTrue(output.events.isEmpty())
        assertEquals(input, output.json)

        val profile = JSONObject().put("data", JSONObject().put("user_result", JSONObject().put("result",
            JSONObject().put("timeline_response", JSONObject().put("timeline", JSONObject().put("instructions",
                JSONArray().put(JSONObject().put("entries", JSONArray().put(entry(tweetObj("9", webUser("stranger", blue = true, following = false))))))))))))
            .toString()
        assertEquals(profile, f.filter(profile, "UserTweets").json)
    }

    @Test fun `preserves reposts by followed users and blocks reposts by non-followed users`() {
        val strangerBlue = tweetObj("10", webUser(handle = "strangerblue", blue = true, following = false))
        val followedNormal = tweetObj("11", webUser(handle = "friend", blue = false, following = true))

        // Followed user retweeting non-followed blue via retweeted_status_result
        val rt1 = tweetObj("20", webUser(handle = "friend1", blue = false, following = true))
        rt1.getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result", strangerBlue))

        // Followed user retweeting non-followed blue via repostedStatusResults
        val rt2 = tweetObj("21", webUser(handle = "friend2", blue = true, following = true))
        rt2.getJSONObject("legacy").put("repostedStatusResults", JSONObject().put("result", strangerBlue))

        // Followed user retweeting non-followed blue via legacy retweeted_status
        val rt3 = tweetObj("22", webUser(handle = "friend3", blue = false, following = true))
        rt3.put("retweeted_status", strangerBlue)

        // SocialContext Retweet (non-followed original user, socialContext indicates a followed repost in feed)
        val rtSocial = entry(strangerBlue, id = "23", socialContextRetweet = true)

        // Android URT container social_context Retweet on entry.content.content
        val rtAndroidUrt = JSONObject().put("entry_id", "tweet-23b").put("content", JSONObject().put("content", JSONObject()
            .put("__typename", "TimelineTweet")
            .put("tweetResult", JSONObject().put("result", strangerBlue))
            .put("social_context", JSONObject().put("general_context", JSONObject().put("context_type", "Retweet")))))

        val keptInput = envelope(entry(rt1), entry(rt2), entry(rt3), rtSocial, rtAndroidUrt)
        assertEquals(keptInput, filter().filter(keptInput).json)

        // Non-followed user retweeting non-followed blue -> blocked, handle should be strangerblue
        val rtStranger = tweetObj("24", webUser(handle = "stranger2", blue = false, following = false))
        rtStranger.getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result", strangerBlue))

        // Non-followed blue retweeting followed user -> preserved
        val rtBlueOfFriend = tweetObj("25", webUser(handle = "randomblue", blue = true, following = false))
        rtBlueOfFriend.getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result", followedNormal))

        val out = filter().filter(envelope(entry(rtStranger), entry(rtBlueOfFriend)))
        assertEquals(1, out.events.size)
        assertEquals("strangerblue", out.events.single().handle)
        assertTrue(out.json.contains("\"tweet-25\""))
        assertFalse(out.json.contains("\"tweet-24\""))
    }

    @Test fun `preserves blue parent when followed user replies including multi-hop and fallback modules`() {
        val blueParent = tweetObj("100", webUser(handle = "blueparent", blue = true, following = false))
        val followedReply = tweetObj("101", webUser(handle = "myfriend", blue = false, following = true), inReplyTo = "100")
        val blueSpamReply = tweetObj("102", webUser(handle = "bluebot", blue = true, following = false), inReplyTo = "101")

        // Conversation module: blueParent <- followedReply, and blueSpamReply -> followedReply (must still be blocked!)
        val module = conversationModule("conversationthread-1", blueParent, followedReply, blueSpamReply)
        val outModule = filter().filter(envelope(module))
        assertEquals(listOf("bluebot"), outModule.events.map { it.handle })
        assertTrue(outModule.json.contains("\"100\""))
        assertTrue(outModule.json.contains("\"101\""))
        assertFalse(outModule.json.contains("\"102\""))

        // Multi-hop across top-level entries: blueA <- blueB <- followedC
        val blueA = tweetObj("200", webUser(handle = "bluea", blue = true, following = false))
        val blueB = tweetObj("201", webUser(handle = "blueb", blue = true, following = false), inReplyTo = "200")
        val followedC = tweetObj("202", webUser(handle = "friendc", blue = false, following = true), inReplyTo = "201")
        val blueUnrelated = tweetObj("203", webUser(handle = "unrelated", blue = true, following = false), inReplyTo = "202")
        val outFlat = filter().filter(envelope(entry(blueA), entry(blueB), entry(followedC), entry(blueUnrelated)))
        assertEquals(listOf("unrelated"), outFlat.events.map { it.handle })
        assertTrue(outFlat.json.contains("\"tweet-200\""))
        assertTrue(outFlat.json.contains("\"tweet-201\""))

        // Fallback conversation module without in_reply_to_status_id_str
        val fallbackParent = tweetObj("300", webUser(handle = "fallbackblue", blue = true, following = false))
        val fallbackFollowed = tweetObj("301", webUser(handle = "friendd", blue = false, following = true))
        val fallbackTrailingBlue = tweetObj("302", webUser(handle = "trailingblue", blue = true, following = false))
        val fallbackModule = conversationModule("conversation-fallback", fallbackParent, fallbackFollowed, fallbackTrailingBlue)
        val outFallback = filter().filter(envelope(fallbackModule))
        assertEquals(listOf("trailingblue"), outFallback.events.map { it.handle })
        assertTrue(outFallback.json.contains("\"300\""))
        assertTrue(outFallback.json.contains("\"301\""))

        // Ordering-derived exemption traverses explicit ancestors of the exempted tweet (A <- B <- followedNoMeta)
        val ancestorA = tweetObj("350", webUser(handle = "blueancestor", blue = true, following = false))
        val childB = tweetObj("351", webUser(handle = "bluechild", blue = true, following = false), inReplyTo = "350")
        val followedNoMeta = tweetObj("352", webUser(handle = "friendnometa", blue = false, following = true))
        val outChain = filter().filter(envelope(entry(ancestorA), conversationModule("conversation-chain", childB, followedNoMeta)))
        assertTrue(outChain.events.isEmpty(), outChain.events.toString())
        assertTrue(outChain.json.contains("\"tweet-350\""))
        assertTrue(outChain.json.contains("\"351\""))

        // Repost by unfollowed user of unfollowed blue status 360 is preserved when followed user replies to 360
        val origBlue = tweetObj("360", webUser(handle = "repostedblue", blue = true, following = false))
        val unfollowedRt = tweetObj("361", webUser(handle = "unfollowedrt", blue = false, following = false)).apply {
            getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result", origBlue))
        }
        val followedReplyToOrig = tweetObj("362", webUser(handle = "friendreply", blue = false, following = true), inReplyTo = "360")
        val rtInput = envelope(entry(unfollowedRt), entry(followedReplyToOrig))
        val outPreserveRt = filter().filter(rtInput)
        assertTrue(outPreserveRt.events.isEmpty(), outPreserveRt.events.toString())
        assertEquals(rtInput, outPreserveRt.json)
        val outNoPreserveRt = filter(FilterSettings(blockNonFollowedBlue = true, preserveFollowedBlueReplies = false, cloudEnabled = false)).filter(rtInput)
        assertEquals(listOf("repostedblue"), outNoPreserveRt.events.map { it.handle })

        // Followed user's reply embedded inside an unfollowed user's repost still seeds parent exemption
        val parentOfRtReply = tweetObj("370", webUser(handle = "parentofrtreply", blue = true, following = false))
        val followedReplyInner = tweetObj("371", webUser(handle = "friendinner", blue = false, following = true), inReplyTo = "370")
        val unfollowedRtOfFollowedReply = tweetObj("372", webUser(handle = "strangerrt", blue = false, following = false)).apply {
            getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result", followedReplyInner))
        }
        val rtReplyInput = envelope(entry(parentOfRtReply), entry(unfollowedRtOfFollowedReply))
        val outRtReply = filter().filter(rtReplyInput)
        assertTrue(outRtReply.events.isEmpty(), outRtReply.events.toString())
        assertEquals(rtReplyInput, outRtReply.json)

        // Non-conversation items module and known thread roots (conversation_id_str == id) never trigger positional exemption
        val unrelatedBlueRoot = tweetObj("380", webUser(handle = "unrelatedblueroot", blue = true, following = false)).apply {
            getJSONObject("legacy").put("conversation_id_str", "380")
        }
        val unrelatedReply = tweetObj("381", webUser(handle = "unrelatednormal", blue = false, following = false), inReplyTo = "999")
        val followedSeparateRoot = tweetObj("382", webUser(handle = "friendroot", blue = false, following = true)).apply {
            getJSONObject("legacy").put("conversation_id_str", "382")
        }
        val nonConvModule = conversationModule("module-mixed-1", unrelatedBlueRoot, unrelatedReply, followedSeparateRoot)
        val outNonConv = filter().filter(envelope(nonConvModule))
        assertEquals(listOf("unrelatedblueroot"), outNonConv.events.map { it.handle })
        assertFalse(outNonConv.json.contains("\"unrelatedblueroot\""))
        assertTrue(outNonConv.json.contains("\"friendroot\""))

        val blueRootInConv = tweetObj("390", webUser(handle = "bluerootinconv", blue = true, following = false)).apply {
            getJSONObject("legacy").put("conversation_id_str", "390")
        }
        val followedRootInConv = tweetObj("391", webUser(handle = "friendrootinconv", blue = false, following = true)).apply {
            getJSONObject("legacy").put("conversation_id_str", "391")
        }
        val outKnownRoot = filter().filter(envelope(conversationModule("conversation-known-root", blueRootInConv, followedRootInConv)))
        assertEquals(listOf("bluerootinconv"), outKnownRoot.events.map { it.handle })

        // Duplicate tweet copies merge ancestry metadata regardless of order (sparse direct copy before rich repost copy)
        val dupBlueParent = tweetObj("395", webUser(handle = "dupblueparent", blue = true, following = false))
        val dupFollowedSparse = tweetObj("396", webUser(handle = "dupfriend", blue = false, following = true))
        val dupFollowedRich = tweetObj("396", webUser(handle = "dupfriend", blue = false, following = true), inReplyTo = "395")
        val dupRt = tweetObj("397", webUser(handle = "duprt", blue = false, following = false)).apply {
            getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result", dupFollowedRich))
        }
        val dupForward = envelope(entry(dupBlueParent), entry(dupFollowedSparse), entry(dupRt))
        assertTrue(filter().filter(dupForward).events.isEmpty())
        val dupReverse = envelope(entry(dupBlueParent), entry(dupRt), entry(dupFollowedSparse))
        assertTrue(filter().filter(dupReverse).events.isEmpty())

        // Initial conversation module + separate moduleItems addition targeting the same moduleEntryId combine for positional exemption
        val splitParent = tweetObj("398", webUser(handle = "splitblueparent", blue = true, following = false))
        val splitFollowedNoMeta = tweetObj("399", webUser(handle = "splitfriend", blue = false, following = true))
        val splitEnvelope = JSONObject().put(
            "data",
            JSONObject().put(
                "home",
                JSONObject().put(
                    "timeline",
                    JSONObject().put(
                        "instructions",
                        JSONArray()
                            .put(JSONObject().put("entries", JSONArray().put(conversationModule("conversationthread-split", splitParent))))
                            .put(
                                JSONObject()
                                    .put("moduleEntryId", "conversationthread-split")
                                    .put(
                                        "moduleItems",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("entryId", "tweet-399")
                                                .put("item", JSONObject().put("itemContent", JSONObject().put("tweet_results", JSONObject().put("result", splitFollowedNoMeta)))),
                                        ),
                                    ),
                            ),
                    ),
                ),
            ),
        ).toString()
        val outSplit = filter().filter(splitEnvelope)
        assertTrue(outSplit.events.isEmpty(), outSplit.events.toString())
        assertTrue(outSplit.json.contains("\"splitblueparent\""))
        assertTrue(outSplit.json.contains("\"splitfriend\""))
    }

    @Test fun `preserves parent inside Android conversationComponents and when reply only sets conversation_id_str`() {
        // Android conversationComponents array inside itemContent
        val compParent = tweetObj("500", androidUser(handle = "compparent", blue = true, following = false), androidUserKey = true)
        val compFollowedReply = tweetObj("501", androidUser(handle = "compfriend", blue = false, following = true), inReplyTo = "500", androidUserKey = true)
        val compItem = JSONObject().put("entry_id", "conv-comp-1").put(
            "content",
            JSONObject().put(
                "itemContent",
                JSONObject().put(
                    "conversationComponents",
                    JSONArray(
                        listOf(compParent, compFollowedReply).map { t ->
                            JSONObject().put("conversationTweetComponent", JSONObject().put("tweet", JSONObject().put("tweetResult", JSONObject().put("result", t))))
                        },
                    ),
                ),
            ),
        )
        val unfollowedParent = tweetObj("510", androidUser(handle = "compunfollowed", blue = true, following = false), androidUserKey = true)
        val unfollowedReply = tweetObj("511", androidUser(handle = "compother", blue = false, following = false), inReplyTo = "510", androidUserKey = true)
        val unfollowedCompItem = JSONObject().put("entry_id", "conv-comp-2").put(
            "content",
            JSONObject().put(
                "itemContent",
                JSONObject().put(
                    "conversationComponents",
                    JSONArray(
                        listOf(unfollowedParent, unfollowedReply).map { t ->
                            JSONObject().put("conversationTweetComponent", JSONObject().put("tweet", JSONObject().put("tweetResult", JSONObject().put("result", t))))
                        },
                    ),
                ),
            ),
        )
        val outComp = filter().filter(envelope(compItem, unfollowedCompItem))
        assertEquals(listOf("compunfollowed"), outComp.events.map { it.handle })
        assertTrue(outComp.json.contains("\"conv-comp-1\""))
        assertTrue(outComp.json.contains("\"500\""))
        assertTrue(outComp.json.contains("\"501\""))
        // Only the matched unfollowed blue component is removed; the non-blue reply remains intact.
        assertFalse(outComp.json.contains("\"compunfollowed\""))
        assertTrue(outComp.json.contains("\"compother\""))
        assertTrue(outComp.json.contains("\"rest_id\":\"511\""))
        assertFalse(outComp.json.contains("\"rest_id\":\"510\""))

        // Deeply nested itemContent.content.content.conversationComponents also feeds exemption pre-scan
        val deepParent = tweetObj("520", androidUser(handle = "deepparent", blue = true, following = false), androidUserKey = true)
        val deepFollowedReply = tweetObj("521", androidUser(handle = "deepfriend", blue = false, following = true), inReplyTo = "520", androidUserKey = true)
        val deepCompItem = JSONObject().put("entry_id", "conv-comp-deep").put(
            "content",
            JSONObject().put(
                "itemContent",
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "content",
                        JSONObject().put(
                            "conversationComponents",
                            JSONArray(
                                listOf(deepParent, deepFollowedReply).map { t ->
                                    JSONObject().put("conversationTweetComponent", JSONObject().put("tweet", JSONObject().put("tweetResult", JSONObject().put("result", t))))
                                },
                            ),
                        ),
                    ),
                ),
            ),
        )
        val outDeep = filter().filter(envelope(deepCompItem))
        assertTrue(outDeep.events.isEmpty(), outDeep.events.toString())
        assertTrue(outDeep.json.contains("\"deepparent\""))
        assertTrue(outDeep.json.contains("\"deepfriend\""))

        // Flat entries where followed reply only carries conversation_id_str pointing to root (no in_reply_to_status_id_str)
        val convRoot = tweetObj("600", webUser(handle = "convroot", blue = true, following = false))
        val followedConvReply = tweetObj("601", webUser(handle = "convfriend", blue = false, following = true)).apply {
            getJSONObject("legacy").put("conversation_id_str", "600")
        }
        val strangerConvBlueReply = tweetObj("602", webUser(handle = "convstrangerblue", blue = true, following = false)).apply {
            getJSONObject("legacy").put("conversation_id_str", "600")
        }
        val outConv = filter().filter(envelope(entry(convRoot), entry(followedConvReply), entry(strangerConvBlueReply)))
        assertEquals(listOf("convstrangerblue"), outConv.events.map { it.handle })
        assertTrue(outConv.json.contains("\"tweet-600\""))
        assertTrue(outConv.json.contains("\"tweet-601\""))
    }

    @Test fun `filters each component inside Android conversationComponents for blue, name-char, language, and keyword rules`() {
        fun compEntry(entryId: String, vararg tweets: JSONObject): JSONObject =
            JSONObject().put("entry_id", entryId).put(
                "content",
                JSONObject().put(
                    "itemContent",
                    JSONObject().put(
                        "conversationComponents",
                        JSONArray(
                            tweets.map { t ->
                                JSONObject().put(
                                    "conversationTweetComponent",
                                    JSONObject().put("tweet", JSONObject().put("tweetResult", JSONObject().put("result", t))),
                                )
                            },
                        ),
                    ),
                ),
            )

        // Normal first tweet followed by unfollowed blue reply -> removes only the trailing blue reply
        val normalParent = tweetObj("700", androidUser(handle = "normalparent", blue = false, following = false), androidUserKey = true)
        val trailingBlueReply = tweetObj("701", androidUser(handle = "trailingblue", blue = true, following = false), inReplyTo = "700", androidUserKey = true)
        val blueFollowedParent = tweetObj("710", androidUser(handle = "exemptparent", blue = true, following = false), androidUserKey = true)
        val followedReply = tweetObj("711", androidUser(handle = "myfriend", blue = false, following = true), inReplyTo = "710", androidUserKey = true)
        val trailingBlueAfterFollowed = tweetObj("712", androidUser(handle = "bluebot", blue = true, following = false), inReplyTo = "711", androidUserKey = true)
        val allBlueA = tweetObj("720", androidUser(handle = "allblue1", blue = true, following = false), androidUserKey = true)
        val allBlueB = tweetObj("721", androidUser(handle = "allblue2", blue = true, following = false), inReplyTo = "720", androidUserKey = true)

        val outBlue = filter().filter(
            envelope(
                compEntry("conv-normal-then-blue", normalParent, trailingBlueReply),
                compEntry("conv-exempt-plus-blue", blueFollowedParent, followedReply, trailingBlueAfterFollowed),
                compEntry("conv-all-blue", allBlueA, allBlueB),
            ),
        )
        assertEquals(setOf("trailingblue", "bluebot", "allblue1", "allblue2"), outBlue.events.map { it.handle }.toSet())
        assertTrue(outBlue.json.contains("\"700\""))
        assertFalse(outBlue.json.contains("\"701\""))
        assertTrue(outBlue.json.contains("\"710\""))
        assertTrue(outBlue.json.contains("\"711\""))
        assertFalse(outBlue.json.contains("\"712\""))
        assertFalse(outBlue.json.contains("\"conv-all-blue\""))

        // Non-first components matched by name symbols, language filter, and keyword rules
        val cleanFirst = tweetObj("800", androidUser(handle = "cleanuser", name = "Clean", blue = false, following = false), text = "hello", androidUserKey = true).apply {
            getJSONObject("legacy").put("lang", "zh")
        }
        val symbolSecond = tweetObj("801", androidUser(handle = "symuser", name = "★Spammer", blue = false, following = false), text = "ok", inReplyTo = "800", androidUserKey = true).apply {
            getJSONObject("legacy").put("lang", "zh")
        }
        val langThird = tweetObj("802", androidUser(handle = "enuser", name = "Plain", blue = false, following = false), text = "Hello world", inReplyTo = "800", androidUserKey = true).apply {
            getJSONObject("legacy").put("lang", "en")
        }
        val keywordFourth = tweetObj("803", androidUser(handle = "kwuser", name = "Plain", blue = false, following = false), text = "badword here", inReplyTo = "800", androidUserKey = true).apply {
            getJSONObject("legacy").put("lang", "zh")
        }
        val multiRuleFilter = TimelineFilter(
            RuleEngine(
                FilterSettings(
                    cloudEnabled = false,
                    customRules = "badword",
                    blockNameChars = true,
                    nameCharSymbols = setOf("★"),
                    blockLanguages = true,
                    blockedLanguages = setOf("en"),
                ),
                "",
            ),
        )
        val outMulti = multiRuleFilter.filter(envelope(compEntry("conv-multi", cleanFirst, symbolSecond, langThird, keywordFourth)))
        assertEquals(setOf("symuser", "enuser", "kwuser"), outMulti.events.map { it.handle }.toSet())
        assertTrue(outMulti.json.contains("\"800\""))
        assertFalse(outMulti.json.contains("\"801\""))
        assertFalse(outMulti.json.contains("\"802\""))
        assertFalse(outMulti.json.contains("\"803\""))

        // Single focal tweet + cursor inside conversationComponents preserves enclosing FocalTweet context
        val focalBlue = tweetObj("810", androidUser(handle = "focalwithcursor", blue = true, following = false), androidUserKey = true)
        val focalWithCursor = JSONObject().put("entry_id", "conv-focal-cursor").put(
            "content",
            JSONObject().put(
                "itemContent",
                JSONObject().put("tweetDisplayType", "FocalTweet").put(
                    "conversationComponents",
                    JSONArray()
                        .put(JSONObject().put("conversationTweetComponent", JSONObject().put("tweet", JSONObject().put("tweetResult", JSONObject().put("result", focalBlue)))))
                        .put(JSONObject().put("cursorType", "ShowMore")),
                ),
            ),
        )
        val outFocalCursor = filter().filter(envelope(focalWithCursor))
        assertTrue(outFocalCursor.events.isEmpty(), outFocalCursor.events.toString())
        assertTrue(outFocalCursor.json.contains("\"focalwithcursor\""))

        // Outer Retweet socialContext applies only to the owning primary component, not later blue replies
        val rtRootBlue = tweetObj("820", androidUser(handle = "rtrootblue", blue = true, following = false), androidUserKey = true)
        val nonRtBlueReply = tweetObj("821", androidUser(handle = "nonrtbluereply", blue = true, following = false), inReplyTo = "820", androidUserKey = true)
        val rtOuterConv = JSONObject().put("entry_id", "conv-rt-outer").put(
            "content",
            JSONObject().put(
                "itemContent",
                JSONObject()
                    .put("socialContext", JSONObject().put("generalContext", JSONObject().put("contextType", "Retweet")))
                    .put(
                        "conversationComponents",
                        JSONArray(
                            listOf(rtRootBlue, nonRtBlueReply).map { t ->
                                JSONObject().put(
                                    "conversationTweetComponent",
                                    JSONObject().put("tweet", JSONObject().put("tweetResult", JSONObject().put("result", t))),
                                )
                            },
                        ),
                    ),
            ),
        )
        val outRtOuter = filter().filter(envelope(rtOuterConv))
        assertEquals(listOf("nonrtbluereply"), outRtOuter.events.map { it.handle })
        assertTrue(outRtOuter.json.contains("\"rtrootblue\""))
        assertFalse(outRtOuter.json.contains("\"nonrtbluereply\""))

        // Wrapper-level Retweet socialContext and FocalTweet on itemContent.content are inherited by the owning component
        val nestedRtBlue = tweetObj("830", androidUser(handle = "nestedrtblue", blue = true, following = false), androidUserKey = true)
        val nestedRtReply = tweetObj("831", androidUser(handle = "nestedrtreply", blue = true, following = false), inReplyTo = "830", androidUserKey = true)
        val nestedRtEntry = JSONObject().put("entry_id", "conv-nested-rt").put(
            "content",
            JSONObject().put(
                "itemContent",
                JSONObject().put(
                    "content",
                    JSONObject()
                        .put("socialContext", JSONObject().put("generalContext", JSONObject().put("contextType", "Retweet")))
                        .put(
                            "conversationComponents",
                            JSONArray(
                                listOf(nestedRtBlue, nestedRtReply).map { t ->
                                    JSONObject().put("conversationTweetComponent", JSONObject().put("tweet", JSONObject().put("tweetResult", JSONObject().put("result", t))))
                                },
                            ),
                        ),
                ),
            ),
        )
        val nestedFocalBlue = tweetObj("832", androidUser(handle = "nestedfocalblue", blue = true, following = false), androidUserKey = true)
        val nestedFocalEntry = JSONObject().put("entry_id", "conv-nested-focal").put(
            "content",
            JSONObject().put(
                "itemContent",
                JSONObject().put(
                    "content",
                    JSONObject()
                        .put("tweetDisplayType", "FocalTweet")
                        .put(
                            "conversationComponents",
                            JSONArray()
                                .put(JSONObject().put("conversationTweetComponent", JSONObject().put("tweet", JSONObject().put("tweetResult", JSONObject().put("result", nestedFocalBlue)))))
                                .put(JSONObject().put("cursorType", "ShowMore")),
                        ),
                ),
            ),
        )
        val outNestedCtx = filter().filter(envelope(nestedRtEntry, nestedFocalEntry))
        assertEquals(listOf("nestedrtreply"), outNestedCtx.events.map { it.handle })
        assertTrue(outNestedCtx.json.contains("\"nestedrtblue\""))
        assertFalse(outNestedCtx.json.contains("\"nestedrtreply\""))
        assertTrue(outNestedCtx.json.contains("\"nestedfocalblue\""))
    }

    @Test fun `quote tweet by followed user of non-followed blue is preserved`() {
        val quotedBlue = tweetObj("400", webUser(handle = "quotedblue", blue = true, following = false))
        val followedQuote = tweetObj("401", webUser(handle = "friend", blue = false, following = true))
        followedQuote.put("quoted_status_result", JSONObject().put("result", quotedBlue))
        val input = envelope(entry(followedQuote))
        assertEquals(input, filter().filter(input).json)
    }

    @Test fun `blockNonFollowedBlueReplies controls replies while preserving top-level and non-followed repost blocking`() {
        val blueTop = tweetObj("1", webUser(handle = "bluetop", blue = true, following = false))
        val blueReply = tweetObj("2", webUser(handle = "bluereply", blue = true, following = false), inReplyTo = "99")
        val strangerBlue = tweetObj("3", webUser(handle = "strangerblue", blue = true, following = false))
        val nonFollowedRepost = tweetObj("4", webUser(handle = "stranger", blue = false, following = false))
        nonFollowedRepost.getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result", strangerBlue))

        val input = envelope(entry(blueTop), entry(blueReply), entry(nonFollowedRepost))
        val keepReplies = filter(FilterSettings(blockNonFollowedBlue = true, blockNonFollowedBlueReplies = false, cloudEnabled = false)).filter(input)
        assertEquals(setOf("bluetop", "strangerblue"), keepReplies.events.map { it.handle }.toSet())
        assertTrue(keepReplies.json.contains("\"tweet-2\""))

        val blockAll = filter(FilterSettings(blockNonFollowedBlue = true, blockNonFollowedBlueReplies = true, cloudEnabled = false)).filter(input)
        assertEquals(setOf("bluetop", "bluereply", "strangerblue"), blockAll.events.map { it.handle }.toSet())
        assertFalse(blockAll.json.contains("\"tweet-2\""))
    }

    @Test fun `blockNonFollowedBlueReplies false preserves metadata-free replies in conversation modules and conversationComponents`() {
        val keepRepliesFilter = filter(FilterSettings(blockNonFollowedBlue = true, blockNonFollowedBlueReplies = false, cloudEnabled = false))
        val blockRepliesFilter = filter(FilterSettings(blockNonFollowedBlue = true, blockNonFollowedBlueReplies = true, cloudEnabled = false))

        // Conversation module without in_reply_to_status_id_str / conversation_id_str
        val modRoot = tweetObj("900", webUser(handle = "modroot", blue = false, following = false))
        val modBlueChild = tweetObj("901", webUser(handle = "modbluechild", blue = true, following = false))
        val modBlueRoot = tweetObj("902", webUser(handle = "modblueroot", blue = true, following = false))
        val modBlueSecondChild = tweetObj("903", webUser(handle = "modbluechild2", blue = true, following = false))
        val modInput = envelope(
            conversationModule("conversation-nometa-1", modRoot, modBlueChild),
            conversationModule("conversation-nometa-2", modBlueRoot, modBlueSecondChild),
        )
        val outKeepMod = keepRepliesFilter.filter(modInput)
        assertEquals(listOf("modblueroot"), outKeepMod.events.map { it.handle })
        assertTrue(outKeepMod.json.contains("\"modroot\""))
        assertTrue(outKeepMod.json.contains("\"modbluechild\""))
        assertFalse(outKeepMod.json.contains("\"modblueroot\""))
        assertTrue(outKeepMod.json.contains("\"modbluechild2\""))

        val outBlockMod = blockRepliesFilter.filter(modInput)
        assertEquals(setOf("modbluechild", "modblueroot", "modbluechild2"), outBlockMod.events.map { it.handle }.toSet())

        // Android conversationComponents without reply/conversation IDs
        fun compEntry(entryId: String, vararg tweets: JSONObject): JSONObject =
            JSONObject().put("entry_id", entryId).put(
                "content",
                JSONObject().put(
                    "itemContent",
                    JSONObject().put(
                        "conversationComponents",
                        JSONArray(
                            tweets.map { t ->
                                JSONObject().put(
                                    "conversationTweetComponent",
                                    JSONObject().put("tweet", JSONObject().put("tweetResult", JSONObject().put("result", t))),
                                )
                            },
                        ),
                    ),
                ),
            )

        val compRoot = tweetObj("910", androidUser(handle = "comproot", blue = false, following = false), androidUserKey = true)
        val compBlueChild = tweetObj("911", androidUser(handle = "compbluechild", blue = true, following = false), androidUserKey = true)
        val compBlueRoot = tweetObj("912", androidUser(handle = "compblueroot", blue = true, following = false), androidUserKey = true)
        val compBlueSecondChild = tweetObj("913", androidUser(handle = "compbluechild2", blue = true, following = false), androidUserKey = true)
        val compInput = envelope(
            compEntry("conv-comp-nometa-1", compRoot, compBlueChild),
            compEntry("conv-comp-nometa-2", compBlueRoot, compBlueSecondChild),
        )
        val outKeepComp = keepRepliesFilter.filter(compInput)
        assertEquals(listOf("compblueroot"), outKeepComp.events.map { it.handle })
        assertTrue(outKeepComp.json.contains("\"comproot\""))
        assertTrue(outKeepComp.json.contains("\"compbluechild\""))
        assertFalse(outKeepComp.json.contains("\"compblueroot\""))
        assertTrue(outKeepComp.json.contains("\"compbluechild2\""))

        val outBlockComp = blockRepliesFilter.filter(compInput)
        assertEquals(setOf("compbluechild", "compblueroot", "compbluechild2"), outBlockComp.events.map { it.handle }.toSet())
    }

    @Test fun `preserveFollowedBlueReplies controls followed-reply exemption without affecting followed reposts`() {
        val blueParent = tweetObj("100", webUser(handle = "blueparent", blue = true, following = false))
        val followedReply = tweetObj("101", webUser(handle = "myfriend", blue = false, following = true), inReplyTo = "100")
        val blueOriginal = tweetObj("102", webUser(handle = "blueorig", blue = true, following = false))
        val followedRepost = tweetObj("103", webUser(handle = "myfriend2", blue = false, following = true))
        followedRepost.getJSONObject("legacy").put("retweeted_status_result", JSONObject().put("result", blueOriginal))

        val input = envelope(conversationModule("conversationthread-1", blueParent, followedReply), entry(followedRepost))

        val preserveOff = filter(FilterSettings(blockNonFollowedBlue = true, preserveFollowedBlueReplies = false, cloudEnabled = false)).filter(input)
        assertEquals(listOf("blueparent"), preserveOff.events.map { it.handle })
        assertTrue(preserveOff.json.contains("\"tweet-103\""))
        assertTrue(preserveOff.json.contains("\"101\""))

        val preserveOn = filter(FilterSettings(blockNonFollowedBlue = true, preserveFollowedBlueReplies = true, cloudEnabled = false)).filter(input)
        assertTrue(preserveOn.events.isEmpty())
        assertEquals(input, preserveOn.json)
    }

    @Test fun `config defaults off, reply switches default on, roundtrips, and respects master switch`() {
        val defaults = FilterSettings()
        assertFalse(defaults.blockNonFollowedBlue)
        assertTrue(defaults.blockNonFollowedBlueReplies)
        assertTrue(defaults.preserveFollowedBlueReplies)
        val decodedOld = ConfigCodec.decode(JSONObject("""{"enabled":true}"""))
        assertFalse(decodedOld.blockNonFollowedBlue)
        assertTrue(decodedOld.blockNonFollowedBlueReplies)
        assertTrue(decodedOld.preserveFollowedBlueReplies)
        for (enabled in listOf(false, true)) {
            for (blockReplies in listOf(false, true)) {
                for (preserveReplies in listOf(false, true)) {
                    val settings = FilterSettings(
                        blockNonFollowedBlue = enabled,
                        blockNonFollowedBlueReplies = blockReplies,
                        preserveFollowedBlueReplies = preserveReplies,
                    )
                    assertEquals(settings, ConfigCodec.decode(ConfigCodec.encode(settings)))
                }
            }
        }
        val input = envelope(entry(tweetObj("1", webUser(handle = "blue", blue = true, following = false))))
        assertEquals(input, filter(FilterSettings(enabled = false, blockNonFollowedBlue = true)).filter(input).json)
    }
}

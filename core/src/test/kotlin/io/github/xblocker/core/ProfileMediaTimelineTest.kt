package io.github.xblocker.core

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileMediaTimelineTest {
    private fun image(id: String, url: String, allow: Boolean = true) = """
        {"media_id":"$id","media_results":{"result":{"__typename":"ApiMedia","media_id":"$id",
        "media_info":{"__typename":"ApiImage","original_img_url":"$url"},
        "allow_download_status":{"allow_download":$allow}}}}
    """.trimIndent()

    private fun video(id: String, variants: String) = """
        {"media_id":"$id","media_results":{"result":{"__typename":"ApiMedia","media_id":"$id",
        "media_info":{"__typename":"ApiVideo","variants":$variants}}}}
    """.trimIndent()

    private fun tweet(id: String, vararg media: String) =
        """{"__typename":"Tweet","rest_id":"$id","media_entities":[${media.joinToString(",")}]}"""

    private fun entry(id: String, tweet: String) = """
        {"entry_id":"tweet-$id","content":{"__typename":"TimelineTimelineItem","itemContent":
        {"__typename":"TimelineTweet","tweet_results":{"result":$tweet}}}}
    """.trimIndent()

    private fun cursor(value: String) =
        """{"entry_id":"cursor-bottom-$value","content":{"__typename":"TimelineTimelineCursor","cursor_type":"Bottom","value":"$value"}}"""

    private fun page(vararg entries: String, terminate: Boolean = false): String {
        val tail = if (terminate) """,{"__typename":"TimelineTerminateTimeline","direction":"Bottom"}""" else ""
        return """{"data":{"user_result":{"result":{"__typename":"User","rest_id":"9","timeline_response":
            {"timeline":{"id":"x","instructions":[{"__typename":"TimelineAddEntries",
            "entries":[${entries.joinToString(",")}]}$tail]}}}}}}"""
    }

    private val mp4 = """[
        {"content_type":"video/mp4","bit_rate":320000,"url":"https://video.twimg.com/a/320.mp4?tag=1"},
        {"content_type":"video/mp4","bit_rate":1280000,"url":"https://video.twimg.com/a/1280.mp4?tag=1"},
        {"content_type":"application/x-mpegURL","url":"https://video.twimg.com/a/playlist.m3u8"}
    ]"""

    @Test fun `parses image video and best mp4 with bottom cursor`() {
        val parsed = ProfileMediaParser.parse(page(
            entry("100", tweet("100", image("200", "https://pbs.twimg.com/media/abc?format=jpg&name=small"),
                video("201", mp4))),
            cursor("CUR1"),
        ))
        assertTrue(parsed.recognized)
        assertEquals(1, parsed.tweetCount)
        assertEquals("CUR1", parsed.nextCursor)
        assertEquals(2, parsed.items.size)
        val photo = parsed.items.first { it.mediaId == "200" }
        assertEquals("image", photo.type)
        assertEquals("https://pbs.twimg.com/media/abc?format=jpg&name=orig", photo.url)
        assertEquals("100", photo.tweetId)
        val clip = parsed.items.first { it.mediaId == "201" }
        assertEquals("video", clip.type)
        assertEquals("https://video.twimg.com/a/1280.mp4?tag=1", clip.url)
    }

    @Test fun `visibility wrapper modules and termination are handled`() {
        val wrapped = """
            {"entry_id":"tweet-300","content":{"__typename":"TimelineTimelineItem","itemContent":
            {"__typename":"TimelineTweet","tweet_results":{"result":{"__typename":"TweetWithVisibilityResults",
            "tweet":${tweet("300", image("301", "https://pbs.twimg.com/media/x?format=png"))}}}}}}
        """.trimIndent()
        val module = """
            {"entry_id":"module-1","content":{"__typename":"TimelineTimelineModule","items":[
            {"entry_id":"module-item-1","item":{"itemContent":{"__typename":"TimelineTweet",
            "tweet_results":{"result":${tweet("400", video("401", mp4))}}}}}]}}
        """.trimIndent()
        val parsed = ProfileMediaParser.parse(page(wrapped, module, terminate = true))
        assertTrue(parsed.terminated)
        assertNull(parsed.nextCursor)
        assertEquals(setOf("301", "401"), parsed.items.map { it.mediaId }.toSet())
    }

    @Test fun `unavailable and disallowed media are skipped or flagged`() {
        val restricted = """
            {"entry_id":"tweet-500","content":{"__typename":"TimelineTimelineItem","itemContent":
            {"__typename":"TimelineTweet","tweet_results":{"result":{"__typename":"Tweet","rest_id":"500",
            "media_entities":[
              {"media_id":"501","media_results":{"result":{"media_id":"501",
                "media_info":{"__typename":"ApiImage","original_img_url":"https://pbs.twimg.com/media/r?format=jpg"},
                "media_availability_v2":{"status":"CopyrightViolation"}}}},
              {"media_id":"502","media_results":{"result":{"media_id":"502",
                "media_info":{"__typename":"ApiImage","original_img_url":"https://pbs.twimg.com/media/a?format=jpg"},
                "allow_download_status":{"allow_download":false}}}}
            ]}}}}}
        """.trimIndent()
        val parsed = ProfileMediaParser.parse(page(restricted))
        assertEquals(1, parsed.items.size)
        assertEquals("502", parsed.items.single().mediaId)
        assertFalse(parsed.items.single().allowDownload)
        assertEquals(1, parsed.skipped)
    }

    @Test fun `malformed or unrelated json is not recognized`() {
        assertFalse(ProfileMediaParser.parse("not json").recognized)
        assertFalse(ProfileMediaParser.parse("""{"data":{"unexpected":{}}}""").recognized)
        assertFalse(ProfileMediaParser.parse("""{"errors":[{"message":"x"}]}""").recognized)
    }

    @Test fun `run deduplicates and enforces caps`() {
        val first = ProfileMediaParser.parse(page(entry("1", tweet("1", image("2", "https://pbs.twimg.com/media/a?format=jpg"))), cursor("C1")))
        val second = ProfileMediaParser.parse(page(entry("1", tweet("1", image("2", "https://pbs.twimg.com/media/a?format=jpg"))), cursor("C2")))
        val run = ProfileMediaRun(maxPages = 2, maxMedia = 10)
        assertEquals(1, run.accept(first).size)
        assertTrue(run.accept(second).isEmpty())
        assertEquals(1, run.duplicates)
        assertTrue(run.done)
        assertTrue(run.capped)
    }

    @Test fun `photo normalization rejects foreign or invalid urls`() {
        assertNull(ProfileMediaParser.normalizePhoto("https://evil.test/media/a.jpg"))
        assertNull(ProfileMediaParser.normalizePhoto("http://pbs.twimg.com/media/a.jpg"))
        assertEquals("https://pbs.twimg.com/media/a?format=gif&name=orig",
            ProfileMediaParser.normalizePhoto("https://pbs.twimg.com/media/a.gif?name=small"))
        assertNotNull(ProfileMediaParser.normalizePhoto("https://pbs.twimg.com/media/a?format=webp&name=small"))
    }

    @Test fun `wrapped bottom cursor and camelCase moduleItems are parsed`() {
        val wrappedCursor = """
            {"entry_id":"cursor-bottom-99","content":{"__typename":"TimelineTimelineItem",
            "content":{"__typename":"TimelineTimelineCursor","cursor_type":"Bottom","value":"CUR_WRAP"}}}
        """.trimIndent()
        val json = """{"data":{"user_result":{"result":{"__typename":"User","rest_id":"9","profile_timeline_v2":
            {"timeline":{"id":"x","instructions":[
              {"__typename":"TimelineAddToModule","moduleItems":[
                {"entryId":"mod-1","item":{"content":{"__typename":"TimelineTweet",
                  "tweet_results":{"result":${tweet("600", image("601", "https://pbs.twimg.com/media/m?format=jpg"))}}}}}
              ]},
              {"__typename":"TimelineAddEntries","entries":[$wrappedCursor]}
            ]}}}}}}"""
        val parsed = ProfileMediaParser.parse(json)
        assertTrue(parsed.recognized)
        assertEquals("CUR_WRAP", parsed.nextCursor)
        assertEquals(listOf("601"), parsed.items.map { it.mediaId })
        assertEquals(setOf("600"), parsed.tweetIds)
    }

    @Test fun `posts timeline defaults to owner original posts and skips reposts quotes other authors and ads`() {
        val ownOriginal = """
            {"entry_id":"tweet-700","content":{"__typename":"TimelineTimelineItem","content":
            {"__typename":"TimelineTweet","tweet_results":{"result":{"__typename":"Tweet","rest_id":"700",
            "core":{"user_results":{"result":{"rest_id":"9"}}},
            "media_entities":[${image("701", "https://pbs.twimg.com/media/own?format=jpg")}],
            "quotedPostResults":{"result":{"__typename":"Tweet","rest_id":"702",
              "core":{"user_results":{"result":{"rest_id":"88"}}},
              "media_entities":[${image("703", "https://pbs.twimg.com/media/quoted?format=jpg")}]}}}}}}}
        """.trimIndent()
        val repost = """
            {"entry_id":"tweet-710","content":{"__typename":"TimelineTimelineItem","content":
            {"__typename":"TimelineTweet","social_context":{"__typename":"TimelineGeneralContext","context_type":"Retweet"},
            "tweet_results":{"result":{"__typename":"Tweet","rest_id":"710",
            "core":{"user_results":{"result":{"rest_id":"9"}}},
            "legacy":{"repostedStatusResults":{"result":{"__typename":"Tweet","rest_id":"711",
              "core":{"user_results":{"result":{"rest_id":"77"}}},
              "media_entities":[${video("712", mp4)}],
              "quotedPostResults":{"result":{"__typename":"Tweet","rest_id":"713",
                "core":{"user_results":{"result":{"rest_id":"66"}}},
                "media_entities":[${image("714", "https://pbs.twimg.com/media/rtq?format=png")}]}}}}}}}}}}
        """.trimIndent()
        val otherInThread = """
            {"entry_id":"tweet-720","content":{"__typename":"TimelineTimelineItem","content":
            {"__typename":"TimelineTweet","tweet_results":{"result":{"__typename":"Tweet","rest_id":"720",
            "core":{"user_results":{"result":{"rest_id":"55"}}},
            "media_entities":[${image("721", "https://pbs.twimg.com/media/other?format=jpg")}]}}}}}
        """.trimIndent()
        val promoted = """
            {"entry_id":"promoted-tweet-730","content":{"__typename":"TimelineTimelineItem","content":
            {"__typename":"TimelineTweet","promoted_metadata":{"impression_id":"ad1"},
            "tweet_results":{"result":{"__typename":"Tweet","rest_id":"730",
            "core":{"user_results":{"result":{"rest_id":"9"}}},
            "media_entities":[${image("731", "https://pbs.twimg.com/media/ad?format=jpg")}]}}}}}
        """.trimIndent()
        val rtbAd = """
            {"entry_id":"ad-732","content":{"__typename":"TimelineTimelineItem","content":
            {"__typename":"TimelineRtbImageAd","rtb_promoted_metadata":{"impression_id":"ad2"}}}}
        """.trimIndent()
        val article = """
            {"entry_id":"tweet-740","content":{"__typename":"TimelineTimelineItem","content":
            {"__typename":"TimelineTweet","tweet_results":{"result":{"__typename":"Tweet","rest_id":"740",
            "core":{"user_results":{"result":{"rest_id":"9"}}},
            "article":{"article_results":{"result":{"rest_id":"a1","cover_media_results":
              {"result":{"__typename":"ApiMedia","media_id":"741",
                "media_info":{"__typename":"ApiImage","original_img_url":"https://pbs.twimg.com/media/cover?format=jpg"}}}}}}}}}}}
        """.trimIndent()
        val json = page(ownOriginal, repost, otherInThread, promoted, rtbAd, article)

        val ownOnly = ProfileMediaParser.parse(json, options = ProfileMediaParseOptions(ownerUserId = "9", includeRepostsAndQuotes = false))
        assertEquals(setOf("701", "741"), ownOnly.items.map { it.mediaId }.toSet())
        assertTrue("710" in ownOnly.tweetIds)
        assertFalse("730" in ownOnly.tweetIds)

        val withReposts = ProfileMediaParser.parse(json, options = ProfileMediaParseOptions(ownerUserId = "9", includeRepostsAndQuotes = true))
        assertEquals(setOf("701", "703", "712", "714", "721", "741"), withReposts.items.map { it.mediaId }.toSet())
        assertEquals("711", withReposts.items.first { it.mediaId == "712" }.tweetId)
        assertEquals("702", withReposts.items.first { it.mediaId == "703" }.tweetId)
    }

    @Test fun `run tracks new tweets across text-only pages and deduplicates across sources`() {
        val textPage1 = ProfileMediaParser.parse(page(
            """{"entry_id":"tweet-801","content":{"__typename":"TimelineTimelineItem","content":{"__typename":"TimelineTweet","tweet_results":{"result":{"__typename":"Tweet","rest_id":"801"}}}}}""",
            cursor("C1"),
        ))
        val textPage2 = ProfileMediaParser.parse(page(
            """{"entry_id":"tweet-802","content":{"__typename":"TimelineTimelineItem","content":{"__typename":"TimelineTweet","tweet_results":{"result":{"__typename":"Tweet","rest_id":"802"}}}}}""",
            cursor("C2"),
        ))
        val repeatedPage = ProfileMediaParser.parse(page(
            """{"entry_id":"tweet-801","content":{"__typename":"TimelineTimelineItem","content":{"__typename":"TimelineTweet","tweet_results":{"result":{"__typename":"Tweet","rest_id":"801"}}}}}""",
            cursor("C3"),
        ))
        val mediaPage = ProfileMediaParser.parse(page(
            entry("900", tweet("900", image("901", "https://pbs.twimg.com/media/shared?format=jpg"))),
        ))
        val run = ProfileMediaRun(maxPages = 20, maxMedia = 100)
        assertTrue(run.accept(textPage1).isEmpty())
        assertEquals(0, run.emptyTweetPages)
        assertTrue(run.accept(textPage2).isEmpty())
        assertEquals(0, run.emptyTweetPages)
        assertTrue(run.accept(repeatedPage).isEmpty())
        assertEquals(1, run.emptyTweetPages)
        assertEquals(1, run.accept(mediaPage).size)
        assertTrue(run.done)
        assertTrue(run.nextSource())
        assertFalse(run.done)
        assertEquals(0, run.emptyTweetPages)
        // Same media from the second source is deduplicated across sources.
        assertTrue(run.accept(mediaPage).isEmpty())
        assertEquals(1, run.duplicates)
    }
}

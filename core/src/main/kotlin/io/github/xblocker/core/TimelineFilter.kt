package io.github.xblocker.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class BlockEvent(val id: String, val handle: String, val reason: String, val rule: String, val category: String)
data class FilterResult(val json: String, val events: List<BlockEvent>, val recognized: Boolean)

/** Content-free pipeline counters so a device session shows exactly where filtering stops. */
class FilterStats {
    val responses = java.util.concurrent.atomic.AtomicLong()
    val envelopes = java.util.concurrent.atomic.AtomicLong()
    val jsonParsed = java.util.concurrent.atomic.AtomicLong()
    val entriesArrays = java.util.concurrent.atomic.AtomicLong()
    val entriesInspected = java.util.concurrent.atomic.AtomicLong()
    val tweets = java.util.concurrent.atomic.AtomicLong()
    val texts = java.util.concurrent.atomic.AtomicLong()
    val replies = java.util.concurrent.atomic.AtomicLong()
    val promoted = java.util.concurrent.atomic.AtomicLong()
    val reposts = java.util.concurrent.atomic.AtomicLong()
    val blueVerified = java.util.concurrent.atomic.AtomicLong()
    val blocked = java.util.concurrent.atomic.AtomicLong()
    /** Field-name paths of the first recognized payloads; schema only, never values. */
    val fingerprint: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val fingerprintsTaken = AtomicInteger()
    fun takeFingerprint(entries: JSONArray) {
        if (fingerprintsTaken.getAndIncrement() >= 6) return
        for (i in 0 until minOf(entries.length(), 3)) fingerprint(entries.optJSONObject(i), "", 0)
    }
    private fun fingerprint(node: Any?, path: String, depth: Int) {
        if (depth > 9 || fingerprint.size >= 200) return
        when (node) {
            is JSONObject -> for (key in node.keys().asSequence().toList()) {
                val child = "$path.$key".removePrefix(".")
                if (INTERESTING.containsMatchIn(key)) fingerprint.add(child)
                fingerprint(node.opt(key), child, depth + 1)
            }
            is JSONArray -> fingerprint(node.opt(0), "$path[]", depth + 1)
        }
    }
    fun toMap(): Map<String, Long> = mapOf(
        "responses" to responses.get(), "envelopes" to envelopes.get(), "jsonParsed" to jsonParsed.get(),
        "entriesArrays" to entriesArrays.get(), "entriesInspected" to entriesInspected.get(), "tweets" to tweets.get(),
        "texts" to texts.get(), "replies" to replies.get(), "promoted" to promoted.get(),
        "reposts" to reposts.get(), "blueVerified" to blueVerified.get(), "blocked" to blocked.get())
    companion object {
        private val INTERESTING = Regex("(?i)(tweet|entries|entry|content|item|module|result|legacy|full_text|user|core|promoted|typename|cursor|reply_to|conversation|rest_id|social|context|blue_verified|verification|relationship|following|reposted|lang)")
    }
}

/** Mutate only timeline entries/items. Never walk into a quoted status, user or media. */
class TimelineFilter(private val engine: RuleEngine, val stats: FilterStats = FilterStats()) {
    val ruleCount: Int get() = engine.count
    val rejectedCount: Int get() = engine.rejected.size
    fun filter(input: String, operation: String? = null): FilterResult {
        stats.responses.incrementAndGet()
        if (!engine.settings.enabled || input.length > MAX_CHARS || !input.contains("\"entries\"") &&
            !input.contains("\"moduleItems\"")) return FilterResult(input, emptyList(), false)
        stats.envelopes.incrementAndGet()
        return try {
            val root = JSONObject(input)
            stats.jsonParsed.incrementAndGet()
            val events = mutableListOf<BlockEvent>()
            var recognized = false
            val repliedByFollowedIds = if (engine.settings.blockNonFollowedBlue && engine.settings.preserveFollowedBlueReplies) {
                collectRepliedByFollowedIds(root)
            } else emptySet()
            val seenConversationModuleIds = HashSet<String>()
            fun visit(node: Any?, depth: Int, inProfile: Boolean) {
                if (depth > 40) return
                when (node) {
                    is JSONObject -> {
                        for (key in node.keys().asSequence().toList()) {
                            val value = node.opt(key)
                            // Profile tabs use the same timeline_response/entries shape as Home.
                            // Keep this scope local to the branch, including paginated module items.
                            val profile = inProfile || key in PROFILE_KEYS
                            if (value is JSONArray && key in setOf("entries", "moduleItems")) {
                                stats.entriesArrays.incrementAndGet()
                                stats.takeFingerprint(value)
                                if ((0 until value.length()).any { i -> value.optJSONObject(i)?.let { it.has("entryId") || it.has("entry_id") } == true }) {
                                    recognized = true
                                }
                                val moduleEntryId = node.optString("moduleEntryId").ifBlank { node.optString("module_entry_id") }
                                val moduleIsConversation = key == "moduleItems" &&
                                    (moduleEntryId.contains("conversation", ignoreCase = true) ||
                                        (moduleEntryId.isNotBlank() && moduleEntryId in seenConversationModuleIds))
                                filterEntries(
                                    value,
                                    events,
                                    !profile || !engine.settings.preserveProfileReposts,
                                    !profile,
                                    repliedByFollowedIds,
                                    insideConversation = moduleIsConversation,
                                    hasPrecedingTweetInConversation = moduleIsConversation,
                                    seenConversationModuleIds = seenConversationModuleIds,
                                )
                            } else if (key !in setOf("quoted_status_result", "retweeted_status_result", "user_results", "tweet_results")) {
                                visit(value, depth + 1, profile)
                            }
                        }
                    }
                    is JSONArray -> for (i in 0 until node.length()) visit(node.opt(i), depth + 1, inProfile)
                }
            }
            visit(root, 0, operation?.startsWith("User") == true || operation?.startsWith("Profile") == true ||
                operation == "ImmersiveViewerProfileMixerTimeline")
            FilterResult(if (events.isEmpty()) input else root.toString(), events, recognized)
        } catch (_: Exception) { FilterResult(input, emptyList(), false) }
    }

    private fun collectRepliedByFollowedIds(root: JSONObject): Set<String> {
        val tweetsById = HashMap<String, MutableList<Tweet>>()
        val allTweets = ArrayList<Tweet>()
        val conversationModulesById = LinkedHashMap<String, MutableList<Tweet>>()
        val pendingModuleAdditions = LinkedHashMap<String, MutableList<Tweet>>()
        val anonymousConversationModules = ArrayList<List<Tweet>>()

        fun indexTweet(tweet: Tweet) {
            allTweets.add(tweet)
            if (tweet.id.isNotBlank()) tweetsById.getOrPut(tweet.id) { ArrayList() }.add(tweet)
        }

        fun recordConversationModule(moduleId: String, tweets: List<Tweet>) {
            if (tweets.isEmpty()) return
            if (moduleId.isNotBlank()) {
                conversationModulesById.getOrPut(moduleId) { ArrayList() }.addAll(tweets)
            } else {
                anonymousConversationModules.add(tweets)
            }
        }

        fun scanEntries(entries: JSONArray, insideConversation: Boolean): List<Tweet> {
            val collected = ArrayList<Tweet>()
            for (i in 0 until entries.length()) {
                val entry = entries.optJSONObject(i) ?: continue
                val entryId = entry.optString("entryId").ifBlank { entry.optString("entry_id") }
                val content = entry.optJSONObject("content") ?: entry.optJSONObject("item") ?: entry
                val items = content.optJSONArray("items")
                if (items != null) {
                    val childConversation = insideConversation || isConversationModule(entryId, content)
                    val moduleTweets = scanEntries(items, childConversation)
                    if (moduleTweets.isNotEmpty() && childConversation) {
                        recordConversationModule(entryId, moduleTweets)
                    }
                    continue
                }
                val item = content.optJSONObject("itemContent") ?: content
                if (item.has("cursorType") || item.has("cursor_type") || entryId.startsWith("cursor-")) continue
                val resolvedComponents = findConversationComponents(item)
                val components = resolvedComponents?.array
                val containers = if (components != null) {
                    buildList {
                        for (j in 0 until components.length()) {
                            val component = components.optJSONObject(j) ?: continue
                            if (component.has("cursorType") || component.has("cursor_type")) continue
                            findTweetContainer(component, 0)?.let(::add)
                        }
                    }
                } else {
                    listOfNotNull(findTweetContainer(item, 0))
                }
                val itemTweets = ArrayList<Tweet>()
                for (container in containers) {
                    val result = (container.optJSONObject("tweetResult") ?: container.optJSONObject("tweet_results"))?.optJSONObject("result")
                    val tweet = result?.let(::readTweet) ?: continue
                    indexTweet(tweet)
                    collected.add(tweet)
                    itemTweets.add(tweet)
                    if (tweet.hasRepostedTweet) {
                        val unwrapped = result.let(::unwrapTweet)
                        val inner = unwrapped?.let(::findRepostedTweet)?.let(::readTweet)
                        if (inner != null) indexTweet(inner)
                    }
                }
                if (itemTweets.size > 1 && (insideConversation || components != null)) {
                    anonymousConversationModules.add(itemTweets)
                }
            }
            return collected
        }

        fun walk(node: Any?, depth: Int) {
            if (depth > 40) return
            when (node) {
                is JSONObject -> {
                    for (key in node.keys().asSequence().toList()) {
                        val value = node.opt(key)
                        if (value is JSONArray && key in setOf("entries", "moduleItems")) {
                            val moduleEntryId = node.optString("moduleEntryId").ifBlank { node.optString("module_entry_id") }
                            val moduleIsConversation = key == "moduleItems" && moduleEntryId.contains("conversation", ignoreCase = true)
                            val scanned = scanEntries(value, moduleIsConversation)
                            if (key == "moduleItems" && scanned.isNotEmpty()) {
                                if (moduleIsConversation) {
                                    recordConversationModule(moduleEntryId, scanned)
                                } else if (moduleEntryId.isNotBlank()) {
                                    pendingModuleAdditions.getOrPut(moduleEntryId) { ArrayList() }.addAll(scanned)
                                }
                            }
                        } else if (key !in setOf("quoted_status_result", "retweeted_status_result", "user_results", "tweet_results")) {
                            walk(value, depth + 1)
                        }
                    }
                }
                is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i), depth + 1)
            }
        }

        walk(root, 0)
        for ((moduleId, added) in pendingModuleAdditions) {
            conversationModulesById[moduleId]?.addAll(added)
        }
        val conversationModules = conversationModulesById.values.filter { it.size > 1 } + anonymousConversationModules
        val exempted = HashSet<String>()
        val queue = ArrayDeque<Tweet>()
        val visitedTweets = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Tweet, Boolean>())
        val expandedIds = HashSet<String>()
        val expandedPositionalIds = HashSet<String>()

        fun enqueue(tweet: Tweet) {
            if (visitedTweets.add(tweet)) queue.addLast(tweet)
        }

        fun enqueueId(id: String) {
            if (id.isNotBlank() && expandedIds.add(id)) {
                tweetsById[id]?.forEach(::enqueue)
            }
        }

        fun exemptTweet(tweet: Tweet) {
            if (tweet.id.isNotBlank()) {
                exempted.add(tweet.id)
                enqueueId(tweet.id)
            }
            if (tweet.repostedTweetId.isNotBlank()) {
                exempted.add(tweet.repostedTweetId)
                enqueueId(tweet.repostedTweetId)
            }
            enqueue(tweet)
        }

        fun isTrustedAuthor(tweet: Tweet): Boolean =
            tweet.isFollowing || tweet.isSelf || engine.isWhitelisted(tweet.handle)

        for (tweet in allTweets) {
            if (isTrustedAuthor(tweet)) {
                enqueue(tweet)
                enqueueId(tweet.id)
            }
        }
        val positionalPredecessors = HashMap<String, MutableList<Tweet>>()
        for (module in conversationModules) {
            for (idx in 1 until module.size) {
                val tweet = module[idx]
                val copies = if (tweet.id.isNotBlank()) tweetsById[tweet.id].orEmpty() else listOf(tweet)
                val hasExplicitParentOrRoot = copies.any { it.inReplyToStatusId.isNotBlank() || isKnownThreadRoot(it) }
                if (!tweet.hasRepostedTweet && !hasExplicitParentOrRoot) {
                    val compatiblePredecessors = (0 until idx).map { module[it] }.filter { prev ->
                        tweet.conversationId.isBlank() ||
                            prev.conversationId.isBlank() ||
                            prev.conversationId == tweet.conversationId
                    }
                    if (copies.any(::isTrustedAuthor)) {
                        compatiblePredecessors.forEach(::exemptTweet)
                    } else if (tweet.id.isNotBlank() && compatiblePredecessors.isNotEmpty()) {
                        positionalPredecessors.getOrPut(tweet.id) { ArrayList() }.addAll(compatiblePredecessors)
                    }
                }
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val parentId = current.inReplyToStatusId
            if (parentId.isNotBlank()) {
                exempted.add(parentId)
                enqueueId(parentId)
            }
            val convId = current.conversationId
            if (convId.isNotBlank() && convId != current.id) {
                exempted.add(convId)
                enqueueId(convId)
            }
            if (current.id.isNotBlank() && current.id in exempted) {
                val origId = current.repostedTweetId
                if (origId.isNotBlank()) {
                    exempted.add(origId)
                    enqueueId(origId)
                }
            }
            if (current.id.isNotBlank() && expandedPositionalIds.add(current.id)) {
                positionalPredecessors[current.id]?.forEach(::exemptTweet)
            }
        }
        return exempted
    }

    private fun filterEntries(
        entries: JSONArray,
        events: MutableList<BlockEvent>,
        allowReposts: Boolean,
        allowBlueFilter: Boolean,
        repliedByFollowedIds: Set<String>,
        insideConversation: Boolean = false,
        hasPrecedingTweetInConversation: Boolean = false,
        seenConversationModuleIds: MutableSet<String> = HashSet(),
    ) {
        val firstTweetEntryIndex = if (insideConversation && !hasPrecedingTweetInConversation) {
            (0 until entries.length()).firstOrNull { idx -> entryHasTweet(entries.optJSONObject(idx)) }
        } else null
        for (i in entries.length() - 1 downTo 0) {
            val entry = entries.optJSONObject(i) ?: continue
            stats.entriesInspected.incrementAndGet()
            val entryId = entry.optString("entryId").ifBlank { entry.optString("entry_id") }
            val content = entry.optJSONObject("content") ?: entry.optJSONObject("item") ?: entry
            val precedingTweetForEntry = insideConversation &&
                (hasPrecedingTweetInConversation || (firstTweetEntryIndex != null && i > firstTweetEntryIndex))
            val items = content.optJSONArray("items")
            if (items != null) {
                val originalCount = items.length()
                val childConversation = insideConversation || isConversationModule(entryId, content)
                if (childConversation && entryId.isNotBlank()) seenConversationModuleIds.add(entryId)
                filterEntries(
                    items,
                    events,
                    allowReposts,
                    allowBlueFilter,
                    repliedByFollowedIds,
                    insideConversation = childConversation,
                    hasPrecedingTweetInConversation = precedingTweetForEntry,
                    seenConversationModuleIds = seenConversationModuleIds,
                )
                if (originalCount > 0 && items.length() == 0) entries.remove(i)
                continue
            }
            val item = content.optJSONObject("itemContent") ?: content
            // Cursors and non-tweet recommendations must remain intact.
            if (item.has("cursorType") || item.has("cursor_type") || entryId.startsWith("cursor-")) continue
            val resolvedComponents = findConversationComponents(item)
            if (resolvedComponents != null) {
                val components = resolvedComponents.array
                val outerContexts = (resolvedComponents.wrappers + content).distinct()
                val entrySspSlot = isSspSlot(item) || isSspSlot(content) || resolvedComponents.wrappers.any { isSspSlot(it) }
                val entryPromoted = entrySspSlot || hasPromotedMetadata(*outerContexts.toTypedArray())
                if (entryPromoted) {
                    stats.promoted.incrementAndGet()
                    if (engine.settings.blockPromoted) {
                        val firstContainer = (0 until components.length()).firstNotNullOfOrNull { idx ->
                            val comp = components.optJSONObject(idx)
                            if (comp == null || comp.has("cursorType") || comp.has("cursor_type")) null
                            else findTweetContainer(comp, 0)
                        }
                        val firstResult = firstContainer?.let { it.optJSONObject("tweetResult") ?: it.optJSONObject("tweet_results") }?.optJSONObject("result")
                        val firstTweet = firstResult?.let(::readTweet)
                        val match = if (entrySspSlot) Match("视频广告", "SSP:TimelineRtbImageAd", "视频广告")
                            else Match("推广广告", "promotedMetadata", "推广")
                        stats.blocked.incrementAndGet()
                        entries.remove(i)
                        events += BlockEvent(
                            firstTweet?.id?.takeIf { it.isNotBlank() } ?: entryId,
                            match.targetHandle.ifBlank { firstTweet?.handle.orEmpty() },
                            match.reason,
                            match.rule,
                            match.category,
                        )
                        continue
                    }
                }
                val originalCount = components.length()
                val tweetComponentIndices = (0 until components.length()).filter { idx -> componentHasTweet(components.optJSONObject(idx)) }
                val firstTweetComponentIndex = tweetComponentIndices.firstOrNull()
                val singleTweetComponent = tweetComponentIndices.size == 1
                for (j in components.length() - 1 downTo 0) {
                    val component = components.optJSONObject(j) ?: continue
                    if (component.has("cursorType") || component.has("cursor_type")) continue
                    val compInner = component.optJSONObject("conversationTweetComponent")
                        ?: component.optJSONObject("conversation_tweet_component")
                    val container = findTweetContainer(component, 0)
                    val compSspSlot = isSspSlot(component) || (compInner != null && isSspSlot(compInner))
                    val compContexts = listOfNotNull(container, compInner, component)
                    val ownsOuterEntryContext = j == firstTweetComponentIndex
                    val socialContexts = if (ownsOuterEntryContext) compContexts + outerContexts else compContexts
                    val focalContexts = if (singleTweetComponent && ownsOuterEntryContext) compContexts + outerContexts else compContexts
                    val inferredReply = precedingTweetForEntry ||
                        (firstTweetComponentIndex != null && j > firstTweetComponentIndex)
                    val hit = evaluateContainer(
                        container = container,
                        sspSlot = compSspSlot,
                        promotedContexts = compContexts,
                        socialContexts = socialContexts,
                        focalContexts = focalContexts,
                        allowReposts = allowReposts,
                        allowBlueFilter = allowBlueFilter,
                        repliedByFollowedIds = repliedByFollowedIds,
                        inferredReply = inferredReply,
                    )
                    if (hit != null) {
                        if (hit.match.category == "蓝色认证") stats.blueVerified.incrementAndGet()
                        stats.blocked.incrementAndGet()
                        components.remove(j)
                        events += BlockEvent(
                            hit.tweet?.id?.takeIf { it.isNotBlank() } ?: entryId,
                            hit.match.targetHandle.ifBlank { hit.tweet?.handle.orEmpty() },
                            hit.match.reason,
                            hit.match.rule,
                            hit.match.category,
                        )
                    }
                }
                if (originalCount > 0 && components.length() == 0) entries.remove(i)
                continue
            }
            val container = findTweetContainer(item, 0)
            val contexts = listOfNotNull(container, item, content)
            val sspSlot = isSspSlot(item) || isSspSlot(content)
            val hit = evaluateContainer(
                container = container,
                sspSlot = sspSlot,
                promotedContexts = contexts,
                socialContexts = contexts,
                focalContexts = contexts,
                allowReposts = allowReposts,
                allowBlueFilter = allowBlueFilter,
                repliedByFollowedIds = repliedByFollowedIds,
                inferredReply = precedingTweetForEntry,
            )
            if (hit != null) {
                if (hit.match.category == "蓝色认证") stats.blueVerified.incrementAndGet()
                stats.blocked.incrementAndGet()
                entries.remove(i)
                events += BlockEvent(
                    hit.tweet?.id?.takeIf { it.isNotBlank() } ?: entryId,
                    hit.match.targetHandle.ifBlank { hit.tweet?.handle.orEmpty() },
                    hit.match.reason,
                    hit.match.rule,
                    hit.match.category,
                )
            }
        }
    }

    private data class ContainerHit(val match: Match, val tweet: Tweet?)

    private fun evaluateContainer(
        container: JSONObject?,
        sspSlot: Boolean,
        promotedContexts: List<JSONObject>,
        socialContexts: List<JSONObject>,
        focalContexts: List<JSONObject>,
        allowReposts: Boolean,
        allowBlueFilter: Boolean,
        repliedByFollowedIds: Set<String>,
        inferredReply: Boolean = false,
    ): ContainerHit? {
        val result = container?.let { it.optJSONObject("tweetResult") ?: it.optJSONObject("tweet_results") }?.optJSONObject("result")
        val rawTweet = result?.let(::readTweet)
        val tweet = if (rawTweet != null && inferredReply && !rawTweet.isReply && !rawTweet.hasRepostedTweet && !isKnownThreadRoot(rawTweet)) {
            rawTweet.copy(isReply = true)
        } else rawTweet
        if (tweet != null) {
            stats.tweets.incrementAndGet()
            if (tweet.text.isNotBlank()) stats.texts.incrementAndGet()
            if (tweet.isReply) stats.replies.incrementAndGet()
        }
        val promoted = sspSlot || hasPromotedMetadata(*promotedContexts.toTypedArray()) || hasResultPromoted(result)
        if (promoted) stats.promoted.incrementAndGet()
        val repostSignal = if (container != null && tweet != null) repostSignal(result, *socialContexts.toTypedArray()) else null
        if (repostSignal != null) stats.reposts.incrementAndGet()
        val hasSocialRetweet = hasSocialContextRetweet(*socialContexts.toTypedArray())
        val repostedByFollowed = if (tweet != null) {
            (tweet.hasRepostedTweet && (tweet.isFollowing || tweet.isSelf || engine.isWhitelisted(tweet.handle))) ||
                (!tweet.hasRepostedTweet && hasSocialRetweet)
        } else false
        val repliedByFollowed = tweet != null && (
            (tweet.id.isNotBlank() && tweet.id in repliedByFollowedIds) ||
                (tweet.repostedTweetId.isNotBlank() && tweet.repostedTweetId in repliedByFollowedIds)
            )
        val focal = isFocalTweet(*focalContexts.toTypedArray())
        val hit = when {
            engine.settings.blockPromoted && sspSlot -> Match("视频广告", "SSP:TimelineRtbImageAd", "视频广告")
            engine.settings.blockPromoted && promoted -> Match("推广广告", "promotedMetadata", "推广")
            engine.settings.blockReposts && allowReposts && repostSignal != null -> Match("时间线转帖", repostSignal, "转帖")
            else -> tweet?.let(engine::match)
                ?: if (allowBlueFilter && !focal && tweet != null) {
                    engine.matchNonFollowedBlue(tweet, repostedByFollowed, repliedByFollowed)
                } else null
        }
        return hit?.let { ContainerHit(it, tweet) }
    }

    private fun isKnownThreadRoot(tweet: Tweet): Boolean =
        tweet.conversationId.isNotBlank() && tweet.id.isNotBlank() && tweet.conversationId == tweet.id

    private fun isConversationModule(entryId: String, content: JSONObject): Boolean {
        if (entryId.contains("conversation", ignoreCase = true)) return true
        val displayType = content.optString("displayType").ifBlank { content.optString("display_type") }
        if (displayType.contains("conversation", ignoreCase = true)) return true
        return content.optString("__typename").contains("conversation", ignoreCase = true)
    }

    private fun containerHasTweet(container: JSONObject?): Boolean {
        val result = container?.let { it.optJSONObject("tweetResult") ?: it.optJSONObject("tweet_results") }?.optJSONObject("result")
        return result?.let(::unwrapTweet) != null
    }

    private fun componentHasTweet(component: JSONObject?): Boolean {
        if (component == null || component.has("cursorType") || component.has("cursor_type")) return false
        return containerHasTweet(findTweetContainer(component, 0))
    }

    private fun entryHasTweet(entry: JSONObject?): Boolean {
        if (entry == null) return false
        val entryId = entry.optString("entryId").ifBlank { entry.optString("entry_id") }
        if (entryId.startsWith("cursor-")) return false
        val content = entry.optJSONObject("content") ?: entry.optJSONObject("item") ?: entry
        val items = content.optJSONArray("items")
        if (items != null) {
            return (0 until items.length()).any { idx -> entryHasTweet(items.optJSONObject(idx)) }
        }
        val item = content.optJSONObject("itemContent") ?: content
        if (item.has("cursorType") || item.has("cursor_type")) return false
        val components = findConversationComponents(item)?.array
        if (components != null) {
            return (0 until components.length()).any { idx -> componentHasTweet(components.optJSONObject(idx)) }
        }
        return containerHasTweet(findTweetContainer(item, 0))
    }

    private data class ResolvedComponents(val array: JSONArray, val wrappers: List<JSONObject>)

    private fun findConversationComponents(node: JSONObject, depth: Int = 0): ResolvedComponents? {
        (node.optJSONArray("conversationComponents") ?: node.optJSONArray("conversation_components"))
            ?.let { return ResolvedComponents(it, listOf(node)) }
        if (depth >= 3 || node.optJSONObject("tweetResult") != null || node.optJSONObject("tweet_results") != null) return null
        for (key in listOf("content", "itemContent", "item")) {
            node.optJSONObject(key)?.let { child ->
                findConversationComponents(child, depth + 1)?.let { found ->
                    return ResolvedComponents(found.array, found.wrappers + node)
                }
            }
        }
        return null
    }

    private fun hasPromotedMetadata(vararg contexts: JSONObject?): Boolean = contexts.any { ctx ->
        ctx != null && (
            ctx.optJSONObject("promotedMetadata") != null ||
            ctx.optJSONObject("tweetPromotedMetadata") != null ||
            ctx.optJSONObject("promoted_metadata") != null ||
            ctx.optJSONObject("tweet_promoted_metadata") != null
        )
    }

    private fun hasResultPromoted(result: JSONObject?): Boolean {
        if (result == null) return false
        val unwrapped = unwrapTweet(result)
        return result.optJSONObject("promoted_content") != null ||
            result.optJSONObject("legacy")?.optJSONObject("promoted_content") != null ||
            unwrapped?.optJSONObject("promoted_content") != null ||
            unwrapped?.optJSONObject("legacy")?.optJSONObject("promoted_content") != null
    }

    /** Exact outer timeline type only. Never inspect quoted posts, captions, cards or media. */
    private fun isSspSlot(node: JSONObject, depth: Int = 0): Boolean {
        if (node.optString("__typename") == "TimelineRtbImageAd") return true
        if (depth >= 4) return false
        return listOf("content", "itemContent", "item").any { key ->
            node.optJSONObject(key)?.let { isSspSlot(it, depth + 1) } == true
        }
    }

    /** Only inspect the outer tweet and its timeline context, never quoted/embedded tweets.
     * `retweeted` is the viewer's action state and `retweet_count` is an engagement count;
     * neither says that this timeline entry is a repost. Context text is localized/user-controlled.
     */
    private fun repostSignal(result: JSONObject?, vararg contexts: JSONObject): String? {
        for (context in contexts) {
            for (key in listOf("socialContext", "social_context")) {
                val social = context.optJSONObject(key) ?: continue
                val general = social.optJSONObject("generalContext") ?: social.optJSONObject("general_context") ?: social
                if (general.optString("contextType").equals("Retweet", ignoreCase = true) ||
                    general.optString("context_type").equals("Retweet", ignoreCase = true)) return "$key.Retweet"
            }
        }
        val tweet = result?.let(::unwrapTweet) ?: return null
        for (body in listOfNotNull(tweet.optJSONObject("legacy"), tweet.optJSONObject("details"), tweet)) {
            // X 12.25 uses legacy.repostedStatusResults, without a social context label.
            for (key in listOf("retweeted_status_result", "repostedStatusResults")) {
                val original = body.optJSONObject(key)?.optJSONObject("result")
                if (original != null && original.length() > 0) return key
            }
            val legacyOriginal = body.optJSONObject("retweeted_status")
            if (legacyOriginal != null && legacyOriginal.length() > 0) return "retweeted_status"
        }
        return null
    }

    /**
     * The web payload nests a tweet at itemContent.tweet_results.result, the Android URT
     * payload at itemContent.content.tweetResult.result and thread replies under
     * conversationTweetComponent.tweet.tweetResult.result. Search shallowly for the object
     * holding the tweet reference instead of hard-coding one shape, stopping at the first
     * match so quoted tweets stay untouched.
     */
    private fun findTweetContainer(node: Any?, depth: Int): JSONObject? {
        if (depth > 4) return null
        when (node) {
            is JSONObject -> {
                if (node.optJSONObject("tweetResult") != null || node.optJSONObject("tweet_results") != null) return node
                for (key in node.keys().asSequence().toList()) {
                    if (key in EMBEDDED_TWEET_KEYS) continue
                    findTweetContainer(node.opt(key), depth + 1)?.let { return it }
                }
            }
            is JSONArray -> for (i in 0 until minOf(node.length(), 40)) findTweetContainer(node.opt(i), depth + 1)?.let { return it }
        }
        return null
    }

    private fun hasSocialContextRetweet(vararg contexts: JSONObject): Boolean {
        for (context in contexts) {
            for (key in listOf("socialContext", "social_context")) {
                val social = context.optJSONObject(key) ?: continue
                val general = social.optJSONObject("generalContext") ?: social.optJSONObject("general_context") ?: social
                if (general.optString("contextType").equals("Retweet", ignoreCase = true) ||
                    general.optString("context_type").equals("Retweet", ignoreCase = true)) return true
            }
        }
        return false
    }

    private fun isFocalTweet(vararg contexts: JSONObject): Boolean = contexts.any { context ->
        listOf("tweetDisplayType", "tweet_display_type", "displayType", "display_type").any { key ->
            context.optString(key).equals("FocalTweet", ignoreCase = true)
        }
    }

    private data class UserInfo(
        val name: String,
        val handle: String,
        val isBlueVerified: Boolean,
        val isFollowing: Boolean,
        val isSelf: Boolean,
    )

    private fun unwrapUser(result: JSONObject?): JSONObject? = when {
        result == null -> null
        result.optString("__typename") == "UserWithVisibilityResults" -> result.optJSONObject("user")
        else -> result
    }

    private fun optNonNullString(obj: JSONObject?, key: String): String =
        obj?.opt(key)?.takeIf { it != JSONObject.NULL }?.toString().orEmpty()

    private fun readUserInfo(tweet: JSONObject): UserInfo {
        // The Android payload names the link "user_result", the web payload "user_results".
        val rawUser = tweet.optJSONObject("core")?.let { it.optJSONObject("user_results") ?: it.optJSONObject("user_result") }?.optJSONObject("result")
        val user = unwrapUser(rawUser) ?: return UserInfo("", "", false, false, false)
        val userLegacy = user.optJSONObject("legacy")
        val userCore = user.optJSONObject("core")
        val verification = user.optJSONObject("verification")
        val perspectives = user.optJSONObject("relationship_perspectives") ?: user.optJSONObject("relationshipPerspectives")
        val verifiedType = optNonNullString(verification, "verified_type")
            .ifBlank { optNonNullString(verification, "verifiedType") }
            .ifBlank { optNonNullString(userLegacy, "verified_type") }
            .ifBlank { optNonNullString(userLegacy, "verifiedType") }
            .ifBlank { optNonNullString(user, "verified_type") }
            .ifBlank { optNonNullString(user, "verifiedType") }
        val rawBlue = user.optBoolean("is_blue_verified") || user.optBoolean("isBlueVerified") ||
            verification?.optBoolean("is_blue_verified") == true || verification?.optBoolean("isBlueVerified") == true ||
            userLegacy?.optBoolean("is_blue_verified") == true || userLegacy?.optBoolean("isBlueVerified") == true
        val isBlueVerified = rawBlue && !verifiedType.equals("Business", ignoreCase = true) &&
            !verifiedType.equals("Government", ignoreCase = true)
        val isFollowing = perspectives?.optBoolean("following") == true ||
            perspectives?.optBoolean("is_following") == true ||
            userLegacy?.optBoolean("following") == true ||
            user.optBoolean("following") == true ||
            user.optBoolean("is_following") == true ||
            user.optBoolean("isFollowing") == true
        val isSelf = user.optBoolean("is_self") || user.optBoolean("isSelf")
        val name = optNonNullString(userCore, "name").takeIf { it.isNotEmpty() } ?: optNonNullString(userLegacy, "name")
        val handle = optNonNullString(userCore, "screen_name").takeIf { it.isNotEmpty() } ?: optNonNullString(userLegacy, "screen_name")
        return UserInfo(name, handle, isBlueVerified, isFollowing, isSelf)
    }

    private fun findRepostedTweet(tweet: JSONObject): JSONObject? {
        for (body in listOfNotNull(tweet.optJSONObject("legacy"), tweet.optJSONObject("details"), tweet)) {
            for (key in listOf("retweeted_status_result", "repostedStatusResults")) {
                val original = body.optJSONObject(key)?.optJSONObject("result")
                if (original != null && original.length() > 0) return unwrapTweet(original)
            }
            val legacyOriginal = body.optJSONObject("retweeted_status")
            if (legacyOriginal != null && legacyOriginal.length() > 0) return unwrapTweet(legacyOriginal)
        }
        return null
    }

    private fun readTweet(result: JSONObject): Tweet? {
        val tweet = unwrapTweet(result) ?: return null
        // 12.16.3's new client moves text/reply metadata to details while retaining legacy.
        val bodies = listOfNotNull(tweet.optJSONObject("details"), tweet.optJSONObject("legacy"), tweet)
        fun statusField(key: String): String = bodies.asSequence().mapNotNull { it.opt(key) }
            .filter { it != JSONObject.NULL }.map { it.toString() }.firstOrNull { it.isNotBlank() }.orEmpty()
        val note = tweet.optJSONObject("note_tweet")?.optJSONObject("note_tweet_results")?.optJSONObject("result")
        val text = note?.optString("text")
            ?.takeIf { it.isNotBlank() } ?: statusField("full_text").ifBlank { statusField("text") }
        // X stores t.co in full_text; the visible destination is in the tweet's own entities.
        // Never read URLs from quoted tweets, cards, media or the author's profile.
        val urls = buildList {
            for (body in listOfNotNull(note) + bodies) {
                // Android also exposes URLs directly beside details/legacy as url_entities.
                // Read each known container independently: an empty entities object must
                // not hide entity_set or url_entities. Keep this scoped to the outer post.
                val containers = listOfNotNull(body.optJSONArray("url_entities"),
                    body.optJSONObject("entities")?.optJSONArray("urls"),
                    body.optJSONObject("entity_set")?.optJSONArray("urls"))
                for (links in containers) {
                    for (i in 0 until minOf(links.length(), 32)) {
                        val link = links.optJSONObject(i) ?: continue
                        for (key in listOf("expanded_url", "unwound_url", "display_url")) {
                            (link.opt(key) as? String)?.takeIf { it.isNotBlank() }?.let { add(it.take(2048)) }
                        }
                    }
                }
            }
        }.distinct().take(32)
        val outerUser = readUserInfo(tweet)
        val reposted = findRepostedTweet(tweet)
        val repostedUser = reposted?.let(::readUserInfo)
        val repostedBodies = reposted?.let { listOfNotNull(it.optJSONObject("details"), it.optJSONObject("legacy"), it) }.orEmpty()
        fun firstField(bodiesList: List<JSONObject>, key: String, predicate: (String) -> Boolean = { it.isNotBlank() }): String =
            bodiesList.asSequence()
                .mapNotNull { it.opt(key) }
                .filter { it != JSONObject.NULL }
                .map { it.toString() }
                .firstOrNull(predicate)
                .orEmpty()
        fun firstValidLang(bodiesList: List<JSONObject>): String =
            firstField(bodiesList, "lang") { LanguageCatalog.normalizeCode(it).isNotEmpty() }
        val nonZero: (String) -> Boolean = { it.isNotBlank() && it != "0" }
        val replyId = firstField(bodies, "in_reply_to_status_id_str", nonZero)
            .ifBlank { firstField(bodies, "in_reply_to_status_id", nonZero) }
        val replyReference = tweet.optJSONObject("reply_to_results")?.let { ref ->
            ref.opt("rest_id")?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf(nonZero)
                ?: ref.optJSONObject("result")?.opt("rest_id")?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf(nonZero)
        }.orEmpty()
        val inReplyToStatusId = listOf(replyId, replyReference).firstOrNull(nonZero).orEmpty()
        val id = firstField(bodies, "rest_id", nonZero)
            .ifBlank { firstField(bodies, "id_str", nonZero) }
            .ifBlank { firstField(bodies, "id", nonZero) }
        val repostedTweetId = if (reposted != null) {
            firstField(repostedBodies, "rest_id", nonZero)
                .ifBlank { firstField(repostedBodies, "id_str", nonZero) }
                .ifBlank { firstField(repostedBodies, "id", nonZero) }
        } else ""
        val explicitReply = inReplyToStatusId.isNotBlank()
        // Thread roots carry conversation_id_str equal to their own id; replies carry the root's.
        val conversationId = firstField(bodies, "conversation_id_str", nonZero)
        val threadReply = conversationId.isNotBlank() && id.isNotBlank() && conversationId != id
        val outerLang = firstValidLang(bodies)
        val lang = when {
            outerLang.isNotEmpty() -> outerLang
            reposted == null -> ""
            else -> {
                val innerLang = firstValidLang(repostedBodies)
                if (innerLang.isNotEmpty()) {
                    innerLang
                } else {
                    val innerNote = reposted.optJSONObject("note_tweet")?.optJSONObject("note_tweet_results")?.optJSONObject("result")
                    val innerText = optNonNullString(innerNote, "text").takeIf { it.isNotBlank() }
                        ?: firstField(repostedBodies, "full_text").ifBlank { firstField(repostedBodies, "text") }
                    LanguageCatalog.detectScriptLanguage(innerText)
                }
            }
        }
        return Tweet(
            id = id,
            text = text,
            name = outerUser.name,
            handle = outerUser.handle,
            isReply = explicitReply || threadReply,
            urls = urls,
            isBlueVerified = outerUser.isBlueVerified,
            isFollowing = outerUser.isFollowing,
            isSelf = outerUser.isSelf,
            inReplyToStatusId = inReplyToStatusId,
            conversationId = conversationId,
            repostedTweetId = repostedTweetId,
            repostedAuthorName = repostedUser?.name.orEmpty(),
            repostedAuthorHandle = repostedUser?.handle.orEmpty(),
            repostedAuthorBlueVerified = repostedUser?.isBlueVerified ?: false,
            repostedAuthorFollowing = repostedUser?.isFollowing ?: false,
            repostedAuthorSelf = repostedUser?.isSelf ?: false,
            hasRepostedTweet = reposted != null,
            lang = lang,
        )
    }
    private fun unwrapTweet(result: JSONObject): JSONObject? =
        if (result.optString("__typename") == "TweetWithVisibilityResults") result.optJSONObject("tweet") else result

    companion object {
        const val MAX_CHARS = 8 * 1024 * 1024
        // Parser fallbacks have no request URL; profile timelines are nested under a user.
        private val PROFILE_KEYS = setOf("user", "user_result", "user_results", "profile_timeline", "profile_timeline_v2")
        private val EMBEDDED_TWEET_KEYS = setOf(
            "quoted_status_result", "quotedPostResults", "quoted_tweet_results",
            "retweeted_status_result", "repostedStatusResults", "user_results", "user_result",
        )
    }
}

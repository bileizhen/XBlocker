package io.github.xblocker.core

import java.util.Locale
import java.util.regex.Pattern

data class Rule(val text: String, val category: String)
data class RejectedRule(val text: String, val reason: String)
data class FilterSettings(
    val enabled: Boolean = true,
    val cloudEnabled: Boolean = true,
    val onlyReplies: Boolean = true,
    val checkNames: Boolean = true,
    val blockPromoted: Boolean = true,
    val disabledCategories: Set<String> = setOf("仇恨用语"),
    val customRules: String = "",
    val whitelist: Set<String> = emptySet(),
    val blockReposts: Boolean = false,
    val preserveProfileReposts: Boolean = true,
    val blockKeywordTweets: Boolean = false,
    val blockNonFollowedBlue: Boolean = false,
    val blockNonFollowedBlueReplies: Boolean = true,
    val preserveFollowedBlueReplies: Boolean = true,
    val blockNameChars: Boolean = false,
    val nameCharPresets: Set<String> = emptySet(),
    val nameCharSymbols: Set<String> = emptySet(),
    val blockLanguages: Boolean = false,
    val languageFilterAllowlist: Boolean = false,
    val blockedLanguages: Set<String> = emptySet(),
    val allowedLanguages: Set<String> = emptySet(),
)

object RuleParser {
    private val header = Regex("^#(?:\\s*\\[([^]]+)\\]|\\s+(\\S+.*))$")
    fun clean(text: String): String = clean(text, Int.MAX_VALUE)

    /** Equivalent to clean(text).take(maxChars), without scanning an unused suffix. */
    fun clean(text: String, maxChars: Int): String = buildString(minOf(text.length, maxChars.coerceAtLeast(0))) {
        require(maxChars >= 0)
        var offset = 0
        while (offset < text.length && length < maxChars) {
            val cp = text.codePointAt(offset)
            offset += Character.charCount(cp)
            // Default-ignorable characters used to evade literal matching; preserve whitespace.
            if (Character.getType(cp) != Character.FORMAT.toInt() && cp !in 0xFE00..0xFE0F &&
                cp !in 0xE0100..0xE01EF && cp !in 0x180B..0x180F &&
                cp != 0x034F && cp != 0x115F && cp != 0x1160 && cp != 0x3164 && cp != 0xFFA0) {
                // String.take counts UTF-16 units, including a lone high surrogate at the boundary.
                if (Character.isSupplementaryCodePoint(cp) && length == maxChars - 1) append(Character.highSurrogate(cp))
                else appendCodePoint(cp)
            }
        }
    }
    fun parse(text: String): List<Rule> {
        var category = "常规屏蔽词"
        return buildList {
            text.lineSequence().forEach { raw ->
                val line = clean(raw).trim().removePrefix("\uFEFF")
                val match = header.matchEntire(line)
                when {
                    line.isBlank() || line == "#" -> Unit
                    match != null -> category = match.groupValues.drop(1).first { it.isNotBlank() }.trim()
                    else -> add(Rule(line, category))
                }
            }
        }.distinct()
    }
    fun handle(value: String): String = value.trim().removePrefix("@").lowercase(Locale.ROOT)
}

data class Tweet(
    val id: String,
    val text: String,
    val name: String = "",
    val handle: String = "",
    val isReply: Boolean = false,
    val urls: List<String> = emptyList(),
    val isBlueVerified: Boolean = false,
    val isFollowing: Boolean = false,
    val isSelf: Boolean = false,
    val inReplyToStatusId: String = "",
    val conversationId: String = "",
    val repostedTweetId: String = "",
    val repostedAuthorName: String = "",
    val repostedAuthorHandle: String = "",
    val repostedAuthorBlueVerified: Boolean = false,
    val repostedAuthorFollowing: Boolean = false,
    val repostedAuthorSelf: Boolean = false,
    val hasRepostedTweet: Boolean = false,
    val lang: String = "",
)
data class Match(val reason: String, val rule: String, val category: String, val targetHandle: String = "")

/** Java Pattern is bounded by a shared character-access budget for each tweet. */
private class Budget(val deadline: Long = System.nanoTime() + 20_000_000L, var remaining: Int = 250_000)
private class BudgetExceeded : RuntimeException(null, null, false, false)
private class BoundedText(private val text: String, private val budget: Budget) : CharSequence {
    override val length: Int get() = text.length
    override fun get(index: Int): Char {
        if (--budget.remaining < 0 || (budget.remaining and 1023 == 0 && System.nanoTime() > budget.deadline)) throw BudgetExceeded()
        return text[index]
    }
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = BoundedText(text.substring(startIndex, endIndex), budget)
    override fun toString(): String = text
}

class RuleEngine(val settings: FilterSettings, cloudText: String) {
    private data class Compiled(val rule: Rule, val literal: String?, val pattern: Pattern?)
    private val compiled = mutableListOf<Compiled>()
    val rejected = mutableListOf<RejectedRule>()
    val categories: Map<String, Int>
    val count: Int get() = compiled.size
    private val whitelist = settings.whitelist.map(RuleParser::handle).toSet()
    private val activeNamePresets = settings.nameCharPresets.filter { it in NameSymbolDictionary.presetIds }
    private val activeNameSymbols = settings.nameCharSymbols.asSequence()
        .map { it.take(NameSymbolDictionary.MAX_SYMBOL_LENGTH) }
        .filter { it.isNotEmpty() && !it.all { c -> c == ' ' || c == '\t' || c == '\r' || c == '\n' } }
        .take(NameSymbolDictionary.MAX_SYMBOLS)
        .map { raw -> raw to NameSymbolDictionary.normalizeForSymbolMatch(raw).lowercase(Locale.ROOT) }
        .filter { it.second.isNotEmpty() }
        .toList()
    private val activeBlockedLanguages = settings.blockedLanguages
        .map(LanguageCatalog::normalizeCode)
        .filter { it.isNotEmpty() }
        .toSet()
    private val activeAllowedLanguages = settings.allowedLanguages
        .map(LanguageCatalog::normalizeCode)
        .filter { it.isNotEmpty() }
        .toSet()

    init {
        val parsedCloud = RuleParser.parse(cloudText)
        categories = parsedCloud.groupingBy { it.category }.eachCount()
        val cloud = if (settings.cloudEnabled) parsedCloud.filter { it.category !in settings.disabledCategories } else emptyList()
        val custom = RuleParser.parse(settings.customRules).map { it.copy(category = "自定义") }
        (cloud + custom).distinctBy { it.text }.take(15_000).forEach { rule ->
            try {
                require(rule.text.length <= 1000) { "规则超过 1000 字符" }
                val end = rule.text.lastIndexOf('/')
                if (rule.text.startsWith('/') && end > 0) {
                    val flags = rule.text.substring(end + 1)
                    require(flags.all { it in "imgysu" }) { "不支持的 JavaScript 正则标志" }
                    var options = 0
                    if ('i' in flags) options = options or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
                    if ('m' in flags) options = options or Pattern.MULTILINE
                    if ('s' in flags) options = options or Pattern.DOTALL
                    val body = rule.text.substring(1, end)
                        .replace("\\u{", "\\x{")
                    // Unsupported JS Unicode properties are reported, never treated as plain words.
                    compiled += Compiled(rule, null, Pattern.compile(body, options))
                } else compiled += Compiled(rule, rule.text.lowercase(Locale.ROOT), null)
            } catch (e: IllegalArgumentException) {
                rejected += RejectedRule(rule.text, e.message?.lineSequence()?.firstOrNull() ?: "无效正则")
            }
        }
    }

    fun isWhitelisted(handle: String): Boolean = RuleParser.handle(handle).let { it.isNotEmpty() && it in whitelist }

    fun matchNameChars(tweet: Tweet): Match? {
        if (!settings.enabled || !settings.blockNameChars ||
            (activeNamePresets.isEmpty() && activeNameSymbols.isEmpty())) return null
        if (!isWhitelisted(tweet.handle)) {
            NameSymbolDictionary.findMatch(tweet.name.take(512), activeNamePresets, activeNameSymbols)
                ?.let { return Match("昵称", it, "名称字符", tweet.handle) }
            NameSymbolDictionary.findMatch(tweet.handle.take(128), activeNamePresets, activeNameSymbols)
                ?.let { return Match("用户名", it, "名称字符", tweet.handle) }
        }
        if (tweet.hasRepostedTweet && !isWhitelisted(tweet.repostedAuthorHandle)) {
            NameSymbolDictionary.findMatch(tweet.repostedAuthorName.take(512), activeNamePresets, activeNameSymbols)
                ?.let { return Match("昵称", it, "名称字符", tweet.repostedAuthorHandle) }
            NameSymbolDictionary.findMatch(tweet.repostedAuthorHandle.take(128), activeNamePresets, activeNameSymbols)
                ?.let { return Match("用户名", it, "名称字符", tweet.repostedAuthorHandle) }
        }
        return null
    }

    fun matchNonFollowedBlue(
        tweet: Tweet,
        repostedByFollowed: Boolean = false,
        repliedByFollowed: Boolean = false,
    ): Match? {
        if (!settings.enabled || !settings.blockNonFollowedBlue || repostedByFollowed) return null
        if (settings.preserveFollowedBlueReplies && repliedByFollowed) return null
        if (!tweet.hasRepostedTweet && tweet.isReply && !settings.blockNonFollowedBlueReplies) return null
        if (tweet.isFollowing || tweet.isSelf || isWhitelisted(tweet.handle)) return null
        if (tweet.hasRepostedTweet) {
            if (tweet.repostedAuthorFollowing || tweet.repostedAuthorSelf || isWhitelisted(tweet.repostedAuthorHandle)) {
                return null
            }
            if (tweet.repostedAuthorBlueVerified || tweet.isBlueVerified) {
                val target = if (tweet.repostedAuthorBlueVerified && tweet.repostedAuthorHandle.isNotBlank()) {
                    tweet.repostedAuthorHandle
                } else tweet.handle
                return Match("未关注蓝色认证", "is_blue_verified", "蓝色认证", target)
            }
            return null
        }
        return if (tweet.isBlueVerified) Match("未关注蓝色认证", "is_blue_verified", "蓝色认证", tweet.handle) else null
    }

    fun matchLanguage(tweet: Tweet): Match? {
        if (!settings.enabled || !settings.blockLanguages) return null
        if (isWhitelisted(tweet.handle)) return null
        if (tweet.hasRepostedTweet && isWhitelisted(tweet.repostedAuthorHandle)) return null
        val resolved = LanguageCatalog.resolveLanguage(tweet.lang, tweet.text)
        if (resolved.isEmpty()) return null
        val blocked = if (settings.languageFilterAllowlist) {
            activeAllowedLanguages.isNotEmpty() && resolved !in activeAllowedLanguages
        } else {
            resolved in activeBlockedLanguages
        }
        if (!blocked) return null
        val target = if (tweet.hasRepostedTweet && tweet.repostedAuthorHandle.isNotBlank()) {
            tweet.repostedAuthorHandle
        } else tweet.handle
        return Match("语言", "lang:$resolved", "语言过滤", target)
    }

    fun match(tweet: Tweet): Match? {
        if (!settings.enabled) return null
        matchNameChars(tweet)?.let { return it }
        matchLanguage(tweet)?.let { return it }
        val inReplyScope = !settings.onlyReplies || tweet.isReply
        if (RuleParser.handle(tweet.handle) in whitelist ||
            (!inReplyScope && !settings.blockKeywordTweets)) return null
        val fields = buildList {
            add("正文" to RuleParser.clean(tweet.text, 32_768))
            tweet.urls.take(32).forEach { add("正文" to RuleParser.clean(it, 2048)) }
            // The extra scope is for post content; author-name scope remains unchanged.
            if (settings.checkNames && inReplyScope) {
                add("昵称" to RuleParser.clean(tweet.name, 512))
                add("用户名" to tweet.handle.take(128))
            }
        }
        val budget = Budget()
        for ((field, text) in fields) {
            val lower = text.lowercase(Locale.ROOT)
            val bounded = BoundedText(text, budget)
            for (entry in compiled) {
                val matches = if (entry.literal != null) lower.contains(entry.literal) else try {
                    entry.pattern!!.matcher(bounded).find()
                } catch (_: BudgetExceeded) { false } catch (_: StackOverflowError) { false }
                if (matches) return Match(field, entry.rule.text, entry.rule.category)
            }
        }
        return null
    }
}

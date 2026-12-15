package io.github.xblocker.core

import org.json.JSONArray
import org.json.JSONObject

object ConfigCodec {
    fun encode(settings: FilterSettings): JSONObject = JSONObject().apply {
        put("enabled", settings.enabled); put("cloudEnabled", settings.cloudEnabled)
        put("onlyReplies", settings.onlyReplies); put("checkNames", settings.checkNames)
        put("blockPromoted", settings.blockPromoted); put("customRules", settings.customRules)
        put("blockReposts", settings.blockReposts)
        put("preserveProfileReposts", settings.preserveProfileReposts)
        put("blockKeywordTweets", settings.blockKeywordTweets)
        put("blockNonFollowedBlue", settings.blockNonFollowedBlue)
        put("blockNonFollowedBlueReplies", settings.blockNonFollowedBlueReplies)
        put("preserveFollowedBlueReplies", settings.preserveFollowedBlueReplies)
        put("blockNameChars", settings.blockNameChars)
        put("nameCharPresets", JSONArray(settings.nameCharPresets.toList()))
        put("nameCharSymbols", JSONArray(settings.nameCharSymbols.toList()))
        put("blockLanguages", settings.blockLanguages)
        put("languageFilterAllowlist", settings.languageFilterAllowlist)
        put("blockedLanguages", JSONArray(settings.blockedLanguages.toList()))
        put("allowedLanguages", JSONArray(settings.allowedLanguages.toList()))
        put("disabledCategories", JSONArray(settings.disabledCategories.toList()))
        put("whitelist", JSONArray(settings.whitelist.toList()))
    }
    fun decode(json: JSONObject): FilterSettings = FilterSettings(
        enabled = json.optBoolean("enabled", true), cloudEnabled = json.optBoolean("cloudEnabled", true),
        onlyReplies = json.optBoolean("onlyReplies", true), checkNames = json.optBoolean("checkNames", true),
        blockPromoted = json.optBoolean("blockPromoted", true), customRules = json.optString("customRules"),
        disabledCategories = if (json.has("disabledCategories")) strings(json.optJSONArray("disabledCategories")) else setOf("仇恨用语"),
        whitelist = strings(json.optJSONArray("whitelist")),
        blockReposts = json.optBoolean("blockReposts", false),
        preserveProfileReposts = json.optBoolean("preserveProfileReposts", true),
        blockKeywordTweets = json.optBoolean("blockKeywordTweets", false),
        blockNonFollowedBlue = json.optBoolean("blockNonFollowedBlue", false),
        blockNonFollowedBlueReplies = json.optBoolean("blockNonFollowedBlueReplies", true),
        preserveFollowedBlueReplies = json.optBoolean("preserveFollowedBlueReplies", true),
        blockNameChars = json.optBoolean("blockNameChars", false),
        nameCharPresets = strings(json.optJSONArray("nameCharPresets")),
        nameCharSymbols = nonEmptyStrings(json.optJSONArray("nameCharSymbols")),
        blockLanguages = json.optBoolean("blockLanguages", false),
        languageFilterAllowlist = json.optBoolean("languageFilterAllowlist", false),
        blockedLanguages = strings(json.optJSONArray("blockedLanguages"))
            .map(LanguageCatalog::normalizeCode).filter { it.isNotEmpty() }.toSet(),
        allowedLanguages = strings(json.optJSONArray("allowedLanguages"))
            .map(LanguageCatalog::normalizeCode).filter { it.isNotEmpty() }.toSet(),
    )
    private fun strings(array: JSONArray?): Set<String> = if (array == null) emptySet() else
        (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }.toSet()
    private fun nonEmptyStrings(array: JSONArray?): Set<String> = if (array == null) emptySet() else
        (0 until array.length()).map { array.optString(it) }
            .filter { it.isNotEmpty() && !it.all { c -> c == ' ' || c == '\t' || c == '\r' || c == '\n' } }
            .toSet()
}

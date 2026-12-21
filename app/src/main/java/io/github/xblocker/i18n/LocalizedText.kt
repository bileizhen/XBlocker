package io.github.xblocker.i18n

import android.content.Context
import io.github.xblocker.R

/** Core labels and persisted errors remain stable across language changes. */
object LocalizedText {
    internal fun isLocalizedRuleDescriptor(category: String, rule: String): Boolean = when {
        (category == "语言过滤" || category == "语言黑名单") && rule.startsWith("lang:") -> true
        category == "名称字符" && rule in io.github.xblocker.core.NameSymbolDictionary.presetIds -> true
        else -> false
    }

    /** Localizes only generated rule descriptors (language codes and name-character presets); literal keywords remain verbatim. */
    fun resolveMatchedRule(context: Context, category: String, rule: String): String =
        if (isLocalizedRuleDescriptor(category, rule)) resolve(context, rule) else rule

    fun resolve(context: Context, value: String): String {
        if (value.startsWith("同步失败，保留本地词库：")) {
            return context.getString(R.string.sync_failed, resolve(context, value.substringAfter("：")))
        }
        if (value.startsWith("数据入口初始化失败：")) {
            return context.getString(R.string.adapter_initialization_failed, value.substringAfter("："))
        }
        if (value.startsWith("过滤已跳过：")) {
            return context.getString(R.string.filtering_skipped, value.substringAfter("："))
        }
        if (value.startsWith("lang:")) {
            val code = value.removePrefix("lang:")
            val entry = io.github.xblocker.core.LanguageCatalog.byCode(code) ?: return code
            val locale = context.resources.configuration.locales[0]
            val name = when {
                locale.language != "zh" -> entry.nameEn
                locale.script.equals("Hant", ignoreCase = true) ||
                    locale.country in setOf("TW", "HK", "MO") -> entry.nameZhHant
                else -> entry.nameZhHans
            }
            return "$name (${entry.code})"
        }
        val id = when (value) {
            "未找到兼容的数据入口，需要适配此 X 版本" -> R.string.adapter_not_supported
            "常规屏蔽词" -> R.string.category_general
            "仇恨用语" -> R.string.category_hate
            "用户名" -> R.string.category_username
            "自定义" -> R.string.category_custom
            "正文" -> R.string.field_text
            "昵称" -> R.string.field_name
            "推广" -> R.string.category_promoted
            "推广广告" -> R.string.reason_promoted
            "视频广告" -> R.string.category_video_ads
            "转帖" -> R.string.category_reposts
            "时间线转帖" -> R.string.reason_repost
            "蓝色认证", "蓝勾" -> R.string.category_blue_verified
            "未关注蓝色认证", "非关注蓝勾" -> R.string.reason_non_followed_blue
            "名称字符" -> R.string.category_name_chars
            "语言过滤", "语言黑名单" -> R.string.category_language_filter
            "语言" -> R.string.field_language
            "preset:any_flag" -> R.string.preset_any_flag_title
            "preset:lgbtq" -> R.string.preset_lgbtq_title
            "preset:fancy_font" -> R.string.preset_fancy_font_title
            "preset:enclosed" -> R.string.preset_enclosed_title
            "preset:zalgo" -> R.string.preset_zalgo_title
            "preset:invisible" -> R.string.preset_invisible_title
            "preset:decorative" -> R.string.preset_decorative_title
            "规则超过 1000 字符" -> R.string.rule_too_long
            "不支持的 JavaScript 正则标志" -> R.string.regex_flags
            "无效正则" -> R.string.invalid_regex
            "词库超过大小限制" -> R.string.rules_too_large
            "词库格式无效" -> R.string.rules_invalid
            "无法获取词库" -> R.string.rules_unavailable
            "更新信息过大" -> R.string.release_too_large
            "APK 文件过大" -> R.string.apk_too_large
            "下载内容为空" -> R.string.download_empty
            "无法保存更新文件" -> R.string.update_save_failed
            "更新文件不存在" -> R.string.update_missing
            "LSPosed 服务未连接" -> R.string.service_disconnected
            "授权未完成" -> R.string.authorization_incomplete_title
            "请求发送失败" -> R.string.request_failed
            else -> return value
        }
        return context.getString(id)
    }
}

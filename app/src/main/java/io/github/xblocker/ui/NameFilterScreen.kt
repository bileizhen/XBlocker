package io.github.xblocker.ui

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.xblocker.R
import io.github.xblocker.core.NameSymbolDictionary
import io.github.xblocker.core.SymbolEntry
import io.github.xblocker.i18n.LocalizedText
import io.github.xblocker.ui.util.BlurredBar
import io.github.xblocker.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NameFilterScreen(
    state: UiState,
    vm: MainViewModel,
    enableBlur: Boolean,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val focus = LocalFocusManager.current
    val settings = state.settings
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop(enableBlur)
    val surfaceColor = MiuixTheme.colorScheme.surface
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var customInput by rememberSaveable { mutableStateOf("") }

    val totalSelected = settings.nameCharPresets.size + settings.nameCharSymbols.size
    val query = searchQuery.trim().lowercase(Locale.ROOT)
    val filteredPresets = remember(query, resources) {
        if (query.isEmpty()) NameSymbolDictionary.presets
        else NameSymbolDictionary.presets.filter { preset ->
            val title = LocalizedText.resolve(context, preset.id).lowercase(Locale.ROOT)
            val summary = resources.getString(presetSummaryRes(preset.id)).lowercase(Locale.ROOT)
            title.contains(query) || summary.contains(query) || preset.example.lowercase(Locale.ROOT).contains(query)
        }
    }
    val filteredCategories = remember(query, resources) {
        NameSymbolDictionary.categories.mapNotNull { category ->
            val items = if (query.isEmpty()) category.items else category.items.filter { entry ->
                entry.token.lowercase(Locale.ROOT).contains(query) ||
                    entry.labelZhHans.lowercase(Locale.ROOT).contains(query) ||
                    entry.labelZhHant.lowercase(Locale.ROOT).contains(query) ||
                    entry.labelEn.lowercase(Locale.ROOT).contains(query) ||
                    entry.keywords.lowercase(Locale.ROOT).contains(query)
            }
            if (items.isEmpty()) null else category.copy(items = items)
        }
    }

    fun addCustomSymbol() {
        val candidate = customInput
        if (candidate.isEmpty() || candidate.all { it == ' ' || it == '\t' || it == '\r' || it == '\n' }) {
            vm.message(resources.getString(R.string.enter_non_empty_symbol))
            return
        }
        if (candidate in settings.nameCharSymbols) {
            vm.message(resources.getString(R.string.symbol_already_added))
            return
        }
        if (settings.nameCharSymbols.size >= NameSymbolDictionary.MAX_SYMBOLS) {
            vm.message(resources.getString(R.string.symbol_limit_reached, NameSymbolDictionary.MAX_SYMBOLS))
            return
        }
        vm.update { it.copy(nameCharSymbols = it.nameCharSymbols + candidate) }
        customInput = ""
        focus.clearFocus()
    }

    Scaffold(
        topBar = {
            BlurredBar(backdrop) {
                TopAppBar(
                    title = resources.getString(R.string.name_char_filter),
                    color = if (backdrop != null) Color.Transparent else surfaceColor,
                    scrollBehavior = scrollBehavior,
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ArrowBack,
                                resources.getString(R.string.back),
                                tint = MiuixTheme.colorScheme.onSurface,
                            )
                        }
                    },
                )
            }
        },
    ) { padding ->
        Box(
            Modifier.fillMaxSize()
                .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().background(surfaceColor)
                    .imePadding()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .padding(horizontal = 12.dp),
                contentPadding = PaddingValues(
                    top = padding.calculateTopPadding() + 12.dp,
                    bottom = padding.calculateBottomPadding() + 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "master-switch") {
                    Card {
                        SuperSwitch(
                            title = resources.getString(R.string.enable_name_char_filter),
                            summary = resources.getString(
                                R.string.name_char_filter_summary,
                                settings.nameCharPresets.size,
                                settings.nameCharSymbols.size,
                            ),
                            checked = settings.blockNameChars,
                            onCheckedChange = { enabled -> vm.update { it.copy(blockNameChars = enabled) } },
                        )
                        if (totalSelected > 0) {
                            BasicComponent(
                                title = resources.getString(R.string.selected_name_rules_count, totalSelected),
                                endActions = {
                                    TextButton(
                                        resources.getString(R.string.clear),
                                        onClick = {
                                            vm.update { it.copy(nameCharPresets = emptySet(), nameCharSymbols = emptySet()) }
                                        },
                                        minHeight = 36.dp,
                                        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        textStyle = TextStyle(fontSize = 13.sp),
                                    )
                                },
                            )
                        }
                    }
                }

                if (totalSelected > 0 && !settings.blockNameChars) {
                    item(key = "disabled-hint") {
                        Text(
                            resources.getString(R.string.name_char_filter_disabled_hint),
                            modifier = Modifier.padding(horizontal = 6.dp),
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }

                item(key = "search-custom") {
                    Card(insideMargin = PaddingValues(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            TextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it.take(100) },
                                label = resources.getString(R.string.search_symbol_dictionary),
                                useLabelAsPlaceholder = true,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                textStyle = TextStyle(fontSize = 15.sp),
                                insideMargin = DpSize(16.dp, 12.dp),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                                trailingIcon = if (searchQuery.isNotEmpty()) {
                                    {
                                        IconButton(onClick = { searchQuery = "" }) {
                                            Text("×", fontSize = 22.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                        }
                                    }
                                } else null,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TextField(
                                    value = customInput,
                                    onValueChange = { if (it.length <= NameSymbolDictionary.MAX_SYMBOL_LENGTH) customInput = it },
                                    label = resources.getString(R.string.custom_name_char_hint),
                                    useLabelAsPlaceholder = true,
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    textStyle = TextStyle(fontSize = 15.sp),
                                    insideMargin = DpSize(16.dp, 12.dp),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = { addCustomSymbol() }),
                                )
                                TextButton(
                                    resources.getString(R.string.add_custom_symbol),
                                    onClick = { addCustomSymbol() },
                                    minHeight = 44.dp,
                                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                                    colors = ButtonDefaults.textButtonColorsPrimary(),
                                    textStyle = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                                )
                            }
                            if (totalSelected > 0) {
                                HorizontalDivider()
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    NameSymbolDictionary.presets.filter { it.id in settings.nameCharPresets }.forEach { preset ->
                                        FilterSelectableChip(
                                            label = "${LocalizedText.resolve(context, preset.id)} ×",
                                            selected = true,
                                            onClick = {
                                                vm.update { it.copy(nameCharPresets = it.nameCharPresets - preset.id) }
                                            },
                                        )
                                    }
                                    settings.nameCharSymbols.forEach { symbol ->
                                        FilterSelectableChip(
                                            label = "${formatSymbolForChip(symbol)} ×",
                                            selected = true,
                                            onClick = {
                                                vm.update { it.copy(nameCharSymbols = it.nameCharSymbols - symbol) }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (filteredPresets.isNotEmpty()) {
                    item(key = "presets-title") {
                        SmallTitle(
                            resources.getString(R.string.smart_char_presets),
                            insideMargin = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    item(key = "presets-card") {
                        Card {
                            filteredPresets.forEach { preset ->
                                SuperSwitch(
                                    title = LocalizedText.resolve(context, preset.id),
                                    summary = "${resources.getString(presetSummaryRes(preset.id))}\n${preset.example}",
                                    checked = preset.id in settings.nameCharPresets,
                                    onCheckedChange = { checked ->
                                        vm.update {
                                            it.copy(
                                                nameCharPresets = if (checked) it.nameCharPresets + preset.id
                                                else it.nameCharPresets - preset.id,
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                if (filteredCategories.isEmpty() && filteredPresets.isEmpty()) {
                    item(key = "dict-empty") {
                        Card(insideMargin = PaddingValues(20.dp)) {
                            Text(
                                resources.getString(R.string.dict_no_matches),
                                fontSize = 14.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                } else {
                    filteredCategories.forEach { category ->
                        item(key = "cat-header-${category.id}") {
                            val selectedCount = category.items.count { it.token in settings.nameCharSymbols }
                            val allSelected = selectedCount == category.items.size
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "${resources.getString(categoryTitleRes(category.id))} ($selectedCount/${category.items.size})",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    resources.getString(if (allSelected) R.string.media_select_none else R.string.media_select_all),
                                    minHeight = 34.dp,
                                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    textStyle = TextStyle(fontSize = 12.sp),
                                    onClick = {
                                        val categoryTokens = category.items.map { it.token }
                                        if (allSelected) {
                                            vm.update { it.copy(nameCharSymbols = it.nameCharSymbols - categoryTokens.toSet()) }
                                        } else {
                                            val missing = categoryTokens.filter { it !in settings.nameCharSymbols }
                                            val remaining = (NameSymbolDictionary.MAX_SYMBOLS - settings.nameCharSymbols.size).coerceAtLeast(0)
                                            if (missing.size > remaining) {
                                                vm.message(resources.getString(R.string.symbol_limit_reached, NameSymbolDictionary.MAX_SYMBOLS))
                                            }
                                            if (remaining > 0) {
                                                vm.update { it.copy(nameCharSymbols = it.nameCharSymbols + missing.take(remaining)) }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                        item(key = "cat-card-${category.id}") {
                            Card(insideMargin = PaddingValues(12.dp)) {
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    category.items.forEach { entry ->
                                        val isSelected = entry.token in settings.nameCharSymbols
                                        val entryLabel = localizedEntryLabel(resources, entry)
                                        FilterSelectableChip(
                                            label = if (entryLabel == entry.token) entry.token else "${entry.token} $entryLabel",
                                            selected = isSelected,
                                            onClick = {
                                                if (isSelected) {
                                                    vm.update { it.copy(nameCharSymbols = it.nameCharSymbols - entry.token) }
                                                } else if (settings.nameCharSymbols.size >= NameSymbolDictionary.MAX_SYMBOLS) {
                                                    vm.message(resources.getString(R.string.symbol_limit_reached, NameSymbolDictionary.MAX_SYMBOLS))
                                                } else {
                                                    vm.update { it.copy(nameCharSymbols = it.nameCharSymbols + entry.token) }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun FilterSelectableChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    val bgColor = if (selected) colors.primary.copy(alpha = 0.14f) else colors.surfaceVariant.copy(alpha = 0.45f)
    val borderColor = if (selected) colors.primary else colors.outline.copy(alpha = 0.35f)
    val textColor = if (selected) colors.primary else colors.onSurface
    Box(
        modifier = Modifier
            .clip(shape)
            .background(bgColor)
            .border(1.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = textColor,
            maxLines = 1,
        )
    }
}

private fun presetSummaryRes(presetId: String): Int = when (presetId) {
    NameSymbolDictionary.PRESET_ANY_FLAG -> R.string.preset_any_flag_summary
    NameSymbolDictionary.PRESET_LGBTQ -> R.string.preset_lgbtq_summary
    NameSymbolDictionary.PRESET_FANCY_FONT -> R.string.preset_fancy_font_summary
    NameSymbolDictionary.PRESET_ENCLOSED -> R.string.preset_enclosed_summary
    NameSymbolDictionary.PRESET_ZALGO -> R.string.preset_zalgo_summary
    NameSymbolDictionary.PRESET_INVISIBLE -> R.string.preset_invisible_summary
    else -> R.string.preset_decorative_summary
}

private fun categoryTitleRes(categoryId: String): Int = when (categoryId) {
    "lgbtq_identity" -> R.string.dict_cat_lgbtq_identity
    "community_identity" -> R.string.dict_cat_community_identity
    "flags_special" -> R.string.dict_cat_flags_special
    "flags_regions" -> R.string.dict_cat_flags_regions
    "signs_ideology" -> R.string.dict_cat_signs_ideology
    "crypto_promo" -> R.string.dict_cat_crypto_promo
    else -> R.string.dict_cat_weird_decorative
}

internal fun isTraditionalChineseLocale(resources: Resources): Boolean {
    val locale = resources.configuration.locales[0]
    return locale.language == "zh" && (locale.script.equals("Hant", ignoreCase = true) ||
        locale.country in setOf("TW", "HK", "MO"))
}

private fun localizedEntryLabel(resources: Resources, entry: SymbolEntry): String {
    val locale = resources.configuration.locales[0]
    return when {
        locale.language != "zh" -> entry.labelEn
        isTraditionalChineseLocale(resources) -> entry.labelZhHant
        else -> entry.labelZhHans
    }
}

private fun formatSymbolForChip(token: String): String {
    var allInvisible = token.isNotEmpty()
    val codes = ArrayList<String>()
    var offset = 0
    while (offset < token.length) {
        val cp = token.codePointAt(offset)
        offset += Character.charCount(cp)
        val invisible = Character.getType(cp) == Character.FORMAT.toInt() ||
            Character.isWhitespace(cp) ||
            cp in setOf(0x034F, 0x115F, 0x1160, 0x3164, 0xFFA0, 0x2800)
        if (!invisible) {
            allInvisible = false
            break
        }
        codes += "U+%04X".format(Locale.ROOT, cp)
    }
    return if (allInvisible) codes.joinToString(" ") else token
}

package io.github.xblocker.ui

import android.content.res.Resources
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.xblocker.R
import io.github.xblocker.core.LanguageCatalog
import io.github.xblocker.core.LanguageEntry
import io.github.xblocker.ui.util.BlurredBar
import io.github.xblocker.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LanguageFilterScreen(
    state: UiState,
    vm: MainViewModel,
    enableBlur: Boolean,
    onBack: () -> Unit,
) {
    val resources = LocalResources.current
    val focus = LocalFocusManager.current
    val settings = state.settings
    val isAllowlist = settings.languageFilterAllowlist
    val activeSet = if (isAllowlist) settings.allowedLanguages else settings.blockedLanguages
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop(enableBlur)
    val surfaceColor = MiuixTheme.colorScheme.surface
    var searchQuery by rememberSaveable { mutableStateOf("") }

    fun updateActiveSet(transform: (Set<String>) -> Set<String>) {
        vm.update { current ->
            if (isAllowlist) current.copy(allowedLanguages = transform(current.allowedLanguages))
            else current.copy(blockedLanguages = transform(current.blockedLanguages))
        }
    }

    val query = searchQuery.trim().lowercase(Locale.ROOT)
    val filteredLanguages = remember(query) {
        if (query.isEmpty()) LanguageCatalog.languages
        else LanguageCatalog.languages.filter { entry ->
            entry.code.lowercase(Locale.ROOT).contains(query) ||
                entry.nameZhHans.lowercase(Locale.ROOT).contains(query) ||
                entry.nameZhHant.lowercase(Locale.ROOT).contains(query) ||
                entry.nameEn.lowercase(Locale.ROOT).contains(query) ||
                entry.nativeName.lowercase(Locale.ROOT).contains(query) ||
                entry.keywords.lowercase(Locale.ROOT).contains(query)
        }
    }

    Scaffold(
        topBar = {
            BlurredBar(backdrop) {
                TopAppBar(
                    title = resources.getString(R.string.language_filter),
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
                item(key = "lang-master") {
                    Card {
                        SuperSwitch(
                            title = resources.getString(R.string.enable_language_filter),
                            summary = resources.getString(
                                if (isAllowlist) R.string.language_filter_allowlist_summary
                                else R.string.language_filter_blocklist_summary,
                                activeSet.size,
                            ),
                            checked = settings.blockLanguages,
                            onCheckedChange = { enabled -> vm.update { it.copy(blockLanguages = enabled) } },
                        )
                        if (activeSet.isNotEmpty()) {
                            BasicComponent(
                                title = resources.getString(R.string.selected_languages_count, activeSet.size),
                                endActions = {
                                    TextButton(
                                        resources.getString(R.string.clear),
                                        onClick = { updateActiveSet { emptySet() } },
                                        minHeight = 36.dp,
                                        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        textStyle = TextStyle(fontSize = 13.sp),
                                    )
                                },
                            )
                        }
                    }
                }

                item(key = "lang-mode") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TabRow(
                            tabs = listOf(
                                resources.getString(R.string.language_mode_blocklist),
                                resources.getString(R.string.language_mode_allowlist),
                            ),
                            selectedTabIndex = if (isAllowlist) 1 else 0,
                            onTabSelected = { index ->
                                vm.update { it.copy(languageFilterAllowlist = index == 1) }
                            },
                            height = 46.dp,
                        )
                        Text(
                            resources.getString(
                                if (isAllowlist) R.string.language_mode_allowlist_desc
                                else R.string.language_mode_blocklist_desc,
                            ),
                            modifier = Modifier.padding(horizontal = 6.dp),
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }

                if (activeSet.isNotEmpty() && !settings.blockLanguages) {
                    item(key = "lang-disabled-hint") {
                        Text(
                            resources.getString(R.string.language_filter_disabled_hint),
                            modifier = Modifier.padding(horizontal = 6.dp),
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }

                item(key = "lang-search-selected") {
                    Card(insideMargin = PaddingValues(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            TextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it.take(80) },
                                label = resources.getString(R.string.search_languages),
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
                            if (activeSet.isNotEmpty()) {
                                HorizontalDivider()
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    val orderedSelected = LanguageCatalog.languages.filter { it.code in activeSet }
                                    val unknownCodes = (activeSet - LanguageCatalog.allCodes).sorted()
                                    orderedSelected.forEach { entry ->
                                        FilterSelectableChip(
                                            label = "${localizedLanguageName(resources, entry)} (${entry.code}) ×",
                                            selected = true,
                                            onClick = { updateActiveSet { it - entry.code } },
                                        )
                                    }
                                    unknownCodes.forEach { code ->
                                        FilterSelectableChip(
                                            label = "$code ×",
                                            selected = true,
                                            onClick = { updateActiveSet { it - code } },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (filteredLanguages.isEmpty()) {
                    item(key = "lang-empty") {
                        Card(insideMargin = PaddingValues(20.dp)) {
                            Text(
                                resources.getString(R.string.language_no_matches),
                                fontSize = 14.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                } else {
                    item(key = "lang-header") {
                        val selectedVisible = filteredLanguages.count { it.code in activeSet }
                        val allSelected = selectedVisible == filteredLanguages.size
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${resources.getString(R.string.language_list_title)} ($selectedVisible/${filteredLanguages.size})",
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
                                    val visibleCodes = filteredLanguages.map { it.code }.toSet()
                                    updateActiveSet { if (allSelected) it - visibleCodes else it + visibleCodes }
                                },
                            )
                        }
                    }
                    item(key = "lang-list") {
                        Card(insideMargin = PaddingValues(12.dp)) {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                filteredLanguages.forEach { entry ->
                                    val isSelected = entry.code in activeSet
                                    FilterSelectableChip(
                                        label = "${localizedLanguageName(resources, entry)} (${entry.code})",
                                        selected = isSelected,
                                        onClick = {
                                            updateActiveSet { if (isSelected) it - entry.code else it + entry.code }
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

internal fun localizedLanguageName(resources: Resources, entry: LanguageEntry): String {
    val locale = resources.configuration.locales[0]
    return when {
        locale.language != "zh" -> entry.nameEn
        isTraditionalChineseLocale(resources) -> entry.nameZhHant
        else -> entry.nameZhHans
    }
}

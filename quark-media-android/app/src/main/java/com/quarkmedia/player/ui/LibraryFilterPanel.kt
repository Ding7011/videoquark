package com.quarkmedia.player.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.quarkmedia.player.domain.*
import com.quarkmedia.player.ui.theme.QuarkIcons
import com.quarkmedia.player.ui.theme.QuarkSpacing
import com.quarkmedia.player.ui.theme.QuarkTheme
import com.quarkmedia.player.ui.theme.tabular

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryFilterPanelContent(
    label: String,
    draft: LibraryFilterState,
    facets: LibraryFacets,
    previewCount: Int,
    onDraftChange: (LibraryFilterState) -> Unit,
    onReset: () -> Unit,
    onApply: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = QuarkTheme.palette
    var showDecades by remember(draft.selectedYear) {
        mutableStateOf(draft.selectedYear is YearFilter.Decade)
    }

    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "筛选$label",
                Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                color = palette.ink
            )
            IconButton(onClick = onClose, modifier = Modifier.size(QuarkSpacing.MinTouchTarget)) {
                Icon(QuarkIcons.Clear, contentDescription = "关闭筛选", tint = palette.sub)
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = palette.rule)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            if (facets.genres.isNotEmpty()) {
                FilterSection("类型（可多选）") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        facets.genres.forEach { option ->
                            val selected = option.value in draft.selectedGenreIds
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    val next = if (selected) draft.selectedGenreIds - option.value
                                    else draft.selectedGenreIds + option.value
                                    onDraftChange(draft.copy(selectedGenreIds = next))
                                },
                                label = { Text("${option.label} (${option.count})") }
                            )
                        }
                    }
                }
            }

            if (facets.regions.isNotEmpty()) {
                FilterSection("地区") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        facets.regions.forEach { option ->
                            val selected = draft.selectedRegion == option.value
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    onDraftChange(draft.copy(selectedRegion = if (selected) null else option.value))
                                },
                                label = { Text("${option.label} (${option.count})") }
                            )
                        }
                    }
                }
            }

            if (facets.recentYears.isNotEmpty() || facets.decades.isNotEmpty()) {
                FilterSection("年份") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        facets.recentYears.forEach { option ->
                            val target = YearFilter.Exact(option.value)
                            val selected = draft.selectedYear == target
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    onDraftChange(draft.copy(selectedYear = if (selected) null else target))
                                },
                                label = { Text(option.label) }
                            )
                        }
                        if (facets.decades.isNotEmpty()) {
                            AssistChip(
                                onClick = { showDecades = !showDecades },
                                label = { Text(if (showDecades) "收起年代" else "更多年份") }
                            )
                        }
                    }
                    if (showDecades && facets.decades.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            facets.decades.forEach { option ->
                                val target = YearFilter.Decade(option.value)
                                val selected = draft.selectedYear == target
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        onDraftChange(draft.copy(selectedYear = if (selected) null else target))
                                    },
                                    label = { Text("${option.label} (${option.count})") }
                                )
                            }
                        }
                    }
                }
            }

            FilterSection("评分") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    LibraryFilterEngine.ratingThresholds.forEach { score ->
                        val selected = draft.minRating == score
                        FilterChip(
                            selected = selected,
                            onClick = {
                                onDraftChange(draft.copy(minRating = if (selected) null else score))
                            },
                            label = { Text("$score 分以上") }
                        )
                    }
                }
            }

            if (facets.sources.size > 1 || draft.selectedSourceKey != null) {
                FilterSection("来源目录") {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        facets.sources.forEach { option ->
                            val selected = draft.selectedSourceKey == option.value
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    onDraftChange(draft.copy(selectedSourceKey = if (selected) null else option.value))
                                },
                                label = { Text("${option.label} (${option.count})") }
                            )
                        }
                    }
                }
            }

            FilterSection("匹配状态") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MatchFilter.entries.forEach { mode ->
                        val selected = draft.matchFilter == mode
                        FilterChip(
                            selected = selected,
                            onClick = { onDraftChange(draft.copy(matchFilter = mode)) },
                            label = {
                                val text = if (mode == MatchFilter.UNMATCHED && facets.unmatchedCount > 0) {
                                    "${mode.label} (${facets.unmatchedCount})"
                                } else {
                                    mode.label
                                }
                                Text(text)
                            }
                        )
                    }
                }
            }

            if (facets.updatingMetadataCount > 0) {
                Text(
                    "部分影片分类信息仍在后台更新中，更新完成后筛选结果会自动刷新。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.sub
                )
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = palette.rule)
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
            if (previewCount == 0 && draft.hasFilters) {
                Text(
                    "暂无匹配结果，可调整或重置筛选条件",
                    Modifier.padding(bottom = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.alert
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onReset,
                    enabled = draft.hasFilters,
                    modifier = Modifier.heightIn(min = 46.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("重置")
                }
                Button(
                    onClick = onApply,
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        text = if (previewCount > 0) "查看 $previewCount 部$label" else "暂无匹配结果",
                        style = MaterialTheme.typography.labelLarge.tabular,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    val palette = QuarkTheme.palette
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = palette.sub,
            modifier = Modifier.semantics { heading() }
        )
        content()
    }
}

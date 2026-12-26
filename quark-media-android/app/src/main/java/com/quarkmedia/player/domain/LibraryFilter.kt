package com.quarkmedia.player.domain

import com.quarkmedia.player.data.local.*
import com.quarkmedia.player.data.tmdb.TmdbCatalog
import java.text.Collator
import java.util.Locale

sealed interface YearFilter {
    val label: String

    data class Exact(val year: Int) : YearFilter {
        override val label: String get() = "${year}年"
    }

    data class Decade(val startYear: Int) : YearFilter {
        override val label: String get() = "${startYear}年代"
    }
}

enum class MatchFilter(val label: String) {
    ALL("全部"),
    MATCHED("已匹配"),
    UNMATCHED("未匹配")
}

enum class LibrarySort {
    UPDATED,
    RATING,
    YEAR,
    TITLE;

    fun label(mediaType: String): String = when (this) {
        UPDATED -> "最近更新"
        RATING -> "评分最高"
        YEAR -> if (mediaType == MediaType.TV) "首播最新" else "上映最新"
        TITLE -> "名称"
    }
}

data class LibraryFilterState(
    val selectedGenreIds: Set<Int> = emptySet(),
    val selectedRegion: String? = null,
    val selectedYear: YearFilter? = null,
    val minRating: Int? = null,
    val selectedSourceKey: String? = null,
    val matchFilter: MatchFilter = MatchFilter.ALL,
    val sortBy: LibrarySort = LibrarySort.UPDATED
) {
    val activeDimensionCount: Int
        get() {
            var count = 0
            if (selectedGenreIds.isNotEmpty()) count++
            if (selectedRegion != null) count++
            if (selectedYear != null) count++
            if (minRating != null) count++
            if (selectedSourceKey != null) count++
            if (matchFilter != MatchFilter.ALL) count++
            return count
        }

    val hasFilters: Boolean get() = activeDimensionCount > 0

    val hasExtraFilters: Boolean
        get() = selectedRegion != null ||
            selectedYear != null ||
            minRating != null ||
            selectedSourceKey != null ||
            matchFilter != MatchFilter.ALL

    fun clearFiltersKeepingSort(): LibraryFilterState = LibraryFilterState(sortBy = sortBy)

    fun toggleExclusiveGenre(genreId: Int): LibraryFilterState =
        copy(selectedGenreIds = if (selectedGenreIds == setOf(genreId)) emptySet() else setOf(genreId))
}

data class LibraryFacetOption<T>(
    val value: T,
    val label: String,
    val count: Int
)

data class LibraryFacets(
    val genres: List<LibraryFacetOption<Int>> = emptyList(),
    val regions: List<LibraryFacetOption<String>> = emptyList(),
    val recentYears: List<LibraryFacetOption<Int>> = emptyList(),
    val decades: List<LibraryFacetOption<Int>> = emptyList(),
    val sources: List<LibraryFacetOption<String>> = emptyList(),
    val unmatchedCount: Int = 0,
    val updatingMetadataCount: Int = 0
)

object LibraryFilterEngine {
    val ratingThresholds: List<Int> = listOf(9, 8, 7, 6)

    fun extractFacets(
        allItems: List<LibraryItemEntity>,
        mediaType: String,
        sources: List<MediaSourceEntity> = emptyList()
    ): LibraryFacets {
        val unique = allItems.distinctBy { it.workId }
        val genreCounts = linkedMapOf<Int, Int>()
        val regionCounts = linkedMapOf<String, Int>()
        val yearCounts = linkedMapOf<Int, Int>()
        val decadeCounts = linkedMapOf<Int, Int>()
        val sourceCounts = linkedMapOf<String, Int>()
        var unmatchedCount = 0
        var updatingCount = 0

        for (item in unique) {
            for (gid in TmdbCatalog.parseGenreIds(item.genreIds)) {
                if (TmdbCatalog.genreName(mediaType, gid) != null) {
                    genreCounts[gid] = (genreCounts[gid] ?: 0) + 1
                }
            }
            for (code in TmdbCatalog.parseRegionCodes(item.regionCodes)) {
                regionCounts[code] = (regionCounts[code] ?: 0) + 1
            }
            item.numericYear()?.let { year ->
                yearCounts[year] = (yearCounts[year] ?: 0) + 1
                val decade = (year / 10) * 10
                decadeCounts[decade] = (decadeCounts[decade] ?: 0) + 1
            }
            if (item.sourceKey.isNotBlank()) {
                sourceCounts[item.sourceKey] = (sourceCounts[item.sourceKey] ?: 0) + 1
            }
            if (!item.tmdbMatched) unmatchedCount++
            if ((item.tmdbMatched && item.metaEnrichStatus == MetaEnrichStatus.PENDING) ||
                (!item.tmdbMatched && item.tmdbStatus == TmdbMatchStatus.PENDING && item.recognitionName.isNotBlank())
            ) {
                updatingCount++
            }
        }

        val genreOrder = (if (mediaType == MediaType.TV) TmdbCatalog.tvGenres else TmdbCatalog.movieGenres).keys.toList()
        val genres = genreCounts.entries
            .sortedWith(
                compareByDescending<Map.Entry<Int, Int>> { it.value }
                    .thenBy { genreOrder.indexOf(it.key).let { idx -> if (idx < 0) Int.MAX_VALUE else idx } }
                    .thenBy { it.key }
            )
            .mapNotNull { (id, count) ->
                TmdbCatalog.genreName(mediaType, id)?.let { label -> LibraryFacetOption(id, label, count) }
            }

        val regionOrder = TmdbCatalog.regions.keys.toList()
        val regions = regionCounts.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Int>> { it.value }
                    .thenBy { regionOrder.indexOf(it.key).let { idx -> if (idx < 0) Int.MAX_VALUE else idx } }
                    .thenBy { it.key }
            )
            .map { (code, count) -> LibraryFacetOption(code, TmdbCatalog.regionName(code), count) }

        val recentYears = yearCounts.entries
            .sortedByDescending { it.key }
            .take(5)
            .map { (year, count) -> LibraryFacetOption(year, "${year}年", count) }

        val decades = decadeCounts.entries
            .sortedByDescending { it.key }
            .map { (decade, count) -> LibraryFacetOption(decade, "${decade}年代", count) }

        val enabledSources = sources.filter { it.enabled }
        val sourceOptions = enabledSources
            .filter { source ->
                sourceCounts.containsKey(source.sourceKey) ||
                    source.modeHint == mediaType ||
                    source.modeHint == SourceModeHint.AUTO
            }
            .map { source ->
                LibraryFacetOption(source.sourceKey, source.displayName, sourceCounts[source.sourceKey] ?: 0)
            }

        return LibraryFacets(
            genres = genres,
            regions = regions,
            recentYears = recentYears,
            decades = decades,
            sources = sourceOptions,
            unmatchedCount = unmatchedCount,
            updatingMetadataCount = updatingCount
        )
    }

    fun countMatches(
        allItems: List<LibraryItemEntity>,
        keyword: String,
        filter: LibraryFilterState
    ): Int {
        val query = keyword.trim()
        val seen = hashSetOf<String>()
        var count = 0
        for (item in allItems) {
            if (!seen.add(item.workId)) continue
            if (matches(item, query, filter)) count++
        }
        return count
    }

    fun apply(
        allItems: List<LibraryItemEntity>,
        keyword: String,
        filter: LibraryFilterState
    ): List<LibraryItemEntity> {
        val query = keyword.trim()
        val filtered = allItems.distinctBy { it.workId }.filter { matches(it, query, filter) }
        return sort(filtered, filter.sortBy)
    }

    fun matches(item: LibraryItemEntity, trimmedKeyword: String, filter: LibraryFilterState): Boolean {
        if (trimmedKeyword.isNotEmpty()) {
            val hit = item.title.contains(trimmedKeyword, ignoreCase = true) ||
                item.rawName.contains(trimmedKeyword, ignoreCase = true) ||
                item.recognitionName.contains(trimmedKeyword, ignoreCase = true)
            if (!hit) return false
        }
        if (filter.selectedGenreIds.isNotEmpty()) {
            val genres = TmdbCatalog.parseGenreIds(item.genreIds)
            if (genres.none { it in filter.selectedGenreIds }) return false
        }
        if (filter.selectedRegion != null) {
            val regions = TmdbCatalog.parseRegionCodes(item.regionCodes)
            if (filter.selectedRegion !in regions) return false
        }
        filter.selectedYear?.let { target ->
            val year = item.numericYear() ?: return false
            val ok = when (target) {
                is YearFilter.Exact -> year == target.year
                is YearFilter.Decade -> year in target.startYear..(target.startYear + 9)
            }
            if (!ok) return false
        }
        if (filter.minRating != null) {
            val rating = item.numericRating() ?: return false
            if (rating < filter.minRating.toDouble()) return false
        }
        if (filter.selectedSourceKey != null && item.sourceKey != filter.selectedSourceKey) {
            return false
        }
        when (filter.matchFilter) {
            MatchFilter.ALL -> Unit
            MatchFilter.MATCHED -> if (!item.tmdbMatched) return false
            MatchFilter.UNMATCHED -> if (item.tmdbMatched) return false
        }
        return true
    }

    private fun sort(items: List<LibraryItemEntity>, sortBy: LibrarySort): List<LibraryItemEntity> {
        if (items.size <= 1) return items
        val comparator: Comparator<LibraryItemEntity> = when (sortBy) {
            LibrarySort.UPDATED -> compareByDescending<LibraryItemEntity> { it.updatedAt }
                .thenBy { it.workId }
            LibrarySort.RATING -> compareBy<LibraryItemEntity> { it.numericRating() == null }
                .thenByDescending { it.numericRating() ?: Double.NEGATIVE_INFINITY }
                .thenByDescending { it.updatedAt }
                .thenBy { it.workId }
            LibrarySort.YEAR -> compareBy<LibraryItemEntity> { it.numericYear() == null }
                .thenByDescending { it.numericYear() ?: Int.MIN_VALUE }
                .thenByDescending { it.updatedAt }
                .thenBy { it.workId }
            LibrarySort.TITLE -> {
                val collator = Collator.getInstance(Locale.CHINA)
                Comparator<LibraryItemEntity> { a, b ->
                    val nameA = a.title.ifBlank { a.rawName }
                    val nameB = b.title.ifBlank { b.rawName }
                    val cmp = collator.compare(nameA, nameB)
                    if (cmp != 0) cmp
                    else {
                        val timeCmp = b.updatedAt.compareTo(a.updatedAt)
                        if (timeCmp != 0) timeCmp else a.workId.compareTo(b.workId)
                    }
                }
            }
        }
        return items.sortedWith(comparator)
    }

    private fun LibraryItemEntity.numericRating(): Double? =
        rating?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

    private fun LibraryItemEntity.numericYear(): Int? =
        year?.trim()?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2099 }
}

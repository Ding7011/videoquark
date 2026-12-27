package com.quarkmedia.player.domain

import com.quarkmedia.player.data.local.*
import java.text.Collator
import java.util.Locale

object CollectionOverrideMode {
    const val INHERIT = "INHERIT"
    const val EXCLUDE = "EXCLUDE"
    const val ASSIGN = "ASSIGN"
}

object CollectionLookupStatus {
    const val PENDING = "PENDING"
    const val HAS_COLLECTION = "HAS_COLLECTION"
    const val NONE = "NONE"
    const val FAILED = "FAILED"
}

object CollectionSourceType {
    const val TMDB = "TMDB"
    const val MANUAL = "MANUAL"
}

data class CollectionRecord(
    val collectionId: String,
    val sourceType: String,
    val name: String,
    val displayNameOverride: String? = null,
    val overview: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val collapsed: Boolean = true,
    val updatedAt: Long = 0L,
    val metaStatus: String = MetaEnrichStatus.PENDING
) {
    val effectiveName: String
        get() = displayNameOverride?.trim()?.takeIf { it.isNotEmpty() } ?: name
}

data class WorkGroupingHints(
    val seriesTitle: String? = null,
    val seriesPosterUrl: String? = null,
    val explicitSeasonNumber: Int? = null,
    val tmdbCollectionId: String? = null,
    val collectionOverride: String = CollectionOverrideMode.INHERIT,
    val customCollectionId: String? = null,
    val groupHidden: Boolean = false
)

data class TvSeasonSlot(
    val work: LibraryItemEntity,
    val seasonNumber: Int,
    val duplicateIndex: Int? = null,
    val label: String,
    val subLabel: String? = null
)

sealed interface LibraryDisplayCard {
    val cardKey: String
    val memberWorkIds: List<String>
    val sortUpdatedAt: Long
    val sortRating: Double?
    val sortYear: Int?
    val sortTitle: String

    data class SingleWork(val work: LibraryItemEntity) : LibraryDisplayCard {
        override val cardKey: String get() = "work:${work.workId}"
        override val memberWorkIds: List<String> get() = listOf(work.workId)
        override val sortUpdatedAt: Long get() = work.updatedAt
        override val sortRating: Double? get() = parseRating(work.rating)
        override val sortYear: Int? get() = parseYear(work.year)
        override val sortTitle: String get() = work.title.ifBlank { work.rawName }
    }

    data class TvSeriesGroup(
        val tmdbId: String,
        val title: String,
        val posterUrl: String?,
        val allowRemotePoster: Boolean,
        val seasons: List<TvSeasonSlot>,
        val distinctSeasonCount: Int,
        val displayEpisodeCount: Int?,
        val year: String?,
        val rating: String?,
        val updatedAt: Long
    ) : LibraryDisplayCard {
        override val cardKey: String get() = "series:tv:tmdb:$tmdbId"
        override val memberWorkIds: List<String> get() = seasons.map { it.work.workId }
        override val sortUpdatedAt: Long get() = updatedAt
        override val sortRating: Double? get() = parseRating(rating)
        override val sortYear: Int? get() = parseYear(year)
        override val sortTitle: String get() = title
        val distinctWorkCount: Int get() = seasons.distinctBy { it.work.workId }.size
        val cardBadgeText: String
            get() = if (distinctSeasonCount > 1) "共 ${distinctSeasonCount} 季" else "${distinctWorkCount} 个片源"
    }

    data class MovieCollectionGroup(
        val collection: CollectionRecord,
        val movies: List<LibraryItemEntity>,
        val distinctMovieCount: Int,
        val posterUrl: String?,
        val collagePosterUrls: List<String?>,
        val allowRemoteCollectionPoster: Boolean,
        val year: String?,
        val rating: String?,
        val updatedAt: Long
    ) : LibraryDisplayCard {
        override val cardKey: String get() = "collection:${collection.collectionId}"
        override val memberWorkIds: List<String> get() = movies.map { it.workId }
        override val sortUpdatedAt: Long get() = updatedAt
        override val sortRating: Double? get() = parseRating(rating)
        override val sortYear: Int? get() = parseYear(year)
        override val sortTitle: String get() = collection.effectiveName
    }
}

data class LibraryDisplayResult(
    val cards: List<LibraryDisplayCard>,
    val matchedCollections: List<LibraryDisplayCard.MovieCollectionGroup> = emptyList()
)

enum class TvContinuationReason {
    EXPLICIT_RESUME,
    RESUME_CURRENT_EPISODE,
    NEXT_EPISODE,
    NEXT_AVAILABLE_WITH_GAP,
    NEXT_SEASON_RESUME,
    NEXT_SEASON_START,
    SEASON_UP_TO_DATE,
    START_DEFAULT
}

data class TvContinuationTarget(
    val seasonWorkId: String,
    val seasonNumber: Int,
    val fileFid: String?,
    val episodeIndex: Int,
    val reason: TvContinuationReason
)

object LibraryGroupingEngine {
    private val trailingSeasonSuffix = Regex("""\s*(?:第\s*[零一二三四五六七八九十两\d]+\s*[季期]|(?i)s(?:eason)?\s*\d{1,2})\s*$""")

    /** Sort order for TV seasons: positive seasons (1, 2, ...) ascending, then Season 0 (Specials) last. */
    val tvSeasonOrder: Comparator<LibraryItemEntity> =
        compareBy<LibraryItemEntity> { it.seasonNumber <= 0 }
            .thenBy { it.seasonNumber }
            .thenBy { it.workId }

    /** Sort order for movies inside a collection: release year ascending, unknowns last, then title/workId. */
    val collectionMovieOrder: Comparator<LibraryItemEntity> =
        compareBy<LibraryItemEntity> { parseYear(it.year) == null }
            .thenBy { parseYear(it.year) ?: Int.MAX_VALUE }
            .thenBy { it.title.ifBlank { it.rawName } }
            .thenBy { it.workId }

    fun effectiveCollectionId(
        work: LibraryItemEntity,
        hints: WorkGroupingHints,
        collectionsById: Map<String, CollectionRecord>
    ): String? {
        if (work.mediaType != MediaType.MOVIE) return null
        return when (hints.collectionOverride) {
            CollectionOverrideMode.EXCLUDE -> null
            CollectionOverrideMode.ASSIGN ->
                hints.customCollectionId?.takeIf { it.isNotBlank() && it in collectionsById }
            else -> hints.tmdbCollectionId?.takeIf { it.isNotBlank() }
        }
    }

    fun countDistinctMovies(movies: List<LibraryItemEntity>): Int {
        val keys = hashSetOf<String>()
        for (movie in movies) {
            val tmdb = movie.tmdbId?.trim()?.takeIf { it.isNotEmpty() && movie.tmdbMatched }
            keys.add(if (tmdb != null) "tmdb:$tmdb" else "work:${movie.workId}")
        }
        return keys.size
    }

    fun countWatchedMoviesInCollection(
        movies: List<LibraryItemEntity>,
        completedMainWorkIds: Set<String>
    ): Int {
        val watchedKeys = hashSetOf<String>()
        for (movie in movies) {
            if (movie.workId !in completedMainWorkIds) continue
            val tmdb = movie.tmdbId?.trim()?.takeIf { it.isNotEmpty() && movie.tmdbMatched }
            watchedKeys.add(if (tmdb != null) "tmdb:$tmdb" else "work:${movie.workId}")
        }
        return watchedKeys.size
    }

    fun buildTvSeasonSlots(members: List<LibraryItemEntity>): List<TvSeasonSlot> {
        val sorted = members.distinctBy { it.workId }.sortedWith(tvSeasonOrder)
        val countsBySeason = sorted.groupingBy { it.seasonNumber }.eachCount()
        val seenBySeason = mutableMapOf<Int, Int>()
        return sorted.map { work ->
            val num = work.seasonNumber
            val totalForSeason = countsBySeason[num] ?: 1
            val dupIdx = if (totalForSeason > 1) {
                val next = (seenBySeason[num] ?: 0) + 1
                seenBySeason[num] = next
                next
            } else null
            val baseLabel = if (num == 0) "特别篇" else "第 $num 季"
            val label = if (dupIdx != null) "$baseLabel ($dupIdx)" else baseLabel
            val subLabel = if (dupIdx != null) {
                work.parentPath.substringAfterLast('/').ifBlank { work.rawName.substringBeforeLast('.') }
            } else null
            TvSeasonSlot(work = work, seasonNumber = num, duplicateIndex = dupIdx, label = label, subLabel = subLabel)
        }
    }

    fun buildDisplayShelf(
        activeWorks: List<LibraryItemEntity>,
        mediaType: String,
        keyword: String,
        filter: LibraryFilterState,
        onlineAllowedSourceKeys: Set<String>,
        groupMultiSeasonTv: Boolean = true,
        groupMovieCollections: Boolean = true,
        hintsByWorkId: Map<String, WorkGroupingHints> = emptyMap(),
        collectionsById: Map<String, CollectionRecord> = emptyMap()
    ): LibraryDisplayResult {
        val unique = activeWorks.distinctBy { it.workId }.filter { it.mediaType == mediaType }
        val trimmedKeyword = keyword.trim()

        // Rule: any active filter or search keyword must be satisfied by the SAME single member;
        // render individual member cards directly so results are never hidden inside folded shells.
        if (trimmedKeyword.isNotEmpty() || filter.hasFilters) {
            val matchedWorks = LibraryFilterEngine.apply(unique, trimmedKeyword, filter)
            val cards = matchedWorks.map { LibraryDisplayCard.SingleWork(it) }
            val matchedCollections = if (
                mediaType == MediaType.MOVIE &&
                trimmedKeyword.isNotEmpty() &&
                !filter.hasFilters &&
                groupMovieCollections
            ) {
                buildMovieCollections(
                    movies = unique,
                    onlineAllowedSourceKeys = onlineAllowedSourceKeys,
                    hintsByWorkId = hintsByWorkId,
                    collectionsById = collectionsById,
                    ignoreCollapsedFlag = true
                ).filter { it.collection.effectiveName.contains(trimmedKeyword, ignoreCase = true) }
            } else {
                emptyList()
            }
            return LibraryDisplayResult(cards = cards, matchedCollections = matchedCollections)
        }

        val cards = when {
            mediaType == MediaType.TV && groupMultiSeasonTv ->
                buildTvCards(unique, onlineAllowedSourceKeys, hintsByWorkId)
            mediaType == MediaType.MOVIE && groupMovieCollections ->
                buildMovieCards(unique, onlineAllowedSourceKeys, hintsByWorkId, collectionsById)
            else -> unique.map { LibraryDisplayCard.SingleWork(it) }
        }
        return LibraryDisplayResult(cards = sortCards(cards, filter.sortBy))
    }

    private fun buildTvCards(
        works: List<LibraryItemEntity>,
        onlineAllowedSourceKeys: Set<String>,
        hintsByWorkId: Map<String, WorkGroupingHints>
    ): List<LibraryDisplayCard> {
        val cards = mutableListOf<LibraryDisplayCard>()
        val buckets = linkedMapOf<String, MutableList<LibraryItemEntity>>()

        for (work in works) {
            val hints = hintsByWorkId[work.workId] ?: WorkGroupingHints()
            val tmdbId = work.tmdbId?.trim()?.takeIf { it.isNotEmpty() && work.tmdbMatched }
            if (tmdbId == null || hints.groupHidden) {
                cards.add(LibraryDisplayCard.SingleWork(work))
            } else {
                buckets.getOrPut(tmdbId) { mutableListOf() }.add(work)
            }
        }

        for ((tmdbId, members) in buckets) {
            if (members.size < 2) {
                cards.add(LibraryDisplayCard.SingleWork(members.single()))
                continue
            }
            val slots = buildTvSeasonSlots(members)
            val distinctSeasons = slots.map { it.seasonNumber }.distinct().size
            val hasDuplicateSeason = slots.any { it.duplicateIndex != null }
            val totalEpisodes = if (!hasDuplicateSeason && slots.all { it.work.actualEpisodeCount != null }) {
                slots.sumOf { it.work.actualEpisodeCount ?: 0 }.takeIf { it > 0 }
            } else null

            val title = slots.firstNotNullOfOrNull { slot ->
                hintsByWorkId[slot.work.workId]?.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
            } ?: stripSeasonSuffix(slots.first().work.title.ifBlank { slots.first().work.rawName })

            // Per-member privacy isolation: only use a remote poster from a member in onlineAllowedSourceKeys.
            val seriesPosterCandidate = slots.firstNotNullOfOrNull { slot ->
                val poster = hintsByWorkId[slot.work.workId]?.seriesPosterUrl?.takeIf { it.isNotBlank() }
                if (poster != null && slot.work.sourceKey in onlineAllowedSourceKeys) poster else null
            }
            val fallbackMemberPoster = slots.firstNotNullOfOrNull { slot ->
                if (slot.work.sourceKey in onlineAllowedSourceKeys) slot.work.posterUrl?.takeIf { it.isNotBlank() }
                else null
            }
            val posterUrl = seriesPosterCandidate ?: fallbackMemberPoster
            val allowRemotePoster = posterUrl != null

            val years = slots.mapNotNull { parseYear(it.work.year) }
            val firstAirYear = years.minOrNull()?.toString()
            val bestRating = slots.mapNotNull { slot ->
                parseRating(slot.work.rating)?.let { it to slot.work.rating }
            }.maxByOrNull { it.first }?.second

            cards.add(
                LibraryDisplayCard.TvSeriesGroup(
                    tmdbId = tmdbId,
                    title = title,
                    posterUrl = posterUrl,
                    allowRemotePoster = allowRemotePoster,
                    seasons = slots,
                    distinctSeasonCount = distinctSeasons,
                    displayEpisodeCount = totalEpisodes,
                    year = firstAirYear,
                    rating = bestRating,
                    updatedAt = slots.maxOf { it.work.updatedAt }
                )
            )
        }
        return cards
    }

    private fun buildMovieCards(
        works: List<LibraryItemEntity>,
        onlineAllowedSourceKeys: Set<String>,
        hintsByWorkId: Map<String, WorkGroupingHints>,
        collectionsById: Map<String, CollectionRecord>
    ): List<LibraryDisplayCard> {
        val foldedCollections = buildMovieCollections(
            movies = works,
            onlineAllowedSourceKeys = onlineAllowedSourceKeys,
            hintsByWorkId = hintsByWorkId,
            collectionsById = collectionsById,
            ignoreCollapsedFlag = false
        )
        val foldedMemberIds = foldedCollections.flatMapTo(hashSetOf()) { it.memberWorkIds }
        val singles = works.filter { it.workId !in foldedMemberIds }.map { LibraryDisplayCard.SingleWork(it) }
        return singles + foldedCollections
    }

    private fun buildMovieCollections(
        movies: List<LibraryItemEntity>,
        onlineAllowedSourceKeys: Set<String>,
        hintsByWorkId: Map<String, WorkGroupingHints>,
        collectionsById: Map<String, CollectionRecord>,
        ignoreCollapsedFlag: Boolean
    ): List<LibraryDisplayCard.MovieCollectionGroup> {
        val grouped = linkedMapOf<String, MutableList<LibraryItemEntity>>()
        for (movie in movies) {
            val hints = hintsByWorkId[movie.workId] ?: WorkGroupingHints()
            val cid = effectiveCollectionId(movie, hints, collectionsById) ?: continue
            grouped.getOrPut(cid) { mutableListOf() }.add(movie)
        }

        val result = mutableListOf<LibraryDisplayCard.MovieCollectionGroup>()
        for ((cid, members) in grouped) {
            val record = collectionsById[cid] ?: continue
            if (!ignoreCollapsedFlag && !record.collapsed) continue
            val distinctCount = countDistinctMovies(members)
            // Rule: strictly require >= 2 distinct movies (2 folders of same tmdbId count as 1).
            if (distinctCount < 2) continue

            val ordered = members.sortedWith(collectionMovieOrder)
            val hasOnlineOfficialMember = record.sourceType == CollectionSourceType.TMDB &&
                ordered.any { movie ->
                    val hints = hintsByWorkId[movie.workId] ?: WorkGroupingHints()
                    hints.collectionOverride == CollectionOverrideMode.INHERIT &&
                        movie.sourceKey in onlineAllowedSourceKeys
                }
            val officialPoster = if (hasOnlineOfficialMember) record.posterUrl?.takeIf { it.isNotBlank() } else null

            // Collage strictly respects per-member online allowlist: offline member yields null placeholder.
            val distinctForCollage = ordered.distinctBy { movie ->
                val tmdb = movie.tmdbId?.trim()?.takeIf { it.isNotEmpty() && movie.tmdbMatched }
                if (tmdb != null) "tmdb:$tmdb" else "work:${movie.workId}"
            }.take(4)
            val collagePosters = distinctForCollage.map { movie ->
                if (movie.sourceKey in onlineAllowedSourceKeys) movie.posterUrl?.takeIf { it.isNotBlank() } else null
            }

            val latestYear = ordered.mapNotNull { parseYear(it.year) }.maxOrNull()?.toString()
            val bestRating = ordered.mapNotNull { m -> parseRating(m.rating)?.let { it to m.rating } }
                .maxByOrNull { it.first }?.second

            result.add(
                LibraryDisplayCard.MovieCollectionGroup(
                    collection = record,
                    movies = ordered,
                    distinctMovieCount = distinctCount,
                    posterUrl = officialPoster,
                    collagePosterUrls = collagePosters,
                    allowRemoteCollectionPoster = officialPoster != null,
                    year = latestYear,
                    rating = bestRating,
                    updatedAt = ordered.maxOf { it.updatedAt }
                )
            )
        }
        return result
    }

    fun recommendTvContinuation(
        seasons: List<TvSeasonSlot>,
        explicitResumeFid: String?,
        latestProgressByWorkId: Map<String, WatchProgressEntity>,
        episodesByWorkId: Map<String, List<EpisodeItem>>
    ): TvContinuationTarget? {
        if (seasons.isEmpty()) return null

        // 1. Explicit valid resumeFid from Home Continue Watching always takes top priority.
        if (!explicitResumeFid.isNullOrBlank()) {
            for (slot in seasons) {
                val episodes = episodesByWorkId[slot.work.workId].orEmpty()
                val idx = episodes.indexOfFirst { ep ->
                    ep.entry.fid == explicitResumeFid || ep.versions.any { it.fid == explicitResumeFid }
                }
                if (idx >= 0) {
                    return TvContinuationTarget(
                        seasonWorkId = slot.work.workId,
                        seasonNumber = slot.seasonNumber,
                        fileFid = explicitResumeFid,
                        episodeIndex = idx,
                        reason = TvContinuationReason.EXPLICIT_RESUME
                    )
                }
            }
        }

        // 2. Find the season with the newest watch progress across main episodes (extras ignored).
        val recentSeason = seasons.mapNotNull { slot ->
            val record = latestProgressByWorkId[slot.work.workId] ?: return@mapNotNull null
            val episodes = episodesByWorkId[slot.work.workId].orEmpty()
            val epIdx = episodes.indexOfFirst { ep ->
                ep.entry.fid == record.fileFid || ep.versions.any { it.fid == record.fileFid }
            }
            if (epIdx < 0) null else Triple(slot, record, epIdx)
        }.maxByOrNull { it.second.lastWatchedAt }

        if (recentSeason != null) {
            val (slot, record, epIdx) = recentSeason
            val episodes = episodesByWorkId[slot.work.workId].orEmpty()
            if (!record.completed) {
                return TvContinuationTarget(
                    seasonWorkId = slot.work.workId,
                    seasonNumber = slot.seasonNumber,
                    fileFid = record.fileFid,
                    episodeIndex = epIdx,
                    reason = TvContinuationReason.RESUME_CURRENT_EPISODE
                )
            }
            if (epIdx < episodes.lastIndex) {
                val currentEpNum = episodes[epIdx].episode
                val nextEp = episodes[epIdx + 1]
                val hasGap = currentEpNum != null && nextEp.episode != null && nextEp.episode > currentEpNum + 1
                return TvContinuationTarget(
                    seasonWorkId = slot.work.workId,
                    seasonNumber = slot.seasonNumber,
                    fileFid = nextEp.entry.fid,
                    episodeIndex = epIdx + 1,
                    reason = if (hasGap) TvContinuationReason.NEXT_AVAILABLE_WITH_GAP
                    else TvContinuationReason.NEXT_EPISODE
                )
            }
            // Last collected episode of this season is completed: check ONLY immediate next season (S + 1).
            if (slot.seasonNumber >= 1) {
                val nextSeasonNum = slot.seasonNumber + 1
                val nextSeasonCandidates = seasons.filter { it.seasonNumber == nextSeasonNum }
                if (nextSeasonCandidates.isNotEmpty()) {
                    val nextWithProgress = nextSeasonCandidates.mapNotNull { candidate ->
                        val prog = latestProgressByWorkId[candidate.work.workId] ?: return@mapNotNull null
                        val nextEps = episodesByWorkId[candidate.work.workId].orEmpty()
                        val idx = nextEps.indexOfFirst { ep ->
                            ep.entry.fid == prog.fileFid || ep.versions.any { it.fid == prog.fileFid }
                        }
                        if (idx >= 0) Triple(candidate, prog, idx) else null
                    }.maxByOrNull { it.second.lastWatchedAt }

                    if (nextWithProgress != null) {
                        val (nextSlot, nextProg, nextIdx) = nextWithProgress
                        return TvContinuationTarget(
                            seasonWorkId = nextSlot.work.workId,
                            seasonNumber = nextSlot.seasonNumber,
                            fileFid = nextProg.fileFid,
                            episodeIndex = nextIdx,
                            reason = TvContinuationReason.NEXT_SEASON_RESUME
                        )
                    }
                    val firstNext = nextSeasonCandidates.first()
                    val firstEp = episodesByWorkId[firstNext.work.workId].orEmpty().firstOrNull()
                    return TvContinuationTarget(
                        seasonWorkId = firstNext.work.workId,
                        seasonNumber = firstNext.seasonNumber,
                        fileFid = firstEp?.entry?.fid,
                        episodeIndex = 0,
                        reason = TvContinuationReason.NEXT_SEASON_START
                    )
                }
            }
            return TvContinuationTarget(
                seasonWorkId = slot.work.workId,
                seasonNumber = slot.seasonNumber,
                fileFid = record.fileFid,
                episodeIndex = epIdx,
                reason = TvContinuationReason.SEASON_UP_TO_DATE
            )
        }

        // 3. No progress yet: pick first season in canonical order (smallest positive season >= 1 before Season 0).
        val defaultSlot = seasons.first()
        val firstEp = episodesByWorkId[defaultSlot.work.workId].orEmpty().firstOrNull()
        return TvContinuationTarget(
            seasonWorkId = defaultSlot.work.workId,
            seasonNumber = defaultSlot.seasonNumber,
            fileFid = firstEp?.entry?.fid,
            episodeIndex = 0,
            reason = TvContinuationReason.START_DEFAULT
        )
    }

    private fun sortCards(cards: List<LibraryDisplayCard>, sortBy: LibrarySort): List<LibraryDisplayCard> {
        if (cards.size <= 1) return cards
        val comparator: Comparator<LibraryDisplayCard> = when (sortBy) {
            LibrarySort.UPDATED -> compareByDescending<LibraryDisplayCard> { it.sortUpdatedAt }
                .thenBy { it.cardKey }
            LibrarySort.RATING -> compareBy<LibraryDisplayCard> { it.sortRating == null }
                .thenByDescending { it.sortRating ?: Double.NEGATIVE_INFINITY }
                .thenByDescending { it.sortUpdatedAt }
                .thenBy { it.cardKey }
            LibrarySort.YEAR -> compareBy<LibraryDisplayCard> { it.sortYear == null }
                .thenByDescending { it.sortYear ?: Int.MIN_VALUE }
                .thenByDescending { it.sortUpdatedAt }
                .thenBy { it.cardKey }
            LibrarySort.TITLE -> {
                val collator = Collator.getInstance(Locale.CHINA)
                Comparator<LibraryDisplayCard> { a, b ->
                    val cmp = collator.compare(a.sortTitle, b.sortTitle)
                    if (cmp != 0) cmp
                    else {
                        val timeCmp = b.sortUpdatedAt.compareTo(a.sortUpdatedAt)
                        if (timeCmp != 0) timeCmp else a.cardKey.compareTo(b.cardKey)
                    }
                }
            }
        }
        return cards.sortedWith(comparator)
    }

    private fun stripSeasonSuffix(title: String): String =
        title.replace(trailingSeasonSuffix, "").trim().ifEmpty { title }
}

private fun parseRating(raw: String?): Double? =
    raw?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

private fun parseYear(raw: String?): Int? =
    raw?.trim()?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2099 }

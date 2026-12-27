package com.stash.core.media.recommendation

import com.stash.core.data.genre.ArtistGenreKey
import com.stash.core.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Optional pre-fetched local library signals used by [LocalRecommendationEngine.findSimilarTracksWithContext]
 * to rank autoplay candidates with playlist co-membership, listening-session co-plays,
 * Last.fm track tags, artist genres, and skip/completion feedback.
 */
data class LocalRecommendationContext(
    val coPlaylistTrackIds: Map<Long, Int> = emptyMap(),
    val adjacentPlaylistTrackIds: Set<Long> = emptySet(),
    val sessionCoPlayCounts: Map<Long, Int> = emptyMap(),
    val seedTags: Map<String, Float> = emptyMap(),
    val candidateTags: Map<Long, Map<String, Float>> = emptyMap(),
    val seedGenres: Map<String, Float> = emptyMap(),
    val candidateGenres: Map<String, Map<String, Float>> = emptyMap(),
    val skipRates: Map<Long, Float> = emptyMap(),
    val completionRates: Map<Long, Float> = emptyMap(),
    val recentlyPlayedIds: Set<Long> = emptySet(),
    val artistSkipRates: Map<String, Float> = emptyMap(),
    val trackLastPlayedMs: Map<Long, Long> = emptyMap(),
    val nowMs: Long = 0L,
)

/**
 * Stylistic genre and mood families for audio continuity.
 * Ensures recommendations and AI shuffles maintain a cohesive musical vibe
 * without jarring shifts (e.g., preventing rock/metal or upbeat dance from playing
 * immediately after a romantic/acoustic ballad).
 */
enum class StyleCluster {
    ROMANTIC_BALLAD_ACOUSTIC,
    ROCK_METAL_HARDCORE,
    FOLK_COUNTRY_ROOTS,
    HIPHOP_RAP_R_AND_B,
    ELECTRONIC_DANCE_CLUB,
    CLASSICAL_AMBIENT_LOFI,
    POP_UPBEAT_GENERAL,
    GENERAL,
}

private enum class ScriptFamily {
    LATIN_OR_UNKNOWN,
    TAMIL,
    DEVANAGARI,
    TELUGU,
    KANNADA,
    MALAYALAM,
    ARABIC,
    CYRILLIC,
    CJK,
    HANGUL,
}

/**
 * Precomputed metadata profile for O(N) feature extraction and fast similarity scoring.
 */
private class TrackProfile(
    val track: Track,
    val cluster: StyleCluster,
    val script: ScriptFamily,
    val artistLower: String,
    val artistGenreKey: String,
    val artistTokens: Set<String>,
    val albumLower: String,
    val titleKeywords: Set<String>,
    val normalizedTitle: String,
    val isVariant: Boolean,
)

/**
 * Enhanced, high-performance local music recommendation and vibe-continuity engine.
 *
 * Emulates Spotify-style intelligent next-song relevance on 100% on-device
 * music libraries without external network dependencies, heavy neural networks,
 * or slow web scrapers.
 *
 * Scoring signals:
 * 1. Stylistic / Genre Vibe affinity (+40) & strict incompatibility barrier (-120 penalty)
 * 2. Primary Artist match (+50) & Collaboration/Featuring artist match (+35)
 * 3. Album continuity (+25)
 * 4. Title / vibe lexical keyword similarity (+16)
 * 5. Duration & tempo proximity within ±15% (+15)
 * 6. High-resolution / audiophile bit-depth & sample-rate synergy (+10)
 * 7. User affinity boost (Liked / Saved / Highly played) (+18)
 */
@Singleton
class LocalRecommendationEngine @Inject constructor() {

    fun findSimilarTracks(
        seed: Track,
        pool: List<Track>,
        excludeIds: Set<Long> = emptySet(),
        limit: Int = 5,
        strict: Boolean = false,
    ): List<Track> = findSimilarTracksWithContext(
        seed = seed,
        pool = pool,
        context = LocalRecommendationContext(),
        excludeIds = excludeIds,
        limit = limit,
        strict = strict,
    )

    fun findSimilarTracksWithContext(
        seed: Track,
        pool: List<Track>,
        context: LocalRecommendationContext,
        excludeIds: Set<Long> = emptySet(),
        limit: Int = 5,
        strict: Boolean = true,
    ): List<Track> {
        if (pool.isEmpty() || limit <= 0) return emptyList()

        val seedProfile = profileOf(seed)
        val combinedExclude = if (context.recentlyPlayedIds.isEmpty()) excludeIds
            else excludeIds + context.recentlyPlayedIds

        val scored = pool.asSequence()
            .filter { candidate ->
                candidate.id != seed.id &&
                    candidate.id !in combinedExclude &&
                    !candidate.title.equals(seed.title, ignoreCase = true)
            }
            .map { candidate ->
                val candProfile = profileOf(candidate)
                candProfile to scorePair(
                    seed = seedProfile,
                    candidate = candProfile,
                    context = context,
                    requireCoreAffinity = strict,
                )
            }
            .filter { (candProfile, score) ->
                candProfile.normalizedTitle != seedProfile.normalizedTitle && score > 0.0
            }
            .sortedByDescending { it.second }
            .toList()

        val selected = selectDiverseTop(
            scored = scored,
            seedNormalizedTitle = seedProfile.normalizedTitle,
            limit = limit,
        )

        // Never fall back to random unrelated tracks in strict mode (autoplay fallback)
        if (selected.isEmpty() && !strict) {
            return pool
                .filter { it.id != seed.id && it.id !in combinedExclude }
                .shuffled()
                .take(limit)
        }

        return selected
    }

    /**
     * Multi-seed session-aware ranking using exponential recency decay (0.65^i).
     * [recentSeeds] should be ordered most-recent first (index 0 = current track).
     */
    fun findSimilarTracksForSession(
        recentSeeds: List<Track>,
        pool: List<Track>,
        context: LocalRecommendationContext,
        excludeIds: Set<Long> = emptySet(),
        limit: Int = 5,
        strict: Boolean = true,
    ): List<Track> {
        if (recentSeeds.isEmpty() || pool.isEmpty() || limit <= 0) return emptyList()
        if (recentSeeds.size == 1) {
            return findSimilarTracksWithContext(recentSeeds.first(), pool, context, excludeIds, limit, strict)
        }
        val activeSeeds = recentSeeds.take(MAX_SESSION_SEEDS).map { profileOf(it) }
        val primarySeed = activeSeeds.first()
        val combinedExclude = excludeIds + context.recentlyPlayedIds + activeSeeds.map { it.track.id }
        val seedTitles = activeSeeds.map { it.normalizedTitle }.toSet()

        val scored = pool.asSequence()
            .filter { it.id !in combinedExclude }
            .mapNotNull { candidate ->
                val candProfile = profileOf(candidate)
                if (candProfile.normalizedTitle in seedTitles) return@mapNotNull null
                var totalWeight = 0.0
                var weightedScore = 0.0
                var decay = 1.0
                for (seedProfile in activeSeeds) {
                    val s = scorePair(seedProfile, candProfile, context, requireCoreAffinity = strict)
                    if (s > 0.0) {
                        weightedScore += s * decay
                    } else if (strict && seedProfile === primarySeed) {
                        return@mapNotNull null
                    }
                    totalWeight += decay
                    decay *= SESSION_DECAY
                }
                val finalScore = if (totalWeight > 0.0) weightedScore / totalWeight else 0.0
                if (finalScore <= 0.0) null else candProfile to finalScore
            }
            .sortedByDescending { it.second }
            .toList()

        return selectDiverseTop(
            scored = scored,
            seedNormalizedTitle = primarySeed.normalizedTitle,
            limit = limit,
        )
    }

    /**
     * Sequences an entire pool of tracks into a smooth, vibe-coherent listening chain in O(N).
     * Precomputes track profiles once, partitions by stylistic cluster ordered by compatibility
     * from [seedTrack], and chains tracks within each cluster using a bounded lookahead window
     * so even 10,000+ track libraries complete in a few milliseconds without blocking the UI.
     */
    fun sequenceVibeChain(pool: List<Track>, seedTrack: Track? = null): List<Track> {
        if (pool.size <= 2) return pool

        // Deduplicate by id while preserving pool tracks safely
        val distinctPool = pool.distinctBy { it.id }
        if (distinctPool.size <= 2) return distinctPool

        val profiles = distinctPool.map { profileOf(it) }
        val firstProfile = (seedTrack?.let { s -> profiles.firstOrNull { it.track.id == s.id } }
            ?: profiles.firstOrNull { it.track.stashLikedAt != null }
            ?: profiles.first())

        val seedCluster = firstProfile.cluster
        val byCluster = profiles
            .filter { it.track.id != firstProfile.track.id }
            .groupBy { it.cluster }

        // Order clusters from most compatible with seedCluster to least compatible
        val orderedClusters = byCluster.keys.sortedByDescending { cluster ->
            if (cluster == seedCluster) 1000.0 else computeStyleAffinity(seedCluster, cluster)
        }

        val result = ArrayList<Track>(distinctPool.size)
        result.add(firstProfile.track)

        var current = firstProfile
        for (cluster in orderedClusters) {
            val bucket = byCluster[cluster]?.toMutableList() ?: continue
            // Shuffle bucket slightly before local chaining so repeat AI shuffles feel fresh
            bucket.shuffle()
            while (bucket.isNotEmpty()) {
                val windowSize = minOf(bucket.size, CHAIN_LOOKAHEAD_WINDOW)
                var bestIdx = 0
                var bestScore = Double.NEGATIVE_INFINITY
                for (i in 0 until windowSize) {
                    val s = scorePair(current, bucket[i])
                    if (s > bestScore) {
                        bestScore = s
                        bestIdx = i
                    }
                }
                val chosen = bucket.removeAt(bestIdx)
                result.add(chosen.track)
                current = chosen
            }
        }

        return result
    }

    private fun scorePair(
        seed: TrackProfile,
        candidate: TrackProfile,
        context: LocalRecommendationContext = LocalRecommendationContext(),
        requireCoreAffinity: Boolean = false,
    ): Double {
        var coreScore = 0.0

        // 0. Script / language family barrier (prevents e.g. Tamil <-> Hindi cross-pollination)
        if (seed.script != ScriptFamily.LATIN_OR_UNKNOWN && candidate.script != ScriptFamily.LATIN_OR_UNKNOWN) {
            if (seed.script != candidate.script) return -200.0
        }

        // 1. Stylistic Family Continuity & Compatibility Barrier
        coreScore += computeStyleAffinity(seed.cluster, candidate.cluster)

        // 2. Primary Artist affinity & Collaboration matching
        var artistMatched = false
        if (seed.artistLower.isNotEmpty() && candidate.artistLower.isNotEmpty()) {
            if (seed.artistLower == candidate.artistLower) {
                coreScore += 50.0
                artistMatched = true
            } else if (
                seed.artistLower.contains(candidate.artistLower) ||
                candidate.artistLower.contains(seed.artistLower)
            ) {
                coreScore += 35.0
                artistMatched = true
            } else if (seed.artistTokens.isNotEmpty() && candidate.artistTokens.isNotEmpty()) {
                var sharedCount = 0
                for (t in seed.artistTokens) {
                    if (t in candidate.artistTokens) sharedCount++
                }
                if (sharedCount > 0) {
                    coreScore += sharedCount * 35.0
                    artistMatched = true
                }
            }
        }

        if (!artistMatched && seed.script != candidate.script &&
            (seed.script != ScriptFamily.LATIN_OR_UNKNOWN || candidate.script != ScriptFamily.LATIN_OR_UNKNOWN)
        ) {
            return -150.0
        }

        // 3. Album context
        if (seed.albumLower.isNotEmpty() && candidate.albumLower.isNotEmpty() && seed.albumLower == candidate.albumLower) {
            coreScore += 25.0
        }

        // 4. Keyword / title overlap
        if (seed.titleKeywords.isNotEmpty() && candidate.titleKeywords.isNotEmpty()) {
            var sharedKeywords = 0
            for (k in seed.titleKeywords) {
                if (k in candidate.titleKeywords) sharedKeywords++
            }
            if (sharedKeywords > 0) {
                coreScore += sharedKeywords * 16.0
            }
        }

        // 4b. Co-playlist membership (+45 per shared user playlist, +20 if adjacent)
        val sharedPlaylists = context.coPlaylistTrackIds[candidate.track.id] ?: 0
        if (sharedPlaylists > 0) {
            coreScore += sharedPlaylists * 45.0
        }
        if (candidate.track.id in context.adjacentPlaylistTrackIds) {
            coreScore += 20.0
        }

        // 4c. Session co-play (+15..+35 for tracks played in the same 30-min listening session)
        val sessionCoPlays = context.sessionCoPlayCounts[candidate.track.id] ?: 0
        if (sessionCoPlays > 0) {
            coreScore += (10.0 + sessionCoPlays * 5.0).coerceIn(15.0, 35.0)
        }

        // 4d. L2 tag cosine similarity (+50 * cosine)
        if (context.seedTags.isNotEmpty()) {
            val candTags = context.candidateTags[candidate.track.id]
            if (!candTags.isNullOrEmpty()) {
                val cosine = cosineSimilarity(context.seedTags, candTags)
                if (cosine > 0.0) {
                    coreScore += 50.0 * cosine
                }
            }
        }

        // 4e. Artist genre overlap (+35 * overlap)
        if (context.seedGenres.isNotEmpty()) {
            val candGenres = context.candidateGenres[candidate.artistGenreKey]
                ?: context.candidateGenres[candidate.artistLower]
            if (!candGenres.isNullOrEmpty()) {
                val overlap = cosineSimilarity(context.seedGenres, candGenres)
                if (overlap > 0.0) {
                    coreScore += 35.0 * overlap
                }
            }
        }

        if (requireCoreAffinity && coreScore <= 0.0) {
            return coreScore
        }

        var score = coreScore

        // 5. Duration & tempo proximity
        val seedDuration = seed.track.durationMs
        val candDuration = candidate.track.durationMs
        if (seedDuration > 0 && candDuration > 0) {
            val ratio = abs(seedDuration - candDuration).toDouble() / seedDuration.toDouble()
            if (ratio <= 0.15) {
                score += 15.0
            } else if (ratio <= 0.30) {
                score += 8.0
            } else if (ratio > 1.2) {
                score -= 10.0
            }
        }

        // 6. Audiophile synergy (matching 24-bit / 96kHz or high quality FLAC)
        if (seed.track.bitsPerSample != null && seed.track.bitsPerSample == candidate.track.bitsPerSample) {
            score += 5.0
        }
        if (seed.track.sampleRateHz != null && seed.track.sampleRateHz == candidate.track.sampleRateHz) {
            score += 5.0
        }

        // 7. User affinity (prefer songs user likes or frequently plays)
        if (
            candidate.track.stashLikedAt != null ||
            candidate.track.spotifySavedAt != null ||
            candidate.track.ytMusicSavedAt != null
        ) {
            score += 18.0
        }
        score += (candidate.track.playCount * 0.5).coerceAtMost(8.0)

        // 7b. Completion-rate boost (+12 max), smoothed track skip penalty, & artist skip penalty
        val completionRate = context.completionRates[candidate.track.id]
        if (completionRate != null && completionRate > 0f) {
            score += completionRate.coerceIn(0f, 1f) * 12.0
        }
        val skipRate = context.skipRates[candidate.track.id]
        if (skipRate != null && skipRate > 0.15f) {
            score -= 55.0 * skipRate.coerceIn(0f, 1f)
        }
        val artistSkip = context.artistSkipRates[candidate.artistGenreKey]
            ?: context.artistSkipRates[candidate.artistLower]
        if (artistSkip != null && artistSkip > 0.2f) {
            score -= 25.0 * artistSkip.coerceIn(0f, 1f)
        }

        // 7c. Play-fatigue / recency penalty (avoid repeating tracks just heard)
        if (context.nowMs > 0L) {
            val lastPlayed = context.trackLastPlayedMs[candidate.track.id] ?: candidate.track.lastPlayed ?: 0L
            if (lastPlayed > 0L && context.nowMs > lastPlayed) {
                val ageMs = context.nowMs - lastPlayed
                when {
                    ageMs < TWO_HOURS_MS -> score -= 45.0
                    ageMs < ONE_DAY_MS -> score -= 20.0
                    ageMs < SEVEN_DAYS_MS -> score -= 6.0
                }
            }
        }

        // Prefer canonical/original tracks over live/slowed/reverb/remix variants when seed is original
        if (candidate.isVariant && !seed.isVariant) {
            score -= 5.0
        }

        // 8. Controlled pseudo-random jitter
        val jitter = ((candidate.track.id.hashCode() and 0x7FFFFFFF) % 7) * 0.5
        score += jitter

        return score
    }

    private fun profileOf(track: Track): TrackProfile {
        val artistLower = track.artist.trim().lowercase()
        val artistGenreKey = ArtistGenreKey.of(track.artist).lowercase().ifEmpty { artistLower }
        val normalizedTitle = normalizeTitleForDedup(track.title)
        val collapsedTitle = track.title.lowercase().replace(WHITESPACE_REGEX, " ").trim()
        return TrackProfile(
            track = track,
            cluster = detectStyleCluster(track),
            script = detectScriptFamily("${track.title} ${track.artist} ${track.album}"),
            artistLower = artistLower,
            artistGenreKey = artistGenreKey,
            artistTokens = extractArtistTokens(track.artist),
            albumLower = track.album.trim().lowercase(),
            titleKeywords = extractKeywords(track.title),
            normalizedTitle = normalizedTitle,
            isVariant = normalizedTitle.isNotEmpty() && normalizedTitle != collapsedTitle,
        )
    }

    private fun selectDiverseTop(
        scored: List<Pair<TrackProfile, Double>>,
        seedNormalizedTitle: String,
        limit: Int,
    ): List<Track> {
        if (scored.isEmpty() || limit <= 0) return emptyList()

        val picked = ArrayList<Track>(limit)
        val pickedTitles = HashSet<String>().apply { add(seedNormalizedTitle) }
        val artistCounts = HashMap<String, Int>()
        val deferred = ArrayList<TrackProfile>()
        var lastArtist: String? = null

        // Pass 1: respect per-artist cap and avoid consecutive same-artist tracks
        for ((profile, _) in scored) {
            if (picked.size >= limit) break
            val normTitle = profile.normalizedTitle
            if (normTitle in pickedTitles) continue

            val artistKey = profile.artistGenreKey.ifEmpty { profile.artistLower }
            val count = artistCounts[artistKey] ?: 0
            val isSameAsLast = lastArtist != null && artistKey.isNotEmpty() && artistKey == lastArtist
            if (artistKey.isNotEmpty() && (count >= MAX_TRACKS_PER_ARTIST || isSameAsLast)) {
                deferred.add(profile)
                continue
            }

            pickedTitles.add(normTitle)
            picked.add(profile.track)
            if (artistKey.isNotEmpty()) {
                artistCounts[artistKey] = count + 1
                lastArtist = artistKey
            }
        }

        // Pass 2: fill remaining slots from deferred candidates while still respecting per-artist cap if possible
        if (picked.size < limit && deferred.isNotEmpty()) {
            val overflow = ArrayList<TrackProfile>()
            for (profile in deferred) {
                if (picked.size >= limit) break
                val normTitle = profile.normalizedTitle
                if (normTitle in pickedTitles) continue
                val artistKey = profile.artistGenreKey.ifEmpty { profile.artistLower }
                val count = artistCounts[artistKey] ?: 0
                if (artistKey.isNotEmpty() && count >= MAX_TRACKS_PER_ARTIST) {
                    overflow.add(profile)
                    continue
                }
                pickedTitles.add(normTitle)
                picked.add(profile.track)
                if (artistKey.isNotEmpty()) {
                    artistCounts[artistKey] = count + 1
                }
            }
            // Pass 3: if library only has tracks from one artist, fill remaining up to limit
            for (profile in overflow) {
                if (picked.size >= limit) break
                val normTitle = profile.normalizedTitle
                if (pickedTitles.add(normTitle)) {
                    picked.add(profile.track)
                }
            }
        }

        return picked
    }

    private fun cosineSimilarity(a: Map<String, Float>, b: Map<String, Float>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for ((k, va) in a) {
            val fa = va.toDouble()
            normA += fa * fa
            val vb = b[k]
            if (vb != null) {
                dot += fa * vb.toDouble()
            }
        }
        if (dot <= 0.0 || normA <= 0.0) return 0.0
        for (vb in b.values) {
            val fb = vb.toDouble()
            normB += fb * fb
        }
        if (normB <= 0.0) return 0.0
        return (dot / (sqrt(normA) * sqrt(normB))).coerceIn(0.0, 1.0)
    }

    private fun normalizeTitleForDedup(title: String): String {
        if (title.isBlank()) return ""
        return title.lowercase()
            .replace(VARIANT_PAREN_REGEX, " ")
            .replace(VARIANT_DASH_SUFFIX_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun detectScriptFamily(text: String): ScriptFamily {
        for (ch in text) {
            val code = ch.code
            when {
                code in 0x0B80..0x0BFF -> return ScriptFamily.TAMIL
                code in 0x0900..0x097F -> return ScriptFamily.DEVANAGARI
                code in 0x0C00..0x0C7F -> return ScriptFamily.TELUGU
                code in 0x0C80..0x0CFF -> return ScriptFamily.KANNADA
                code in 0x0D00..0x0D7F -> return ScriptFamily.MALAYALAM
                code in 0x0600..0x06FF -> return ScriptFamily.ARABIC
                code in 0x0400..0x04FF -> return ScriptFamily.CYRILLIC
                code in 0x4E00..0x9FFF -> return ScriptFamily.CJK
                code in 0xAC00..0xD7AF -> return ScriptFamily.HANGUL
            }
        }
        return ScriptFamily.LATIN_OR_UNKNOWN
    }

    /**
     * Calculates compatibility score between style clusters.
     * Strict negative barriers prevent harsh jumps (e.g. Romantic -> Rock/Metal/Club).
     */
    fun computeStyleAffinity(seed: StyleCluster, candidate: StyleCluster): Double {
        if (seed == StyleCluster.GENERAL || candidate == StyleCluster.GENERAL) return 0.0
        if (seed == candidate) return 40.0

        return when (seed) {
            StyleCluster.ROMANTIC_BALLAD_ACOUSTIC -> when (candidate) {
                StyleCluster.ROCK_METAL_HARDCORE -> -120.0
                StyleCluster.ELECTRONIC_DANCE_CLUB -> -90.0
                StyleCluster.FOLK_COUNTRY_ROOTS -> -40.0
                StyleCluster.HIPHOP_RAP_R_AND_B -> -30.0
                StyleCluster.CLASSICAL_AMBIENT_LOFI -> 20.0
                StyleCluster.POP_UPBEAT_GENERAL -> 5.0
                else -> 0.0
            }
            StyleCluster.ROCK_METAL_HARDCORE -> when (candidate) {
                StyleCluster.ROMANTIC_BALLAD_ACOUSTIC -> -120.0
                StyleCluster.CLASSICAL_AMBIENT_LOFI -> -90.0
                StyleCluster.ELECTRONIC_DANCE_CLUB -> -20.0
                StyleCluster.FOLK_COUNTRY_ROOTS -> 10.0
                StyleCluster.HIPHOP_RAP_R_AND_B -> -40.0
                StyleCluster.POP_UPBEAT_GENERAL -> 10.0
                else -> 0.0
            }
            StyleCluster.FOLK_COUNTRY_ROOTS -> when (candidate) {
                StyleCluster.ELECTRONIC_DANCE_CLUB -> -100.0
                StyleCluster.HIPHOP_RAP_R_AND_B -> -80.0
                StyleCluster.ROCK_METAL_HARDCORE -> 10.0
                StyleCluster.ROMANTIC_BALLAD_ACOUSTIC -> -10.0
                StyleCluster.CLASSICAL_AMBIENT_LOFI -> 15.0
                else -> 0.0
            }
            StyleCluster.HIPHOP_RAP_R_AND_B -> when (candidate) {
                StyleCluster.FOLK_COUNTRY_ROOTS -> -80.0
                StyleCluster.ROCK_METAL_HARDCORE -> -40.0
                StyleCluster.ELECTRONIC_DANCE_CLUB -> 15.0
                StyleCluster.POP_UPBEAT_GENERAL -> 20.0
                else -> 0.0
            }
            StyleCluster.ELECTRONIC_DANCE_CLUB -> when (candidate) {
                StyleCluster.ROMANTIC_BALLAD_ACOUSTIC -> -90.0
                StyleCluster.FOLK_COUNTRY_ROOTS -> -100.0
                StyleCluster.CLASSICAL_AMBIENT_LOFI -> -50.0
                StyleCluster.POP_UPBEAT_GENERAL -> 25.0
                StyleCluster.HIPHOP_RAP_R_AND_B -> 15.0
                else -> 0.0
            }
            StyleCluster.CLASSICAL_AMBIENT_LOFI -> when (candidate) {
                StyleCluster.ROCK_METAL_HARDCORE -> -100.0
                StyleCluster.ELECTRONIC_DANCE_CLUB -> -60.0
                StyleCluster.ROMANTIC_BALLAD_ACOUSTIC -> 20.0
                else -> 0.0
            }
            StyleCluster.POP_UPBEAT_GENERAL -> when (candidate) {
                StyleCluster.ROCK_METAL_HARDCORE -> 10.0
                StyleCluster.ELECTRONIC_DANCE_CLUB -> 25.0
                StyleCluster.HIPHOP_RAP_R_AND_B -> 20.0
                else -> 0.0
            }
            StyleCluster.GENERAL -> 0.0
        }
    }

    /**
     * Classifies a track into a stylistic mood and genre cluster based on title,
     * artist, and album keywords.
     */
    fun detectStyleCluster(track: Track): StyleCluster {
        val text = "${track.title} ${track.artist} ${track.album}".lowercase()

        if (text.containsAny(ROMANTIC_WORDS)) return StyleCluster.ROMANTIC_BALLAD_ACOUSTIC
        if (text.containsAny(ROCK_WORDS)) return StyleCluster.ROCK_METAL_HARDCORE
        if (text.containsAny(FOLK_WORDS)) return StyleCluster.FOLK_COUNTRY_ROOTS
        if (text.containsAny(HIPHOP_WORDS)) return StyleCluster.HIPHOP_RAP_R_AND_B
        if (text.containsAny(ELECTRONIC_WORDS)) return StyleCluster.ELECTRONIC_DANCE_CLUB
        if (text.containsAny(AMBIENT_WORDS)) return StyleCluster.CLASSICAL_AMBIENT_LOFI
        if (text.containsAny(POP_WORDS)) return StyleCluster.POP_UPBEAT_GENERAL

        return StyleCluster.GENERAL
    }

    private fun String.containsAny(words: Array<String>): Boolean {
        for (w in words) {
            if (this.contains(w)) return true
        }
        return false
    }

    private fun extractArtistTokens(artistStr: String): Set<String> {
        if (artistStr.isBlank()) return emptySet()
        val clean = artistStr.lowercase()
            .replace(ARTIST_SPLIT_REGEX, ",")
            .replace('&', ',')
            .replace(';', ',')
            .replace('/', ',')
        return clean.split(',')
            .asSequence()
            .map { it.trim() }
            .filter { it.length > 1 }
            .toSet()
    }

    private fun extractKeywords(title: String): Set<String> {
        if (title.isBlank()) return emptySet()
        val clean = title.lowercase().replace(NON_ALNUM_REGEX, " ")
        return clean.split(WHITESPACE_REGEX)
            .asSequence()
            .filter { it.length > 2 && it !in STOP_WORDS }
            .toSet()
    }

    private companion object {
        const val CHAIN_LOOKAHEAD_WINDOW = 60
        const val MAX_TRACKS_PER_ARTIST = 2
        const val MAX_SESSION_SEEDS = 4
        const val SESSION_DECAY = 0.65
        const val TWO_HOURS_MS = 2L * 60 * 60 * 1000
        const val ONE_DAY_MS = 24L * 60 * 60 * 1000
        const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000

        val ARTIST_SPLIT_REGEX = Regex("(?i)\\b(feat\\.?|ft\\.?|with|featuring|vs\\.?|and)\\b")
        val NON_ALNUM_REGEX = Regex("[^a-z0-9\\s]")
        val WHITESPACE_REGEX = Regex("\\s+")
        val VARIANT_PAREN_REGEX = Regex(
            """[\[(][^\])]*(?:\blive\b|\bslowed\b|\breverb\b|\bremix\b|\bacoustic\b|\bunplugged\b|\binstrumental\b|\bsped up\b|\bnightcore\b|\b8d\b|\blofi\b|\blo-fi\b|\bedit\b|\bversion\b|\bmix\b|\bremaster\b|\bradio\b|\bkaraoke\b|\bcover\b)[^\])]*[\])]""",
            RegexOption.IGNORE_CASE,
        )
        val VARIANT_DASH_SUFFIX_REGEX = Regex(
            """\s+-\s+(?:.*\b(?:live|slowed|reverb|remix|acoustic|unplugged|instrumental|sped up|nightcore|lofi|lo-fi|edit|version|mix|remaster|karaoke|cover)\b.*)$""",
            RegexOption.IGNORE_CASE,
        )
        val STOP_WORDS = setOf("the", "a", "an", "and", "or", "feat", "ft", "in", "on", "at", "to", "for", "of", "with")

        val ROMANTIC_WORDS = arrayOf(
            "romantic", "romance", "love", "ballad", "acoustic", "unplugged",
            "slow", "heart", "tender", "sweet", "piano version", "lullaby",
            "gentle", "soft", "intimate", "candle", "hug", "kiss", "lovers",
        )
        val ROCK_WORDS = arrayOf(
            "rock", "metal", "heavy", "punk", "grunge", "hardcore", "electric",
            "riff", "screamo", "distorted", "thrash", "iron", "metallica", "ac/dc",
            "slayer", "slipknot", "nirvana", "guitar solo",
        )
        val FOLK_WORDS = arrayOf(
            "folk", "country", "bluegrass", "americana", "banjo", "fiddle",
            "roots", "cowboy", "nashville", "western", "traditional",
        )
        val HIPHOP_WORDS = arrayOf(
            "rap", "hip hop", "hip-hop", "trap", "drill", "freestyle", "cypher",
            "r&b", "soul", "urban", "beats", "rhyme", "mc ", "dj ", "eminem", "drake",
        )
        val ELECTRONIC_WORDS = arrayOf(
            "edm", "electronic", "house", "techno", "dance", "club", "remix",
            "rave", "dubstep", "trance", "synthwave", "electro", "dj mix", "extended mix",
        )
        val AMBIENT_WORDS = arrayOf(
            "classical", "orchestra", "symphony", "ambient", "lofi", "lo-fi",
            "instrumental", "chillout", "meditation", "sleep", "study", "mozart",
            "beethoven", "bach", "chopin",
        )
        val POP_WORDS = arrayOf(
            "pop", "upbeat", "cheerful", "party", "summer", "dance pop", "synthpop",
        )
    }
}

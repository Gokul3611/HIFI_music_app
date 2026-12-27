package com.stash.core.data.radio

/**
 * One potential radio track before YouTube resolution.
 *
 * [videoId] is known for artist-radio picks (they come from a YT `popular`
 * list) and null for song-radio similar-track picks (resolved via
 * `searchCanonicalVideoId` at emit time). [weight] is the source artist's
 * relative frequency (seed share, or a neighbor's Last.fm match score); the
 * interleaver uses it to decide how often this candidate's artist appears.
 */
data class RadioCandidate(
    val artist: String,
    val title: String,
    val videoId: String?,
    val weight: Float,
    val thumbnailUrl: String? = null,
)

/** Stable per-station identity for the no-repeat set. */
internal fun RadioCandidate.identity(): String =
    videoId?.takeIf { it.isNotBlank() }
        ?: (artist.trim().lowercase() + "|" + title.trim().lowercase())

private val PRIMARY_ARTIST_SPLIT_REGEX =
    Regex("""(?i)\s+(?:feat\.?|ft\.?|featuring|with)\s+|\s*[&;,/]\s*""")

/** Normalized primary artist key for grouping, deduplication, and cooldowns. */
internal fun primaryArtistKey(artist: String): String {
    val trimmed = artist.trim().lowercase()
    if (trimmed.isEmpty()) return ""
    return trimmed.split(PRIMARY_ARTIST_SPLIT_REGEX, limit = 2).first().trim()
}

/**
 * Live, in-memory state of one station. Mutable cursor + no-repeat set; not
 * persisted (a process kill ends the station — queued tracks still play out).
 * Created and mutated only by [RadioStationGenerator]; consumed by the player.
 */
class RadioSession internal constructor(
    internal val seed: RadioSeed,
    internal val ordered: MutableList<RadioCandidate>,
    internal val played: MutableSet<String>,   // identity() + resolved-videoId keys already emitted
) {
    internal var cursor: Int = 0

    /** True once the pool is exhausted and no further widening is possible. */
    internal var exhausted: Boolean = false

    /** YouTube Music Up Next radio continuation token and seed videoId for song-radio paging. */
    internal var ytContinuation: String? = null
    internal var ytSeedVideoId: String? = null

    /** Cross-page normalized `"primaryArtist|baseTitle"` keys to prevent duplicate variants across widen(). */
    internal val seenBaseKeys: MutableSet<String> = mutableSetOf()

    /** Live in-session artist penalty multiplier from early skips (default 1.0f, floor 0.15f). */
    internal val artistPenalty: MutableMap<String, Float> = mutableMapOf()

    /** Last few positively engaged videoIds used to pivot widen() if the seed continuation dries up. */
    internal val recentSeedVideoIds: ArrayDeque<String> = ArrayDeque()

    /**
     * Neighbors not yet used, consumed NEIGHBOR_POOL at a time by widening.
     * This is what keeps the station extending: artist radio fills it at start
     * (with the neighbors AFTER the first pool); song radio lazy-loads it on the
     * first widen. Draining it — not re-fetching the same top-N — is the fix for
     * "widen returns the same already-played neighbors."
     */
    internal val remainingNeighbors: ArrayDeque<com.stash.core.data.lastfm.LastFmSimilarArtist> = ArrayDeque()
    internal var neighborsLoaded: Boolean = false

    /**
     * Record a user-initiated early skip (e.g. < 30s). Marks the track played,
     * decays the artist's penalty multiplier, and immediately prunes remaining
     * unemitted tracks from that artist once they hit 2+ early skips.
     */
    fun recordEarlySkip(artist: String, title: String, videoId: String? = null) {
        if (!videoId.isNullOrBlank()) played += "vid:$videoId"
        played += "${artist.trim().lowercase()}|${title.trim().lowercase()}"
        val key = primaryArtistKey(artist)
        if (key.isEmpty()) return
        val nextPenalty = ((artistPenalty[key] ?: 1.0f) * EARLY_SKIP_MULTIPLIER).coerceAtLeast(MIN_ARTIST_PENALTY)
        artistPenalty[key] = nextPenalty
        if (nextPenalty <= PRUNE_ARTIST_PENALTY_THRESHOLD && cursor < ordered.size) {
            val remaining = ordered.subList(cursor, ordered.size)
            if (remaining.count { primaryArtistKey(it.artist) != key } >= 2) {
                remaining.removeAll { primaryArtistKey(it.artist) == key }
            }
        }
    }

    /** Record a completed or strongly engaged listen, relaxing penalty and queuing a pivot seed. */
    fun recordPositivePlay(artist: String, title: String, videoId: String? = null) {
        val key = primaryArtistKey(artist)
        if (key.isNotEmpty()) {
            artistPenalty[key]?.let { old ->
                artistPenalty[key] = (old * POSITIVE_PLAY_RECOVERY).coerceAtMost(1.0f)
            }
        }
        val vid = videoId?.takeIf { it.isNotBlank() } ?: return
        recentSeedVideoIds.remove(vid)
        recentSeedVideoIds.addLast(vid)
        while (recentSeedVideoIds.size > MAX_RECENT_SEEDS) {
            recentSeedVideoIds.removeFirst()
        }
    }

    companion object {
        internal const val EARLY_SKIP_MULTIPLIER = 0.45f
        internal const val MIN_ARTIST_PENALTY = 0.15f
        internal const val PRUNE_ARTIST_PENALTY_THRESHOLD = 0.25f
        internal const val POSITIVE_PLAY_RECOVERY = 1.25f
        internal const val MAX_RECENT_SEEDS = 3
    }
}

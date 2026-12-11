package com.stash.core.data.radio

import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmSimilarArtist
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.core.model.YouTubeVideoId
import com.stash.data.ytmusic.CanonicalMatch
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.TrackSummary
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds and extends a balanced radio station: Last.fm chooses the taste graph,
 * YouTube supplies real playable videoIds. Stateless across stations — all live
 * state lives in the returned [RadioSession]. Plain `@Inject` (both clients are
 * injectable); no Hilt module needed.
 */
@Singleton
class RadioStationGenerator @Inject constructor(
    private val lastFm: LastFmApiClient,
    private val yt: YTMusicApiClient,
) {
    /** Start a station: returns the session + the first playable batch. */
    suspend fun start(seed: RadioSeed): Pair<RadioSession, List<Track>> = when (seed) {
        is RadioSeed.Artist -> startArtist(seed)
        is RadioSeed.Song -> startSong(seed)
    }

    private suspend fun startArtist(seed: RadioSeed.Artist): Pair<RadioSession, List<Track>> {
        // Fetch the FULL ranked neighbor list once; use the first NEIGHBOR_POOL now
        // and page the rest during widening (see widen()). Fetching the same top-N
        // again later would only re-return already-played neighbors.
        var allNeighbors = lastFm.getSimilarArtists(seed.name, limit = NEIGHBOR_MAX)
            .getOrDefault(emptyList())
        if (allNeighbors.isEmpty()) {
            val artistId = seed.ytBrowseId ?: yt.resolveArtist(seed.name)?.id
            if (artistId != null) {
                val profile = runCatching { yt.getArtist(artistId) }.getOrNull()
                allNeighbors = profile?.related.orEmpty().map { LastFmSimilarArtist(it.name, 0.5f) }
            }
        }
        val neighbors = allNeighbors.take(NEIGHBOR_POOL)
        // Resolve seed (via known browseId) + each neighbor's popular list, in parallel.
        val artistTracks: Map<String, List<TrackSummary>> = coroutineScope {
            val seedJob = async { seed.name to seedPopular(seed) }
            val neighborJobs = neighbors.map { n ->
                async { n.name to resolvePopular(n.name) }
            }
            (listOf(seedJob) + neighborJobs).awaitAll().toMap()
        }
        val pool = buildArtistPool(seed.name, neighbors, artistTracks)
        val session = RadioSession(seed, RadioInterleaver.order(pool).toMutableList(), mutableSetOf())
        session.remainingNeighbors.addAll(allNeighbors.drop(NEIGHBOR_POOL))
        session.neighborsLoaded = true
        return session to drainBatch(session, FIRST_BATCH)
    }

    private suspend fun seedPopular(seed: RadioSeed.Artist): List<TrackSummary> {
        val browseId = seed.ytBrowseId ?: yt.resolveArtist(seed.name)?.id ?: return emptyList()
        return runCatching { yt.getArtist(browseId).popular }.getOrDefault(emptyList())
    }

    private suspend fun resolvePopular(name: String): List<TrackSummary> {
        val id = yt.resolveArtist(name)?.id ?: return emptyList()
        return runCatching { yt.getArtist(id).popular }.getOrDefault(emptyList())
    }

    /**
     * Seed weight tuned so that WITHIN the current pool the seed is the single
     * most frequent artist — weight = SEED_SHARE/(1-SEED_SHARE) * W (W = total
     * neighbor weight) makes the seed's weight ~1/3 of the total, so the
     * interleaver front-loads the seed's tracks across the opening. The seed has
     * a finite catalog (~[TRACKS_PER_ARTIST] popular tracks), so as the station
     * widens to more neighbors the seed naturally recedes — "recognizable open,
     * always drifting outward." A literal steady 1/3-forever is impossible
     * without repeating the seed's few tracks, which the no-repeat set forbids.
     */
    private fun buildArtistPool(
        seedName: String,
        neighbors: List<LastFmSimilarArtist>,
        tracks: Map<String, List<TrackSummary>>,
    ): List<RadioCandidate> {
        val neighborWeightSum = neighbors.sumOf { it.match.coerceAtLeast(0.05f).toDouble() }.toFloat()
        val seedWeight = if (neighborWeightSum <= 0f) 1f
            else (SEED_SHARE / (1f - SEED_SHARE)) * neighborWeightSum
        val out = ArrayList<RadioCandidate>()
        tracks[seedName]?.take(TRACKS_PER_ARTIST)?.forEach {
            out += RadioCandidate(seedName, it.title, it.videoId, seedWeight, it.thumbnailUrl)
        }
        for (n in neighbors) {
            val w = n.match.coerceAtLeast(0.05f)
            tracks[n.name]?.take(TRACKS_PER_ARTIST)?.forEach {
                out += RadioCandidate(n.name, it.title, it.videoId, w, it.thumbnailUrl)
            }
        }
        return out
    }

    /** Walk the ordered pool from the cursor, emit up to [size] fresh tracks,
     *  resolving any candidate that still lacks a videoId. Skips dupes + misses.
     *  Does NOT set `exhausted` — widen() owns that (the pool may still widen). */
    internal suspend fun drainBatch(session: RadioSession, size: Int): List<Track> {
        val prefetched = prefetchMatches(session, size + RESOLVE_SLACK)
        val out = ArrayList<Track>(size)
        while (out.size < size && session.cursor < session.ordered.size) {
            val cand = session.ordered[session.cursor++]
            val id = cand.identity()
            if (id in session.played) continue
            // Candidates with a known videoId (artist-radio, seeded song) keep
            // their own thumbnail; those without one resolve via YT Music search,
            // which also yields the song's square album cover — so no-thumbnail
            // candidates get a crisp cover instead of the low-res video frame.
            val existingId = cand.videoId?.takeIf { it.isNotBlank() }
            val videoId: String
            val resolvedArt: String?
            if (existingId != null) {
                videoId = existingId
                resolvedArt = null
            } else {
                val match = (if (id in prefetched) prefetched[id] else yt.searchCanonicalMatch(cand.artist, cand.title))
                    ?: continue
                videoId = match.videoId
                resolvedArt = match.thumbnailUrl
            }
            // Two different candidates (e.g. a seed-artist top track and a similar
            // track) can resolve to the SAME videoId — guard on the resolved id too
            // so the same audio never plays twice in one station.
            val vidKey = "vid:$videoId"
            if (vidKey in session.played) continue
            session.played += id
            session.played += vidKey
            out += cand.toTrack(videoId, resolvedArt)
        }
        return out
    }

    /**
     * Resolves, concurrently, the next [count] candidates from the cursor that
     * still need a YouTube search, keyed by [identity] (a null value is a
     * miss). [drainBatch] used to search them one at a time: every song-radio
     * candidate but the seed lacks a videoId, so the first batch waited on
     * about a dozen sequential searches (5-10 s) before anything could play.
     * Artist radio already resolves its neighbours in parallel. Candidates
     * past [count] (when misses or duplicates use up the lookahead) are still
     * searched one by one in [drainBatch].
     */
    private suspend fun prefetchMatches(session: RadioSession, count: Int): Map<String, CanonicalMatch?> {
        val toResolve = LinkedHashMap<String, RadioCandidate>()
        var i = session.cursor
        while (toResolve.size < count && i < session.ordered.size) {
            val cand = session.ordered[i++]
            if (!cand.videoId.isNullOrBlank()) continue
            val id = cand.identity()
            if (id !in session.played) toResolve.putIfAbsent(id, cand)
        }
        if (toResolve.isEmpty()) return emptyMap()
        return coroutineScope {
            toResolve.entries.chunked(RESOLVE_PARALLELISM).flatMap { chunk ->
                chunk.map { (id, cand) ->
                    async { id to yt.searchCanonicalMatch(cand.artist, cand.title) }
                }.awaitAll()
            }.toMap()
        }
    }

    /** The next playable batch. Widens the pool when it nears exhaustion. */
    suspend fun nextBatch(session: RadioSession): List<Track> {
        if (session.cursor >= session.ordered.size - WIDEN_THRESHOLD && !session.exhausted) {
            widen(session)
        }
        return drainBatch(session, GROW_BATCH)
    }

    /** Append more candidates by PAGING the unused neighbor list (never
     *  re-fetching the same top-N, which would only re-return already-played
     *  neighbors). Song radio lazy-loads the neighbor list here on first widen;
     *  artist radio filled it at start. Sets [exhausted] only when no neighbors
     *  remain to try. */
    private suspend fun widen(session: RadioSession) {
        if (!session.ytContinuation.isNullOrBlank() && !session.ytSeedVideoId.isNullOrBlank()) {
            val page = runCatching {
                yt.getUpNextRadio(
                    videoId = session.ytSeedVideoId!!,
                    continuation = session.ytContinuation,
                )
            }.getOrNull()
            session.ytContinuation = page?.continuation
            val seedTitle = (session.seed as? RadioSeed.Song)?.title
            val seedModifiers = seedTitle?.let(::variantModifiers).orEmpty()
            val seenKeys = HashSet<String>()
            val freshYt = page?.tracks.orEmpty()
                .filter { track ->
                    val mods = variantModifiers(track.title)
                    val disallowed = mods - seedModifiers
                    if (disallowed.any { it in ALWAYS_UNWANTED_MODIFIERS }) return@filter false
                    val base = normalizeBaseTitle(track.title)
                    if (seedTitle != null && base == normalizeBaseTitle(seedTitle) && disallowed.isNotEmpty()) {
                        return@filter false
                    }
                    val key = "${track.artist.trim().lowercase()}|$base"
                    seenKeys.add(key)
                }
                .map { RadioCandidate(it.artist, it.title, it.videoId, YT_UP_NEXT_WEIGHT, it.thumbnailUrl) }
                .filter { it.identity() !in session.played && "vid:${it.videoId}" !in session.played }
            if (freshYt.isNotEmpty()) {
                session.ordered += RadioInterleaver.order(freshYt)
                return
            }
        }
        if (!session.neighborsLoaded) {
            val seedArtistName = when (val s = session.seed) {
                is RadioSeed.Artist -> s.name
                is RadioSeed.Song -> s.artist
            }
            val lastFmNeighbors = lastFm.getSimilarArtists(seedArtistName, limit = NEIGHBOR_MAX).getOrDefault(emptyList())
            if (lastFmNeighbors.isNotEmpty()) {
                session.remainingNeighbors.addAll(lastFmNeighbors)
            } else {
                val artistId = yt.resolveArtist(seedArtistName)?.id
                if (artistId != null) {
                    val profile = runCatching { yt.getArtist(artistId) }.getOrNull()
                    val ytNeighbors = profile?.related.orEmpty().map { LastFmSimilarArtist(it.name, 0.5f) }
                    session.remainingNeighbors.addAll(ytNeighbors)
                }
            }
            session.neighborsLoaded = true
        }
        if (session.remainingNeighbors.isEmpty()) { session.exhausted = true; return }
        // Page the next slice of never-used neighbors.
        val next = ArrayList<LastFmSimilarArtist>()
        while (next.size < NEIGHBOR_POOL && session.remainingNeighbors.isNotEmpty()) {
            next += session.remainingNeighbors.removeFirst()
        }
        val fresh = ArrayList<RadioCandidate>()
        for (n in next) {
            val id = yt.resolveArtist(n.name)?.id ?: continue
            val popular = runCatching { yt.getArtist(id).popular }.getOrDefault(emptyList())
            popular.take(TRACKS_PER_ARTIST).forEach {
                val cand = RadioCandidate(n.name, it.title, it.videoId, n.match.coerceAtLeast(0.05f), it.thumbnailUrl)
                if (cand.identity() !in session.played) fresh += cand
            }
        }
        if (fresh.isEmpty()) {
            // This slice yielded nothing new; only truly done when no neighbors remain.
            if (session.remainingNeighbors.isEmpty()) session.exhausted = true
            return
        }
        session.ordered += RadioInterleaver.order(fresh)
    }

    private fun RadioCandidate.toTrack(videoId: String, resolvedArt: String? = null) = Track(
        id = videoId.hashCode().toLong(),
        title = title,
        artist = artist,
        durationMs = 0L,
        // Album art, best-first: the candidate's own InnerTube cover (artist-radio
        // popular tracks carry a square 544px one), else the square album cover
        // pulled from the YT Music search that resolved the videoId (song-radio /
        // Last.fm neighbours), else the low-res video frame as a last resort. This
        // is the single chokepoint every emitted radio Track flows through.
        albumArtUrl = thumbnailUrl ?: resolvedArt ?: ytThumbnail(videoId),
        youtubeId = videoId,
        source = MusicSource.YOUTUBE,
        isStreamable = true,
    )

    /** YouTube thumbnail for a videoId, used only when a track has no richer
     *  cover. `maxresdefault` (1280x720) is the full 16:9 frame with NO black
     *  letterbox bars (unlike `hqdefault`/`sddefault`, which pad 16:9 into a 4:3
     *  frame), so it center-crops cleanly to a square without black space —
     *  same reason this used to ask for `mqdefault`, but four times the width.
     *  Videos without one are walked back down by `ArtFallbackInterceptor`.
     *  The player upgrades this to the square Qobuz cover once qbdlx resolves.
     *  Null for an id without the YouTube video-id shape: the id came from a
     *  server response and is only built into a URL when it has it. */
    private fun ytThumbnail(videoId: String): String? =
        videoId.takeIf(YouTubeVideoId::isValid)?.let { "https://i.ytimg.com/vi/$it/maxresdefault.jpg" }

    private suspend fun startSong(seed: RadioSeed.Song): Pair<RadioSession, List<Track>> {
        val seedVideoId = seed.ytVideoId
            ?: runCatching { yt.searchCanonicalVideoId(seed.artist, seed.title) }.getOrNull()

        val (upNextPage, relatedTracks, similar, seedTop) = coroutineScope {
            val upNextJob = async {
                seedVideoId?.let { runCatching { yt.getUpNextRadio(it) }.getOrNull() }
            }
            val relatedJob = async {
                seedVideoId?.let { runCatching { yt.getRelatedSongs(it) }.getOrNull() }.orEmpty()
            }
            val similarJob = async {
                runCatching {
                    lastFm.getSimilarTracks(seed.artist, seed.title, limit = NEIGHBOR_LIMIT)
                        .getOrDefault(emptyList())
                        .take(SONG_SIMILAR_POOL)
                }.getOrDefault(emptyList())
            }
            val seedTopJob = async {
                runCatching {
                    lastFm.getArtistTopTracks(seed.artist, limit = TRACKS_PER_ARTIST)
                        .getOrDefault(emptyList())
                }.getOrDefault(emptyList())
            }
            Quadruple(upNextJob.await(), relatedJob.await(), similarJob.await(), seedTopJob.await())
        }

        val seedBaseTitle = normalizeBaseTitle(seed.title)
        val seedModifiers = variantModifiers(seed.title)

        // Combine YT Music Up Next (RDAMVM) + Related, deduping by videoId and
        // preserving Up Next ordering first.
        val ytSeenIds = HashSet<String>()
        if (seedVideoId != null) ytSeenIds += seedVideoId
        val ytRawTracks = buildList {
            upNextPage?.tracks.orEmpty().forEach { t ->
                if (ytSeenIds.add(t.videoId)) add(t to YT_UP_NEXT_WEIGHT)
            }
            relatedTracks.forEach { t ->
                if (ytSeenIds.add(t.videoId)) add(t to YT_RELATED_WEIGHT)
            }
        }
        val strongYtPool = ytRawTracks.size >= STRONG_YT_POOL_SIZE

        // Expected Unicode scripts from seed + YT Music pool for regional/language affinity.
        val expectedScripts = buildSet {
            addAll(detectScripts("${seed.title} ${seed.artist}"))
            ytRawTracks.forEach { (t, _) -> addAll(detectScripts("${t.title} ${t.artist}")) }
        }

        val seenBaseKeys = HashSet<String>()
        // Reserve the seed's own base title + artist so duplicate variants of the seed are skipped.
        seenBaseKeys += "${seed.artist.trim().lowercase()}|$seedBaseTitle"

        fun acceptCandidate(artist: String, title: String): Boolean {
            val mods = variantModifiers(title)
            val disallowed = mods - seedModifiers
            if (disallowed.any { it in ALWAYS_UNWANTED_MODIFIERS }) return false
            val base = normalizeBaseTitle(title)
            if (base == seedBaseTitle && artist.equals(seed.artist, ignoreCase = true)) return false
            if (base == seedBaseTitle && disallowed.isNotEmpty()) return false
            return seenBaseKeys.add("${artist.trim().lowercase()}|$base")
        }

        // Process non-variant candidates before variant candidates so the clean studio
        // version wins over a live/remix/cover duplicate with the same base title.
        val ytOrderedByCleanliness = ytRawTracks.sortedBy { (t, _) ->
            if ((variantModifiers(t.title) - seedModifiers).isEmpty()) 0 else 1
        }
        val ytCandidates = ytOrderedByCleanliness.mapNotNull { (t, weight) ->
            if (!acceptCandidate(t.artist, t.title)) return@mapNotNull null
            RadioCandidate(t.artist, t.title, t.videoId, weight, t.thumbnailUrl)
        }

        val lastFmScale = if (strongYtPool) LASTFM_BLEND_SCALE_WITH_STRONG_YT else 1f
        val similarCandidates = similar.mapNotNull { s ->
            if (!acceptCandidate(s.artist, s.title)) return@mapNotNull null
            if (expectedScripts.isNotEmpty()) {
                val candScripts = detectScripts("${s.title} ${s.artist}")
                if (candScripts.isNotEmpty() && candScripts.none { it in expectedScripts }) {
                    return@mapNotNull null
                }
            }
            RadioCandidate(s.artist, s.title, null, s.match.coerceAtLeast(0.05f) * lastFmScale)
        }

        val neighborWeightSum = (ytCandidates.sumOf { it.weight.toDouble() } +
            similarCandidates.sumOf { it.weight.toDouble() }).toFloat()
        val seedWeight = if (neighborWeightSum <= 0f) 1f
            else (SEED_SHARE / (1f - SEED_SHARE)) * neighborWeightSum

        val pool = ArrayList<RadioCandidate>()
        // Seed share: the seeded track first, then the seed artist's top tracks.
        pool += RadioCandidate(seed.artist, seed.title, seedVideoId, seedWeight)
        seedTop.forEach { top ->
            if (acceptCandidate(seed.artist, top.title)) {
                pool += RadioCandidate(seed.artist, top.title, null, seedWeight)
            }
        }
        pool += ytCandidates
        pool += similarCandidates

        // Last-resort fallback: if neither YT Music Up Next/Related nor Last.fm produced
        // anything beyond the seed, resolve the seed artist's profile & related artists.
        if (ytCandidates.isEmpty() && similarCandidates.isEmpty()) {
            val artistId = yt.resolveArtist(seed.artist)?.id
            if (artistId != null) {
                val profile = runCatching { yt.getArtist(artistId) }.getOrNull()
                profile?.popular.orEmpty()
                    .take(TRACKS_PER_ARTIST)
                    .forEach { track ->
                        if (acceptCandidate(track.artist, track.title)) {
                            pool += RadioCandidate(
                                artist = track.artist,
                                title = track.title,
                                videoId = track.videoId,
                                weight = seedWeight,
                                thumbnailUrl = track.thumbnailUrl,
                            )
                        }
                    }
                profile?.related.orEmpty().take(5).forEach { rel ->
                    val relPopular = runCatching { yt.getArtist(rel.id).popular.take(4) }.getOrDefault(emptyList())
                    relPopular.forEach { track ->
                        if (acceptCandidate(track.artist, track.title)) {
                            pool += RadioCandidate(
                                artist = track.artist,
                                title = track.title,
                                videoId = track.videoId,
                                weight = 0.5f,
                                thumbnailUrl = track.thumbnailUrl,
                            )
                        }
                    }
                }
            }
        }

        val session = RadioSession(seed, RadioInterleaver.order(pool).toMutableList(), mutableSetOf()).apply {
            ytSeedVideoId = seedVideoId
            ytContinuation = upNextPage?.continuation
        }
        return session to drainBatch(session, FIRST_BATCH)
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun variantModifiers(title: String): Set<String> {
        val lower = title.lowercase()
        val found = HashSet<String>()
        for (mod in VARIANT_MODIFIERS) {
            if (Regex("""\b${Regex.escape(mod)}\b""").containsMatchIn(lower)) {
                found += mod
            }
        }
        return found
    }

    private fun normalizeBaseTitle(title: String): String =
        title.lowercase()
            .replace(PAREN_VARIANT_REGEX, " ")
            .replace(DASH_VARIANT_REGEX, " ")
            .replace(NON_WORD_REGEX, " ")
            .trim()
            .replace(WHITESPACE_REGEX, " ")

    private fun detectScripts(text: String): Set<Character.UnicodeScript> {
        val scripts = HashSet<Character.UnicodeScript>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val script = Character.UnicodeScript.of(cp)
            if (script != Character.UnicodeScript.COMMON &&
                script != Character.UnicodeScript.INHERITED &&
                script != Character.UnicodeScript.UNKNOWN &&
                script != Character.UnicodeScript.LATIN
            ) {
                scripts += script
            }
            i += Character.charCount(cp)
        }
        return scripts
    }

    companion object {
        const val SEED_SHARE = 1f / 3f
        const val NEIGHBOR_LIMIT = 30    // Last.fm page size for song getSimilarTracks
        const val NEIGHBOR_MAX = 100     // full artist-neighbor list (paged by widen)
        const val NEIGHBOR_POOL = 12     // neighbors consumed per pool/widen slice
        const val TRACKS_PER_ARTIST = 6
        const val FIRST_BATCH = 12
        const val GROW_BATCH = 12
        const val WIDEN_THRESHOLD = 6
        const val SONG_SIMILAR_POOL = 40

        const val STRONG_YT_POOL_SIZE = 8
        const val YT_UP_NEXT_WEIGHT = 1.0f
        const val YT_RELATED_WEIGHT = 0.85f
        const val LASTFM_BLEND_SCALE_WITH_STRONG_YT = 0.35f

        /** Extra candidates resolved ahead of a batch, to cover typical misses. */
        const val RESOLVE_SLACK = 3

        /** YouTube searches in flight at once while prefetching. */
        const val RESOLVE_PARALLELISM = 5

        private val VARIANT_MODIFIERS = setOf(
            "live", "slowed", "reverb", "remix", "cover", "karaoke", "8d", "nightcore", "sped up",
        )
        private val ALWAYS_UNWANTED_MODIFIERS = setOf("slowed", "reverb", "karaoke", "8d", "nightcore", "sped up")
        private val PAREN_VARIANT_REGEX =
            Regex("""[\(\[](?:[^)\]]*\b(?:live|slowed|reverb|remix|cover|karaoke|8d|nightcore|sped up|remaster(?:ed)?|acoustic|unplugged|official\s+(?:audio|video)|lyric\s+video)\b[^)\]]*)[\)\]]""")
        private val DASH_VARIANT_REGEX =
            Regex("""\s+-\s+.*\b(?:live|slowed|reverb|remix|cover|karaoke|8d|nightcore|sped up|remaster(?:ed)?)\b.*$""")
        private val NON_WORD_REGEX = Regex("""[^\p{L}\p{N}\s]""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
}

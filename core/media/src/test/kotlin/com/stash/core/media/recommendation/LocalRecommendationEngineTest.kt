package com.stash.core.media.recommendation

import com.google.common.truth.Truth.assertThat
import com.stash.core.model.Track
import org.junit.Test

class LocalRecommendationEngineTest {

    private val engine = LocalRecommendationEngine()

    private fun track(
        id: Long,
        title: String,
        artist: String,
        album: String = "",
        durationMs: Long = 180000L,
        bitsPerSample: Int? = null,
        sampleRateHz: Int? = null,
    ) = Track(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        bitsPerSample = bitsPerSample,
        sampleRateHz = sampleRateHz,
    )

    @Test
    fun `same artist ranks highest`() {
        val seed = track(1L, "Starboy", "The Weeknd", "Starboy", 230000L)
        val candidate1 = track(2L, "Blinding Lights", "The Weeknd", "After Hours", 200000L)
        val candidate2 = track(3L, "Shape of You", "Ed Sheeran", "Divide", 230000L)

        val recommendations = engine.findSimilarTracks(seed, listOf(candidate1, candidate2))

        assertThat(recommendations).containsExactly(candidate1, candidate2).inOrder()
    }

    @Test
    fun `same album tracks rank higher than unrelated tracks`() {
        val seed = track(1L, "Track 1", "Artist A", "Masterpiece Album")
        val candidateAlbum = track(2L, "Track 2", "Artist A", "Masterpiece Album")
        val candidateDifferent = track(3L, "Other Song", "Different Artist", "Other Album")

        val recommendations = engine.findSimilarTracks(seed, listOf(candidateDifferent, candidateAlbum))

        assertThat(recommendations.first()).isEqualTo(candidateAlbum)
    }

    @Test
    fun `excludes seed itself and already queued IDs`() {
        val seed = track(1L, "Song A", "Artist X")
        val candidate1 = track(1L, "Song A", "Artist X") // Same as seed
        val candidate2 = track(2L, "Song B", "Artist X") // In excludeIds
        val candidate3 = track(3L, "Song C", "Artist X")

        val recommendations = engine.findSimilarTracks(
            seed = seed,
            pool = listOf(candidate1, candidate2, candidate3),
            excludeIds = setOf(2L),
        )

        assertThat(recommendations).containsExactly(candidate3)
    }

    @Test
    fun `duration proximity boosts similar length songs`() {
        val seed = track(1L, "Focus Track", "Ambient Composer", durationMs = 300000L) // 5 min
        val candSimilarLen = track(2L, "Meditation Peace", "Ambient Composer", durationMs = 310000L) // ~5 min
        val candShort = track(3L, "Jingle Quick", "Ambient Composer", durationMs = 30000L) // 30 sec

        val recommendations = engine.findSimilarTracks(seed, listOf(candShort, candSimilarLen))

        assertThat(recommendations.first()).isEqualTo(candSimilarLen)
    }

    @Test
    fun `audiophile hi-res format matching adds synergy bonus`() {
        val seed = track(1L, "Hi-Res Master", "Audiophile Artist", bitsPerSample = 24, sampleRateHz = 96000)
        val hiResCand = track(2L, "Track 2", "Audiophile Artist", bitsPerSample = 24, sampleRateHz = 96000)
        val stdCand = track(3L, "Track 3", "Audiophile Artist", bitsPerSample = 16, sampleRateHz = 44100)

        val recommendations = engine.findSimilarTracks(seed, listOf(stdCand, hiResCand))

        assertThat(recommendations.first()).isEqualTo(hiResCand)
    }

    @Test
    fun `featuring and collaborating artists boost similarity`() {
        val seed = track(1L, "Get Lucky", "Daft Punk feat. Pharrell Williams")
        val candPharrell = track(2L, "Happy", "Pharrell Williams")
        val candUnrelated = track(3L, "Random Song", "Totally Different")

        val recommendations = engine.findSimilarTracks(seed, listOf(candUnrelated, candPharrell))

        assertThat(recommendations.first()).isEqualTo(candPharrell)
    }

    @Test
    fun `romantic ballad rejects heavy rock and loud metal candidates`() {
        val romanticSeed = track(1L, "Endless Love Ballad", "Romantic Singer", durationMs = 210000L)
        val romanticCandidate = track(2L, "Sweet Romantic Heart", "Acoustic Melody", durationMs = 220000L)
        val metalCandidate = track(3L, "Heavy Metal Thrash Screamo", "Iron Riff", durationMs = 215000L)

        val recommendations = engine.findSimilarTracks(
            seed = romanticSeed,
            pool = listOf(metalCandidate, romanticCandidate),
        )

        // The romantic song must be chosen; the metal candidate is filtered/penalized out
        assertThat(recommendations).contains(romanticCandidate)
        assertThat(recommendations).doesNotContain(metalCandidate)
    }

    @Test
    fun `sequenceVibeChain smoothly flows without breaking genre continuity`() {
        val romantic1 = track(1L, "Romantic Candlelight Love", "Artist R1")
        val romantic2 = track(2L, "Acoustic Heart Ballad", "Artist R2")
        val rock1 = track(3L, "Heavy Rock Riff", "Artist Rock1")
        val rock2 = track(4L, "Electric Metal Grunge", "Artist Rock2")

        val pool = listOf(rock1, romantic2, rock2, romantic1)
        val chained = engine.sequenceVibeChain(pool, seedTrack = romantic1)

        // Starting with romantic1, romantic2 must precede rock tracks
        val r2Index = chained.indexOfFirst { it.id == romantic2.id }
        val rock1Index = chained.indexOfFirst { it.id == rock1.id }
        val rock2Index = chained.indexOfFirst { it.id == rock2.id }

        assertThat(r2Index).isLessThan(rock1Index)
        assertThat(r2Index).isLessThan(rock2Index)
    }

    @Test
    fun `strict mode rejects unrelated Hindi tracks after Tamil or Beatles seed`() {
        val beatles = track(1L, "Hey Jude", "The Beatles", "Past Masters", durationMs = 240000L)
        val tamil = track(2L, "காற்று வெளியிடை", "A.R. Rahman", "Kaatru Veliyidai", durationMs = 240000L)
        val hindi = track(3L, "Tum Hi Ho", "Arijit Singh", "Aashiqui 2", durationMs = 240000L)
            .copy(stashLikedAt = 1L, playCount = 20)

        assertThat(engine.findSimilarTracks(beatles, listOf(hindi), strict = true)).isEmpty()
        assertThat(engine.findSimilarTracks(tamil, listOf(hindi), strict = true)).isEmpty()
    }

    @Test
    fun `co-playlist affinity and adjacency rank shared playlist tracks higher`() {
        val seed = track(1L, "Midnight Drive", "Synth Artist")
        val coPlaylistCand = track(2L, "Neon Skyline", "Other Band")
        val adjacentCand = track(3L, "Nightfall", "Third Act")
        val unrelated = track(4L, "Random Track", "Nobody")

        val context = LocalRecommendationContext(
            coPlaylistTrackIds = mapOf(
                coPlaylistCand.id to 1,
                adjacentCand.id to 1,
            ),
            adjacentPlaylistTrackIds = setOf(adjacentCand.id),
        )

        val recs = engine.findSimilarTracksWithContext(
            seed = seed,
            pool = listOf(unrelated, coPlaylistCand, adjacentCand),
            context = context,
            strict = true,
        )

        assertThat(recs).containsExactly(adjacentCand, coPlaylistCand).inOrder()
    }

    @Test
    fun `tag cosine similarity ranks tracks with matching tags highest`() {
        val seed = track(1L, "Nights", "Artist Alpha")
        val matchingTags = track(2L, "Self Control", "Artist Beta")
        val partialTags = track(3L, "Drift", "Artist Gamma")
        val noMatchTags = track(4L, "Unrelated", "Artist Delta")

        val context = LocalRecommendationContext(
            seedTags = mapOf("alternative r&b" to 1.0f, "neo-soul" to 0.8f, "chill" to 0.5f),
            candidateTags = mapOf(
                matchingTags.id to mapOf("alternative r&b" to 1.0f, "neo-soul" to 0.8f, "chill" to 0.5f),
                partialTags.id to mapOf("chill" to 0.6f, "electronic" to 0.9f),
                noMatchTags.id to mapOf("metal" to 1.0f),
            ),
        )

        val recs = engine.findSimilarTracksWithContext(
            seed = seed,
            pool = listOf(noMatchTags, partialTags, matchingTags),
            context = context,
            strict = true,
        )

        assertThat(recs).containsExactly(matchingTags, partialTags).inOrder()
    }

    @Test
    fun `heavy skip-rate penalty demotes frequently skipped tracks`() {
        val seed = track(1L, "Anchor Song", "Same Artist", "Album X")
        val heavilySkipped = track(2L, "Skipped Song", "Same Artist", "Album X")
        val wellLiked = track(3L, "Kept Song", "Same Artist", "Album Y")

        val context = LocalRecommendationContext(
            skipRates = mapOf(
                heavilySkipped.id to 0.75f,
                wellLiked.id to 0.1f,
            ),
            completionRates = mapOf(
                wellLiked.id to 0.9f,
            ),
        )

        val recs = engine.findSimilarTracksWithContext(
            seed = seed,
            pool = listOf(heavilySkipped, wellLiked),
            context = context,
            strict = true,
        )

        assertThat(recs.first()).isEqualTo(wellLiked)
    }

    @Test
    fun `artist diversity prevents top 5 from being all the same artist`() {
        val seed = track(1L, "Seed Track", "Artist A", "Album 1")
        val sameArtistTracks = (2L..6L).map { id ->
            track(id, "Artist A Song $id", "Artist A", "Album 1")
        }
        val otherArtists = listOf(
            track(7L, "Collab Vibe 1", "Artist B"),
            track(8L, "Collab Vibe 2", "Artist C"),
            track(9L, "Collab Vibe 3", "Artist D"),
        )
        val context = LocalRecommendationContext(
            coPlaylistTrackIds = mapOf(7L to 1, 8L to 1, 9L to 1),
        )

        val recs = engine.findSimilarTracksWithContext(
            seed = seed,
            pool = sameArtistTracks + otherArtists,
            context = context,
            limit = 5,
            strict = true,
        )

        assertThat(recs).hasSize(5)
        val distinctArtists = recs.map { it.artist }.toSet()
        assertThat(distinctArtists.size).isAtLeast(3)
        assertThat(recs.count { it.artist == "Artist A" }).isAtMost(2)
    }

    @Test
    fun `deduplicates live slowed reverb and remix variants of seed or picked tracks`() {
        val seed = track(1L, "Starboy", "The Weeknd")
        val slowedSeed = track(2L, "Starboy (Slowed + Reverb)", "The Weeknd")
        val liveSeed = track(3L, "Starboy - Live", "The Weeknd")
        val otherTrack = track(4L, "Blinding Lights", "The Weeknd")
        val remixOther = track(5L, "Blinding Lights [Remix]", "The Weeknd")

        val recs = engine.findSimilarTracksWithContext(
            seed = seed,
            pool = listOf(slowedSeed, liveSeed, otherTrack, remixOther),
            context = LocalRecommendationContext(),
            limit = 5,
            strict = true,
        )

        assertThat(recs).containsExactly(otherTrack)
    }

    @Test
    fun `play-fatigue recency penalty demotes tracks played less than two hours ago`() {
        val now = 10_000_000_000L
        val seed = track(1L, "Seed Track", "Same Artist", "Album X")
        val justPlayed = track(2L, "Just Played", "Same Artist", "Album X")
        val olderTrack = track(3L, "Fresh Track", "Same Artist", "Album X")

        val context = LocalRecommendationContext(
            trackLastPlayedMs = mapOf(
                justPlayed.id to (now - 20L * 60 * 1000),
                olderTrack.id to (now - 14L * 24 * 60 * 60 * 1000),
            ),
            nowMs = now,
        )

        val recs = engine.findSimilarTracksWithContext(
            seed = seed,
            pool = listOf(justPlayed, olderTrack),
            context = context,
            strict = true,
        )

        assertThat(recs.first()).isEqualTo(olderTrack)
    }

    @Test
    fun `artist-level skip rate demotes heavily skipped artists`() {
        val seed = track(1L, "Seed Track", "Anchor Artist")
        val skippedArtistTrack = track(2L, "Track A", "Skipped Artist")
        val cleanArtistTrack = track(3L, "Track B", "Good Artist")

        val context = LocalRecommendationContext(
            coPlaylistTrackIds = mapOf(
                skippedArtistTrack.id to 1,
                cleanArtistTrack.id to 1,
            ),
            artistSkipRates = mapOf(
                "skipped artist" to 0.8f,
                "good artist" to 0.05f,
            ),
        )

        val recs = engine.findSimilarTracksWithContext(
            seed = seed,
            pool = listOf(skippedArtistTrack, cleanArtistTrack),
            context = context,
            strict = true,
        )

        assertThat(recs.first()).isEqualTo(cleanArtistTrack)
    }
}

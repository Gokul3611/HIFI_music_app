package com.stash.core.data.radio

import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmSimilarTrack
import com.stash.core.data.lastfm.LastFmTopTrack
import com.stash.data.ytmusic.YTMusicApiClient
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioStationGeneratorSongTest {
    private val lastFm: LastFmApiClient = mockk()
    private val yt: YTMusicApiClient = mockk()
    private fun gen() = RadioStationGenerator(lastFm, yt)

    @Test fun `song seed blends seed-artist tracks with similar tracks, resolves via search`() = runTest {
        coEvery { lastFm.getSimilarTracks("Lil Wayne", "A Milli", any()) } returns
            Result.success(listOf(
                LastFmSimilarTrack("Drake", "Forever", 0.9f),
                LastFmSimilarTrack("T.I.", "Whatever You Like", 0.7f)))
        coEvery { lastFm.getArtistTopTracks("Lil Wayne", any()) } returns
            Result.success(listOf(
                LastFmTopTrack("Lil Wayne", "6 Foot 7 Foot", 100),
                LastFmTopTrack("Lil Wayne", "Lollipop", 90)))
        // Song-radio candidates carry no Last.fm artwork and resolve via YT Music
        // search — which also yields the song's square album cover. Most resolve
        // WITH a cover; "T.I." resolves without one to exercise the video-frame
        // fallback so blank covers never reach Now Playing/queue/notif.
        coEvery { yt.searchCanonicalMatch(any(), any()) } answers {
            val artist = firstArg<String>()
            com.stash.data.ytmusic.CanonicalMatch(
                // A distinct id per song, in the 11-character shape real ids have:
                // only those are built into a thumbnail URL.
                videoId = "v%010d".format("$artist|${secondArg<String>()}".hashCode().toLong() and 0x7fffffffL),
                thumbnailUrl = if (artist == "T.I.") null
                    else "https://lh3.googleusercontent.com/cover=w1024-h1024",
            )
        }

        val (session, batch) = gen().start(RadioSeed.Song("A Milli", "Lil Wayne"))

        assertTrue(batch.isNotEmpty())
        assertTrue(batch.all { it.youtubeId != null })
        assertTrue("has seed share", batch.any { it.artist == "Lil Wayne" })
        assertTrue("has similar tracks", batch.any { it.artist != "Lil Wayne" })
        assertTrue(session.played.isNotEmpty())
        // Every emitted track has album art, and the resolved square cover is used
        // when the search returned one (crisp, no black bars) rather than the
        // low-res video frame.
        assertTrue("all tracks have album art", batch.all { !it.albumArtUrl.isNullOrBlank() })
        assertTrue("resolved cover used", batch.any { it.albumArtUrl!!.contains("lh3.googleusercontent.com") })
    }

    /**
     * Every song-radio candidate but the seed needs a YouTube search, and the
     * first batch used to run them one after another: about a dozen searches,
     * 5-10 s before anything could play.
     */
    @Test fun `the first batch resolves its candidates concurrently`() = runTest {
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns
            Result.success((1..20).map { LastFmSimilarTrack("Artist $it", "Song $it", 0.5f) })
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())
        coEvery { yt.searchCanonicalMatch(any(), any()) } coAnswers {
            kotlinx.coroutines.delay(500) // one search's latency
            com.stash.data.ytmusic.CanonicalMatch(
                videoId = "v%010d".format("${firstArg<String>()}|${secondArg<String>()}".hashCode().toLong() and 0x7fffffffL),
                thumbnailUrl = null,
            )
        }

        val (_, batch) = gen().start(RadioSeed.Song("Seed", "Seed Artist", ytVideoId = "vSeed000001"))

        assertEquals(RadioStationGenerator.FIRST_BATCH, batch.size)
        // 11 searches back to back would take 5.5 s; in parallel a few rounds do.
        assertTrue("took ${testScheduler.currentTime} ms", testScheduler.currentTime <= 2_000)
    }

    @Test fun `prioritizes yt music upNext and related, deduplicates variants, and filters cross-script lastfm`() = runTest {
        val upNextTracks = (1..8).map { i ->
            com.stash.data.ytmusic.model.TrackSummary(
                videoId = "ytUp$i",
                title = "Tamil Song $i",
                artist = "Anirudh $i",
                album = null,
                durationSeconds = 200.0,
                thumbnailUrl = "https://lh3.googleusercontent.com/t$i=w544-h544",
            )
        } + listOf(
            // Variant of Tamil Song 1 (should be deduplicated) and unwanted slowed+reverb
            com.stash.data.ytmusic.model.TrackSummary("ytLive1", "Tamil Song 1 (Live)", "Anirudh 1", null, 210.0, null),
            com.stash.data.ytmusic.model.TrackSummary("ytSlow1", "Other Track (Slowed + Reverb)", "Anirudh 9", null, 240.0, null),
        )
        coEvery { yt.searchCanonicalVideoId("Anirudh Ravichander", "தமிழ் பாடல்") } returns "seedVid1"
        coEvery { yt.getUpNextRadio("seedVid1", any(), any()) } returns
            com.stash.data.ytmusic.model.UpNextRadioPage(upNextTracks, continuation = "CONT_1")
        coEvery { yt.getRelatedSongs("seedVid1") } returns listOf(
            com.stash.data.ytmusic.model.TrackSummary("ytRel1", "Related Tamil", "Harris Jayaraj", null, 210.0, null),
        )
        coEvery { lastFm.getSimilarTracks("Anirudh Ravichander", "தமிழ் பாடல்", any()) } returns Result.success(
            listOf(
                // Cross-script (Cyrillic) track should be filtered out when YT pool is strong
                LastFmSimilarTrack("Russian Artist", "Песня", 1.0f),
            ),
        )
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())

        val (session, batch) = gen().start(RadioSeed.Song("தமிழ் பாடல்", "Anirudh Ravichander"))

        assertTrue(batch.any { it.youtubeId == "ytUp1" })
        assertTrue(batch.none { it.youtubeId == "ytLive1" })
        assertTrue(batch.none { it.youtubeId == "ytSlow1" })
        assertTrue(batch.none { it.artist == "Russian Artist" })
        assertEquals("CONT_1", session.ytContinuation)
    }

    @Test fun `widen uses ytContinuation before falling back to lastfm neighbors`() = runTest {
        val page1 = (1..8).map { i ->
            com.stash.data.ytmusic.model.TrackSummary("p1_$i", "Track $i", "Artist $i", null, 180.0, null)
        }
        val page2 = (9..14).map { i ->
            com.stash.data.ytmusic.model.TrackSummary("p2_$i", "Track $i", "Artist $i", null, 180.0, null)
        }
        coEvery { yt.getUpNextRadio("seedVid", any(), null) } returns
            com.stash.data.ytmusic.model.UpNextRadioPage(page1, continuation = "CONT_NEXT")
        coEvery { yt.getUpNextRadio("seedVid", any(), "CONT_NEXT") } returns
            com.stash.data.ytmusic.model.UpNextRadioPage(page2, continuation = null)
        coEvery { yt.getRelatedSongs("seedVid") } returns emptyList()
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())

        val g = gen()
        val (session, first) = g.start(RadioSeed.Song("Seed", "Seed Artist", ytVideoId = "seedVid"))
        val second = g.nextBatch(session)

        assertTrue(first.isNotEmpty())
        assertTrue("second batch contains tracks from ytContinuation page 2",
            second.any { it.youtubeId?.startsWith("p2_") == true })
    }

    @Test fun `rrf consensus boosts tracks appearing in both upNext and related`() = runTest {
        val shared = com.stash.data.ytmusic.model.TrackSummary("vidShared", "Shared Hit", "Artist S", null, 200.0, null)
        val onlyUpNext = com.stash.data.ytmusic.model.TrackSummary("vidUpOnly", "UpNext Only", "Artist U", null, 200.0, null)
        val onlyRelated = com.stash.data.ytmusic.model.TrackSummary("vidRelOnly", "Related Only", "Artist R", null, 200.0, null)

        coEvery { yt.getUpNextRadio("seedVid", any(), null) } returns
            com.stash.data.ytmusic.model.UpNextRadioPage(listOf(onlyUpNext, shared), continuation = null)
        coEvery { yt.getRelatedSongs("seedVid") } returns listOf(shared, onlyRelated)
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())

        val (session, _) = gen().start(RadioSeed.Song("Seed", "Seed Artist", ytVideoId = "seedVid"))
        val sharedWeight = session.ordered.first { it.videoId == "vidShared" }.weight
        val upOnlyWeight = session.ordered.first { it.videoId == "vidUpOnly" }.weight
        assertTrue("shared weight $sharedWeight should exceed single-source $upOnlyWeight", sharedWeight > upOnlyWeight)
    }

    @Test fun `recordEarlySkip decays penalty and prunes artist after two early skips`() = runTest {
        val tracks = listOf(
            com.stash.data.ytmusic.model.TrackSummary("b1", "B Song 1", "Bad Artist", null, 180.0, null),
            com.stash.data.ytmusic.model.TrackSummary("b2", "B Song 2", "Bad Artist", null, 180.0, null),
            com.stash.data.ytmusic.model.TrackSummary("g1", "G Song 1", "Good Artist 1", null, 180.0, null),
            com.stash.data.ytmusic.model.TrackSummary("g2", "G Song 2", "Good Artist 2", null, 180.0, null),
        )
        coEvery { yt.getUpNextRadio("seedVid", any(), null) } returns
            com.stash.data.ytmusic.model.UpNextRadioPage(tracks, continuation = null)
        coEvery { yt.getRelatedSongs("seedVid") } returns emptyList()
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())

        val session = RadioSession(
            seed = RadioSeed.Song("Seed", "Seed Artist", ytVideoId = "seedVid"),
            ordered = tracks.map { RadioCandidate(it.artist, it.title, it.videoId, 1.0f) }.toMutableList(),
            played = mutableSetOf(),
        )
        session.recordEarlySkip("Bad Artist", "B Song 0", "b0")
        assertTrue("first skip keeps unemitted until 2nd skip", session.ordered.any { it.artist == "Bad Artist" })
        session.recordEarlySkip("Bad Artist", "B Song 1", "b1")
        assertTrue("second early skip prunes remaining tracks by Bad Artist",
            session.ordered.none { it.artist == "Bad Artist" })
    }

    @Test fun `initialExcludeKeys prevents re-queueing tracks played right before radio started`() = runTest {
        val page1 = listOf(
            com.stash.data.ytmusic.model.TrackSummary("alreadyPlayed", "Recent Song", "Artist A", null, 180.0, null),
            com.stash.data.ytmusic.model.TrackSummary("freshVid", "Fresh Song", "Artist B", null, 180.0, null),
        )
        coEvery { yt.getUpNextRadio("seedVid", any(), null) } returns
            com.stash.data.ytmusic.model.UpNextRadioPage(page1, continuation = null)
        coEvery { yt.getRelatedSongs("seedVid") } returns emptyList()
        coEvery { lastFm.getSimilarTracks(any(), any(), any()) } returns Result.success(emptyList())
        coEvery { lastFm.getArtistTopTracks(any(), any()) } returns Result.success(emptyList())

        val (_, batch) = gen().start(
            seed = RadioSeed.Song("Seed", "Seed Artist", ytVideoId = "seedVid"),
            initialExcludeKeys = setOf("vid:alreadyPlayed"),
        )
        assertTrue(batch.none { it.youtubeId == "alreadyPlayed" })
        assertTrue(batch.any { it.youtubeId == "freshVid" })
    }
}

package com.stash.feature.nowplaying

import android.content.Context
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.social.LikeCoordinator
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import com.stash.data.lyrics.CachedLyrics
import com.stash.data.lyrics.LyricsRepository
import com.stash.data.lyrics.source.LyricsResult
import com.stash.feature.nowplaying.ui.LyricsViewState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * When Now Playing looks lyrics up, and that it never looks the same song up (or stores it)
 * twice: the cases behind "lyrics load slowly" (owner report, 2026-10-11) and its review.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingLyricsLoadTest {

    private val dispatcher = UnconfinedTestDispatcher()

    /** Every ViewModel made here: its scope is cancelled before Main is reset (the lyrics chain runs on Default). */
    private val viewModels = mutableListOf<NowPlayingViewModel>()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() {
        viewModels.forEach { it.viewModelScope.cancel() }
        Thread.sleep(200) // let Default-dispatcher work see the cancellation before Main goes away
        Dispatchers.resetMain()
    }

    private val lrc = "[00:01.00]one\n[00:02.00]two"
    private val playerState = MutableStateFlow(PlayerState())
    private val rowsById = HashMap<Long, Flow<Track?>>()

    private val musicRepository: MusicRepository = mockk(relaxed = true) {
        every { observeTrackById(any()) } answers { rowsById[firstArg()] ?: flowOf(null) }
        every { observeTrackByYoutubeId(any()) } returns flowOf(null)
        every { getUserCreatedPlaylists() } returns flowOf(emptyList())
    }
    private val lyricsRepository: LyricsRepository = mockk(relaxed = true) {
        every { cached(any()) } returns null
    }
    private val foreground = object : AppForeground { override val foreground = flowOf(true) }

    private fun newViewModel(
        appForeground: AppForeground = AppForeground.Never,
        repository: LyricsRepository = lyricsRepository,
    ) = NowPlayingViewModel(
        playerRepository = mockk<PlayerRepository>(relaxed = true) {
            every { this@mockk.playerState } returns this@NowPlayingLyricsLoadTest.playerState
            every { currentPosition } returns MutableStateFlow(0L)
        },
        musicRepository = musicRepository,
        likeCoordinator = mockk<LikeCoordinator>(relaxed = true) {
            every { mirrorFailures } returns MutableSharedFlow()
        },
        losslessUpgrader = mockk(relaxed = true),
        lyricsRepository = repository,
        lyricsPreference = mockk(relaxed = true),
        nowPlayingPreference = mockk(relaxed = true),
        lyricsSidecarWriter = mockk(relaxed = true),
        appContext = mockk<Context>(relaxed = true),
        sleepTimerController = mockk(relaxed = true),
        ytMusicApiClient = mockk(relaxed = true),
        appForeground = appForeground,
    ).also { viewModels += it }

    private val hit = LyricsResult("lrclib", "one two", lrc, false, null, "1")

    /** Past the prefetch's dwell (virtual time: the ViewModel's Main is the test dispatcher). */
    private val pastDwell = 2_000L

    // ── opening lyrics ───────────────────────────────────────────────────────────────────────

    @Test fun `a stream under a negative transient id is looked up at once`() = runTest(dispatcher) {
        // Radio and queue streams play as videoId.hashCode() until a listen persists them.
        val stream = Track(id = -609_880_768L, title = "wokeuplikethis*", artist = "Playboi Carti", youtubeId = "zHXwcFLKrhE")
        coEvery { lyricsRepository.resolveTransient(any(), any()) } returns hit
        playerState.value = PlayerState(currentTrack = stream)
        val vm = newViewModel()

        vm.lyricsViewState.test {
            var state = awaitItem()
            while (state !is LyricsViewState.Synced) state = awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 1) { lyricsRepository.resolveTransient(any(), any()) }
        coVerify(exactly = 0) { lyricsRepository.resolveAndStore(any(), any(), any()) }
    }

    @Test fun `a lookup already in memory shows without a Loading frame`() = runTest(dispatcher) {
        val stream = Track(id = 0L, title = "POP", artist = "Lil Uzi Vert", youtubeId = "J7JXgKfBqzM")
        every { lyricsRepository.cached(any()) } returns CachedLyrics(hit)
        playerState.value = PlayerState(currentTrack = stream)
        val vm = newViewModel()

        vm.lyricsViewState.test {
            val first = awaitItem()
            val shown = if (first is LyricsViewState.Synced) first else awaitItem()
            assertTrue(shown is LyricsViewState.Synced)
            cancelAndIgnoreRemainingEvents()
        }
        coVerify(exactly = 0) { lyricsRepository.resolveTransient(any(), any()) }
    }

    // ── the prefetch ─────────────────────────────────────────────────────────────────────────

    @Test fun `in the foreground the playing track is prefetched after the dwell, before Now Playing opens`() = runTest(dispatcher) {
        val stream = Track(id = 0L, title = "POP", artist = "Lil Uzi Vert", youtubeId = "J7JXgKfBqzM")
        playerState.value = PlayerState(currentTrack = stream)
        newViewModel(appForeground = foreground)
        verify(exactly = 0) { lyricsRepository.prefetch(isNull(inverse = true), any()) } // still dwelling
        advanceTimeBy(pastDwell)
        verify(exactly = 1) { lyricsRepository.prefetch(match { it.youtubeVideoId == "J7JXgKfBqzM" }, false) }
    }

    @Test fun `skipping through songs within the dwell prefetches only the one played`() = runTest(dispatcher) {
        newViewModel(appForeground = foreground)
        for ((i, yt) in listOf("a1", "b2", "c3").withIndex()) {
            playerState.value = PlayerState(currentTrack = Track(id = 0L, title = "Song $i", artist = "Artist", youtubeId = yt))
            advanceTimeBy(500) // a skip every half second
        }
        advanceTimeBy(pastDwell)
        verify(exactly = 1) { lyricsRepository.prefetch(isNull(inverse = true), any()) }
        verify(exactly = 1) { lyricsRepository.prefetch(match { it.youtubeVideoId == "c3" }, false) }
    }

    @Test fun `in the background nothing is prefetched`() = runTest(dispatcher) {
        val stream = Track(id = 0L, title = "POP", artist = "Lil Uzi Vert", youtubeId = "J7JXgKfBqzM")
        playerState.value = PlayerState(currentTrack = stream)
        newViewModel(appForeground = object : AppForeground { override val foreground = flowOf(false) })
        advanceTimeBy(pastDwell)
        verify(exactly = 0) { lyricsRepository.prefetch(isNull(inverse = true), any()) }
    }

    @Test fun `a library track already stamped is not prefetched`() = runTest(dispatcher) {
        val track = Track(id = 42L, title = "Nights", artist = "Frank Ocean", lyricsFetchedAt = 1L)
        rowsById[42L] = flowOf(track)
        playerState.value = PlayerState(currentTrack = track)
        newViewModel(appForeground = foreground)
        advanceTimeBy(pastDwell)
        verify(exactly = 0) { lyricsRepository.prefetch(isNull(inverse = true), any()) }
    }

    @Test fun `a library track is never looked up as a stream while Room is still answering`() = runTest(dispatcher) {
        // Room answers a moment after the player moves on; until then the track's kind is unknown.
        val row = MutableSharedFlow<Track?>()
        rowsById[42L] = row
        val track = Track(id = 42L, title = "Attention", artist = "Ataxia", youtubeId = "WH2oeGIx39M", lyricsFetchedAt = null)
        playerState.value = PlayerState(currentTrack = track)
        newViewModel(appForeground = foreground)
        advanceTimeBy(pastDwell)
        verify(exactly = 0) { lyricsRepository.prefetch(isNull(inverse = true), any()) }
        row.emit(track) // stored, not yet stamped: a library prefetch, never a stream one
        advanceTimeBy(pastDwell)
        verify(exactly = 0) { lyricsRepository.prefetch(isNull(inverse = true), false) }
        verify(exactly = 1) { lyricsRepository.prefetch(match { it.trackId == 42L }, true) }
    }

    // ── re-review ────────────────────────────────────────────────────────────────────────────

    @Test fun `a new ViewModel's first empty emission doesn't revoke the other's request`() = runTest(dispatcher) {
        val stream = Track(id = 0L, title = "POP", artist = "Lil Uzi Vert", youtubeId = "J7JXgKfBqzM")
        playerState.value = PlayerState(currentTrack = stream)
        newViewModel(appForeground = foreground) // the mini player's
        advanceTimeBy(500)
        newViewModel(appForeground = foreground) // Now Playing opens mid-dwell
        advanceTimeBy(pastDwell)
        verify(exactly = 0) { lyricsRepository.prefetch(null, any()) }
        verify(atLeast = 1) { lyricsRepository.prefetch(match { it.youtubeVideoId == "J7JXgKfBqzM" }, false) }
    }
}

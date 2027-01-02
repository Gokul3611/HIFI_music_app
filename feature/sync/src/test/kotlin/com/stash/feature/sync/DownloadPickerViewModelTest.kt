package com.stash.feature.sync

import com.stash.core.auth.TokenManager
import com.stash.core.auth.soundcloud.SoundCloudSession
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.share.SharedMixRepository
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadPickerViewModelTest {

    private val playlistDao: PlaylistDao = mockk(relaxed = true)
    private val musicRepository: MusicRepository = mockk(relaxed = true)
    private val sharedMixRepository: SharedMixRepository = mockk(relaxed = true)
    private val streamingPreference: StreamingPreference = mockk(relaxed = true)
    private val tokenManager: TokenManager = mockk(relaxed = true)

    private val spotifyFlow = MutableStateFlow<List<PlaylistEntity>>(emptyList())
    private val youtubeFlow = MutableStateFlow<List<PlaylistEntity>>(emptyList())
    private val soundCloudFlow = MutableStateFlow<List<PlaylistEntity>>(emptyList())
    private val visibleFlow = MutableStateFlow<List<PlaylistEntity>>(emptyList())
    private val followedFlow = MutableStateFlow<List<Long>>(emptyList())
    private val streamingFlow = MutableStateFlow(false)
    private val soundCloudSession = MutableStateFlow<SoundCloudSession?>(null)

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { playlistDao.getSpotifyPlaylistsForPreferences() } returns spotifyFlow
        every { playlistDao.getYouTubePlaylistsForPreferences() } returns youtubeFlow
        every { playlistDao.getBySource(MusicSource.SOUNDCLOUD) } returns soundCloudFlow
        every { playlistDao.getAllVisible(includeStreamable = true) } returns visibleFlow
        every { sharedMixRepository.observeActiveFollowedIds() } returns followedFlow
        every { streamingPreference.enabled } returns streamingFlow
        coEvery { streamingPreference.current() } answers { streamingFlow.value }
        every { tokenManager.soundCloudSession } returns soundCloudSession
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun newVm() = DownloadPickerViewModel(
        playlistDao = playlistDao,
        musicRepository = musicRepository,
        sharedMixRepository = sharedMixRepository,
        streamingPreference = streamingPreference,
        tokenManager = tokenManager,
    )

    @Test fun `classifies tabs filters hidden and deduplicates across sources`() = runTest {
        val custom = PlaylistEntity(id = 1, name = "Roadtrip", source = MusicSource.SPOTIFY, sourceId = "sp1", type = PlaylistType.CUSTOM)
        val album = PlaylistEntity(id = 2, name = "OK Computer", source = MusicSource.SPOTIFY, sourceId = "album:spotify:abc", type = PlaylistType.CUSTOM)
        val dailyMix = PlaylistEntity(id = 3, name = "Daily Mix 1", source = MusicSource.YOUTUBE, sourceId = "VLRD1", type = PlaylistType.DAILY_MIX)
        val liked = PlaylistEntity(id = 4, name = "Liked Songs", source = MusicSource.SPOTIFY, sourceId = "spotify_liked_songs", type = PlaylistType.LIKED_SONGS)
        val downloadsMix = PlaylistEntity(id = 5, name = "Your Downloads", source = MusicSource.BOTH, sourceId = "stash_downloads_mix", type = PlaylistType.DOWNLOADS_MIX)
        val hidden = PlaylistEntity(id = 6, name = "Hidden", source = MusicSource.SPOTIFY, sourceId = "sp2", type = PlaylistType.CUSTOM, userHidden = true)
        val scMine = PlaylistEntity(id = 7, name = "SC Mine", source = MusicSource.SOUNDCLOUD, sourceId = "soundcloud_playlist_u1_99", type = PlaylistType.CUSTOM)
        val scOther = PlaylistEntity(id = 8, name = "SC Other", source = MusicSource.SOUNDCLOUD, sourceId = "soundcloud_playlist_u2_99", type = PlaylistType.CUSTOM)

        spotifyFlow.value = listOf(custom, album, liked, hidden)
        youtubeFlow.value = listOf(dailyMix)
        soundCloudFlow.value = listOf(scMine, scOther)
        visibleFlow.value = listOf(custom, downloadsMix)
        soundCloudSession.value = mockk<SoundCloudSession>(relaxed = true) { every { userId } returns "u1" }

        val state = newVm().uiState.first { !it.isLoading }

        assertEquals(listOf(1L, 7L), state.allItems.filter { it.type == PlaylistType.CUSTOM && !it.isSavedAlbum }.map { it.id })
        assertEquals(1, state.countFor(DownloadPickerTab.ALBUMS))
        assertEquals(1, state.countFor(DownloadPickerTab.MIXES))
        assertEquals(1, state.countFor(DownloadPickerTab.LIKED))
        assertEquals(2, state.countFor(DownloadPickerTab.PLAYLISTS))
    }

    @Test fun `isAutoDownloadPlaylist applies exact rules per type and mode`() {
        assertFalse(isAutoDownloadPlaylist(PlaylistType.STASH_MIX, syncEnabled = true, keepOffline = false, isFollowedMix = false, streamingMode = false))
        assertTrue(isAutoDownloadPlaylist(PlaylistType.STASH_MIX, syncEnabled = false, keepOffline = true, isFollowedMix = false, streamingMode = true))
        assertTrue(isAutoDownloadPlaylist(PlaylistType.CUSTOM, syncEnabled = true, keepOffline = false, isFollowedMix = true, streamingMode = true))
        assertFalse(isAutoDownloadPlaylist(PlaylistType.CUSTOM, syncEnabled = true, keepOffline = false, isFollowedMix = false, streamingMode = true))
        assertTrue(isAutoDownloadPlaylist(PlaylistType.CUSTOM, syncEnabled = true, keepOffline = false, isFollowedMix = false, streamingMode = false))
    }

    @Test fun `downloadSelected defaults to one-time queueDownloads with skipDismissed true`() = runTest {
        val p1 = PlaylistEntity(id = 1, name = "Roadtrip", source = MusicSource.SPOTIFY, sourceId = "sp1", type = PlaylistType.CUSTOM, trackCount = 3)
        spotifyFlow.value = listOf(p1)
        coEvery { playlistDao.getActiveTrackIdsForPlaylists(listOf(1L)) } returns listOf(10L, 11L, 12L)
        coEvery { musicRepository.queueDownloads(listOf(10L, 11L, 12L), skipDismissed = true) } returns 2

        val vm = newVm()
        vm.uiState.first { !it.isLoading }
        vm.toggleSelection(1L)
        vm.downloadSelected()

        val state = vm.uiState.value
        assertEquals("Queued 2 songs for download.", state.message)
        assertTrue(state.selectedIds.isEmpty())
        coVerify(exactly = 0) { musicRepository.keepPlaylistsOffline(any()) }
        coVerify(exactly = 0) { sharedMixRepository.setDownload(any(), any()) }
    }

    @Test fun `downloadSelected with keepUpdated splits stash mix followed mix and regular playlists`() = runTest {
        val stashMix = PlaylistEntity(id = 1, name = "Stash Mix", source = MusicSource.BOTH, sourceId = "mix_1", type = PlaylistType.STASH_MIX)
        val followed = PlaylistEntity(id = 2, name = "Friend Mix", source = MusicSource.BOTH, sourceId = "share:abc", type = PlaylistType.CUSTOM)
        val regular = PlaylistEntity(id = 3, name = "Gym", source = MusicSource.SPOTIFY, sourceId = "sp3", type = PlaylistType.CUSTOM)
        spotifyFlow.value = listOf(regular)
        visibleFlow.value = listOf(stashMix, followed)
        followedFlow.value = listOf(2L)
        streamingFlow.value = false

        coEvery { playlistDao.getActiveTrackIdsForPlaylists(listOf(1L)) } returns listOf(100L)
        coEvery { musicRepository.queueDownloads(listOf(100L), skipDismissed = true) } returns 1
        coEvery { sharedMixRepository.setDownload(2L, true) } returns 2
        coEvery { musicRepository.keepPlaylistsOffline(listOf(3L)) } returns 3

        val vm = newVm()
        vm.uiState.first { !it.isLoading }
        vm.toggleSelection(1L)
        vm.toggleSelection(2L)
        vm.toggleSelection(3L)
        vm.setKeepUpdated(true)
        vm.downloadSelected()

        assertEquals("Queued 6 songs for download.", vm.uiState.value.message)
        coVerify(exactly = 1) { playlistDao.setSyncEnabledAndPin(3L, enabled = true, now = any()) }
        coVerify(exactly = 1) { musicRepository.keepPlaylistsOffline(listOf(3L)) }
        coVerify(exactly = 1) { sharedMixRepository.setDownload(2L, true) }
        coVerify(exactly = 1) { musicRepository.queueDownloads(listOf(100L), skipDismissed = true) }
    }

    @Test fun `stopAutoDownload routes followed mixes to sharedMixRepository and others to musicRepository`() = runTest {
        val followed = PlaylistEntity(id = 2, name = "Friend Mix", source = MusicSource.BOTH, sourceId = "share:abc", type = PlaylistType.CUSTOM, syncEnabled = true)
        val regular = PlaylistEntity(id = 3, name = "Gym", source = MusicSource.SPOTIFY, sourceId = "sp3", type = PlaylistType.CUSTOM, keepOffline = true)
        visibleFlow.value = listOf(followed, regular)
        followedFlow.value = listOf(2L)

        val vm = newVm()
        val state = vm.uiState.first { !it.isLoading }
        val followedItem = state.allItems.first { it.id == 2L }
        val regularItem = state.allItems.first { it.id == 3L }

        vm.stopAutoDownload(followedItem)
        vm.stopAutoDownload(regularItem)

        coVerify(exactly = 1) { sharedMixRepository.setDownload(2L, false) }
        coVerify(exactly = 1) { musicRepository.setPlaylistDownload(3L, false) }
    }
}

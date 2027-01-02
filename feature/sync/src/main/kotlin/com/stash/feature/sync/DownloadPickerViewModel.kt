package com.stash.feature.sync

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.auth.TokenManager
import com.stash.core.data.album.SavedAlbums
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.share.SharedMixRepository
import com.stash.core.data.sync.SoundCloudPlaylistIds
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class DownloadPickerTab { PLAYLISTS, ALBUMS, MIXES, LIKED }

data class DownloadPickerItem(
    val id: Long,
    val name: String,
    val source: MusicSource,
    val type: PlaylistType,
    val isSavedAlbum: Boolean,
    val isFollowedMix: Boolean,
    val trackCount: Int,
    val artUrl: String?,
    val isAutoDownload: Boolean,
)

data class DownloadPickerUiState(
    val isLoading: Boolean = true,
    val selectedTab: DownloadPickerTab = DownloadPickerTab.PLAYLISTS,
    val searchQuery: String = "",
    val allItems: List<DownloadPickerItem> = emptyList(),
    val selectedIds: Set<Long> = emptySet(),
    val keepUpdated: Boolean = false,
    val isSubmitting: Boolean = false,
    val message: String? = null,
) {
    val tabItems: List<DownloadPickerItem>
        get() = allItems.filter { it.belongsTo(selectedTab) }

    val visibleItems: List<DownloadPickerItem>
        get() {
            val query = searchQuery.trim()
            val items = tabItems
            return if (query.isEmpty()) items else items.filter { it.name.contains(query, ignoreCase = true) }
        }

    val allVisibleSelected: Boolean
        get() {
            val visible = visibleItems
            return visible.isNotEmpty() && visible.all { it.id in selectedIds }
        }

    val selectedTrackEstimate: Int
        get() = allItems.filter { it.id in selectedIds }.sumOf { it.trackCount }

    fun countFor(tab: DownloadPickerTab): Int = allItems.count { it.belongsTo(tab) }
}

private fun DownloadPickerItem.belongsTo(tab: DownloadPickerTab): Boolean = when (tab) {
    DownloadPickerTab.PLAYLISTS -> type == PlaylistType.CUSTOM && !isSavedAlbum
    DownloadPickerTab.ALBUMS -> isSavedAlbum
    DownloadPickerTab.MIXES -> type == PlaylistType.DAILY_MIX || type == PlaylistType.STASH_MIX
    DownloadPickerTab.LIKED -> type == PlaylistType.LIKED_SONGS || type == PlaylistType.STASH_LIKED
}

/**
 * Exact "Auto on sync" rule matching Download-mode sync and playlist Download switches:
 * - STASH_MIX: only keepOffline counts (never syncEnabled).
 * - Active followed shared mix: syncEnabled || keepOffline in either mode.
 * - All other types: keepOffline || (!streamingMode && syncEnabled).
 */
internal fun isAutoDownloadPlaylist(
    type: PlaylistType,
    syncEnabled: Boolean,
    keepOffline: Boolean,
    isFollowedMix: Boolean,
    streamingMode: Boolean,
): Boolean = when {
    type == PlaylistType.STASH_MIX -> keepOffline
    isFollowedMix -> syncEnabled || keepOffline
    else -> keepOffline || (!streamingMode && syncEnabled)
}

@HiltViewModel
class DownloadPickerViewModel @Inject constructor(
    private val playlistDao: PlaylistDao,
    private val musicRepository: MusicRepository,
    private val sharedMixRepository: SharedMixRepository,
    private val streamingPreference: StreamingPreference,
    tokenManager: TokenManager,
    @param:ApplicationContext private val context: Context? = null,
) : ViewModel() {

    private val selectedTab = MutableStateFlow(DownloadPickerTab.PLAYLISTS)
    private val searchQuery = MutableStateFlow("")
    private val selectedIds = MutableStateFlow<Set<Long>>(emptySet())
    private val keepUpdated = MutableStateFlow(false)
    private val isSubmitting = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)

    private val soundCloudPlaylists = combine(
        tokenManager.soundCloudSession.catch { emit(null) },
        playlistDao.getBySource(MusicSource.SOUNDCLOUD).catch { emit(emptyList()) },
    ) { session, entities ->
        if (session == null) {
            emptyList()
        } else {
            entities.filter { it.isActive && SoundCloudPlaylistIds.belongsTo(it.sourceId, session.userId) }
        }
    }

    private val combinedPlaylists = combine(
        playlistDao.getSpotifyPlaylistsForPreferences().catch { emit(emptyList()) },
        playlistDao.getYouTubePlaylistsForPreferences().catch { emit(emptyList()) },
        soundCloudPlaylists,
        playlistDao.getAllVisible(includeStreamable = true).catch { emit(emptyList()) },
    ) { spotify, youtube, soundCloud, visible ->
        buildMap<Long, PlaylistEntity> {
            (spotify + youtube + soundCloud + visible).forEach { entity ->
                if (!entity.userHidden && entity.isActive && entity.type != PlaylistType.DOWNLOADS_MIX) {
                    putIfAbsent(entity.id, entity)
                }
            }
        }.values.sortedBy { it.name.lowercase() }
    }

    private val pickerItems = combine(
        combinedPlaylists,
        sharedMixRepository.observeActiveFollowedIds().catch { emit(emptyList()) },
        streamingPreference.enabled.catch { emit(false) }.distinctUntilChanged(),
    ) { playlists, followedIds, streamingMode ->
        val followedSet = followedIds.toSet()
        playlists.map { entity ->
            val isFollowed = entity.id in followedSet
            DownloadPickerItem(
                id = entity.id,
                name = entity.name,
                source = entity.source,
                type = entity.type,
                isSavedAlbum = SavedAlbums.isSavedAlbum(entity.type, entity.source, entity.sourceId),
                isFollowedMix = isFollowed,
                trackCount = entity.trackCount,
                artUrl = entity.artUrl,
                isAutoDownload = isAutoDownloadPlaylist(
                    type = entity.type,
                    syncEnabled = entity.syncEnabled,
                    keepOffline = entity.keepOffline,
                    isFollowedMix = isFollowed,
                    streamingMode = streamingMode,
                ),
            )
        }
    }

    private val controls = combine(
        selectedTab,
        searchQuery,
        selectedIds,
        keepUpdated,
        combine(isSubmitting, message) { sub, msg -> sub to msg },
    ) { tab, query, ids, keep, (sub, msg) ->
        Controls(tab, query, ids, keep, sub, msg)
    }

    val uiState: StateFlow<DownloadPickerUiState> = combine(pickerItems, controls) { items, c ->
        val validIds = items.mapTo(mutableSetOf()) { it.id }
        DownloadPickerUiState(
            isLoading = false,
            selectedTab = c.tab,
            searchQuery = c.query,
            allItems = items,
            selectedIds = c.selectedIds.intersect(validIds),
            keepUpdated = c.keepUpdated,
            isSubmitting = c.isSubmitting,
            message = c.message,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DownloadPickerUiState(),
    )

    fun selectTab(tab: DownloadPickerTab) {
        selectedTab.value = tab
    }

    fun onSearchQueryChanged(query: String) {
        searchQuery.value = query
    }

    fun toggleSelection(id: Long) {
        val current = selectedIds.value
        selectedIds.value = if (id in current) current - id else current + id
    }

    fun toggleSelectAllVisible() {
        val visibleIds = uiState.value.visibleItems.map { it.id }
        if (visibleIds.isEmpty()) return
        val current = selectedIds.value
        selectedIds.value = if (visibleIds.all { it in current }) {
            current - visibleIds.toSet()
        } else {
            current + visibleIds.toSet()
        }
    }

    fun setKeepUpdated(enabled: Boolean) {
        keepUpdated.value = enabled
    }

    fun stopAutoDownload(item: DownloadPickerItem) = viewModelScope.launch {
        if (item.isFollowedMix) {
            sharedMixRepository.setDownload(item.id, false)
        } else {
            musicRepository.setPlaylistDownload(item.id, false)
        }
        message.value = context?.getString(R.string.download_picker_msg_stopped_auto, item.name)
            ?: "Stopped auto-downloading ${item.name}."
    }

    fun downloadSelected() = viewModelScope.launch {
        val state = uiState.value
        val chosen = state.allItems.filter { it.id in state.selectedIds }
        if (chosen.isEmpty() || isSubmitting.value) return@launch

        isSubmitting.value = true
        try {
            val queued = if (!state.keepUpdated) {
                val trackIds = playlistDao.getActiveTrackIdsForPlaylists(chosen.map { it.id })
                musicRepository.queueDownloads(trackIds, skipDismissed = true)
            } else {
                val stashMixIds = chosen.filter { it.type == PlaylistType.STASH_MIX }.map { it.id }
                val followedIds = chosen.filter { it.type != PlaylistType.STASH_MIX && it.isFollowedMix }.map { it.id }
                val keepOfflineIds = chosen.filter { it.type != PlaylistType.STASH_MIX && !it.isFollowedMix }.map { it.id }

                var totalQueued = 0
                if (stashMixIds.isNotEmpty()) {
                    val trackIds = playlistDao.getActiveTrackIdsForPlaylists(stashMixIds)
                    totalQueued += musicRepository.queueDownloads(trackIds, skipDismissed = true)
                }
                for (id in followedIds) {
                    totalQueued += sharedMixRepository.setDownload(id, true)
                }
                if (keepOfflineIds.isNotEmpty()) {
                    if (!streamingPreference.current()) {
                        val now = System.currentTimeMillis()
                        keepOfflineIds.forEach { id -> playlistDao.setSyncEnabledAndPin(id, enabled = true, now = now) }
                    }
                    totalQueued += musicRepository.keepPlaylistsOffline(keepOfflineIds)
                }
                totalQueued
            }

            selectedIds.value = emptySet()
            message.value = if (queued > 0) {
                context?.resources?.getQuantityString(R.plurals.download_picker_msg_queued, queued, queued)
                    ?: "Queued $queued ${if (queued == 1) "song" else "songs"} for download."
            } else {
                context?.getString(R.string.download_picker_already_queued)
                    ?: "Already on your phone or queued."
            }
        } finally {
            isSubmitting.value = false
        }
    }

    fun dismissMessage() {
        message.value = null
    }

    private data class Controls(
        val tab: DownloadPickerTab,
        val query: String,
        val selectedIds: Set<Long>,
        val keepUpdated: Boolean,
        val isSubmitting: Boolean,
        val message: String?,
    )
}

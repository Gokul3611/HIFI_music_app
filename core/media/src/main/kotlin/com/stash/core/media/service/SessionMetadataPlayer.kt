package com.stash.core.media.service

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.util.IdentityHashMap

/**
 * Strips NUL padding (common in malformed ID3 frames) and returns `null` when
 * the resulting string is blank.
 */
internal fun cleanMediaText(value: CharSequence?): CharSequence? {
    if (value == null) return null
    val raw = value.toString()
    val cleaned = if ('\u0000' in raw) raw.replace("\u0000", "") else raw
    return cleaned.takeIf { it.isNotBlank() }
}

/**
 * Guarantees a non-blank `title`, `displayTitle`, and `artist` on [base] by
 * falling back to [currentItem]'s `mediaMetadata` (and ultimately the URI's
 * filename) whenever embedded file/stream tags overwrite `player.mediaMetadata`
 * with empty, whitespace, or NUL-padded values.
 */
internal fun resolveSafeMediaMetadata(base: MediaMetadata, currentItem: MediaItem?): MediaMetadata {
    val itemMeta = currentItem?.mediaMetadata
    val safeTitle = cleanMediaText(base.title)
        ?: cleanMediaText(base.displayTitle)
        ?: cleanMediaText(itemMeta?.title)
        ?: cleanMediaText(itemMeta?.displayTitle)
        ?: cleanMediaText(currentItem?.localConfiguration?.uri?.lastPathSegment)
    val safeDisplayTitle = cleanMediaText(base.displayTitle) ?: safeTitle
    val safeArtist = cleanMediaText(base.artist) ?: cleanMediaText(itemMeta?.artist)

    if (base.title == safeTitle && base.displayTitle == safeDisplayTitle && base.artist == safeArtist) {
        return base
    }
    return base.buildUpon().apply {
        if (safeTitle != null) setTitle(safeTitle)
        if (safeDisplayTitle != null) setDisplayTitle(safeDisplayTitle)
        if (safeArtist != null) setArtist(safeArtist)
    }.build()
}

/**
 * Wraps the active [Player] handed to `MediaLibrarySession` so Android's
 * platform `MediaSession` (and thus the lockscreen media widget, Bluetooth AVRCP,
 * and notification provider) never receives a blank title from corrupt or empty
 * embedded container tags.
 */
@OptIn(UnstableApi::class)
internal class SessionMetadataPlayer(delegate: Player) : ForwardingPlayer(delegate) {

    private val listenerWrappers = IdentityHashMap<Player.Listener, Player.Listener>()

    override fun getMediaMetadata(): MediaMetadata =
        resolveSafeMediaMetadata(super.getMediaMetadata(), currentMediaItem)

    override fun addListener(listener: Player.Listener) {
        val wrapper = synchronized(listenerWrappers) {
            listenerWrappers.getOrPut(listener) {
                object : Player.Listener by listener {
                    override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                        listener.onMediaMetadataChanged(
                            resolveSafeMediaMetadata(mediaMetadata, currentMediaItem),
                        )
                    }
                }
            }
        }
        super.addListener(wrapper)
    }

    override fun removeListener(listener: Player.Listener) {
        val wrapper = synchronized(listenerWrappers) { listenerWrappers.remove(listener) }
        super.removeListener(wrapper ?: listener)
    }
}

package com.stash.core.media.service

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata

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

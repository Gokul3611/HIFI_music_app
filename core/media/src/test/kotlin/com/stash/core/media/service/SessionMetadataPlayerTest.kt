package com.stash.core.media.service

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionMetadataPlayerTest {

    @Test
    fun `blank or nul-padded player metadata falls back to current item title`() {
        val item = MediaItem.Builder()
            .setUri("file:///music/track.flac")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle("Let Down")
                    .setArtist("Radiohead")
                    .build(),
            )
            .build()

        val corrupted = MediaMetadata.Builder()
            .setTitle("\u0000   \u0000")
            .setDisplayTitle("")
            .setArtist("   ")
            .build()

        val resolved = resolveSafeMediaMetadata(corrupted, item)
        assertThat(resolved.title?.toString()).isEqualTo("Let Down")
        assertThat(resolved.displayTitle?.toString()).isEqualTo("Let Down")
        assertThat(resolved.artist?.toString()).isEqualTo("Radiohead")
    }

    @Test
    fun `falls back to filename when both player and item metadata have blank titles`() {
        val item = MediaItem.Builder()
            .setUri("file:///music/Nude.flac")
            .setMediaMetadata(MediaMetadata.EMPTY)
            .build()

        val resolved = resolveSafeMediaMetadata(MediaMetadata.EMPTY, item)
        assertThat(resolved.title?.toString()).isEqualTo("Nude.flac")
        assertThat(resolved.displayTitle?.toString()).isEqualTo("Nude.flac")
    }

    @Test
    fun `valid metadata is returned unchanged`() {
        val valid = MediaMetadata.Builder()
            .setTitle("Weird Fishes")
            .setDisplayTitle("Weird Fishes")
            .setArtist("Radiohead")
            .build()

        val resolved = resolveSafeMediaMetadata(valid, null)
        assertThat(resolved).isSameInstanceAs(valid)
    }
}

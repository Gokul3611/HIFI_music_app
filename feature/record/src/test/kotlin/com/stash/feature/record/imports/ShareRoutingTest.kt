package com.stash.feature.record.imports

import android.net.Uri
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Routing classification ([ShareClassifier], [RecordIntake]): audio is audio, an export's types are its, a type that says nothing
 * leaves it to the name, and unreadable files are excluded.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ShareRoutingTest {
    private val zip = Uri.parse("content://com.android.providers.downloads.documents/document/1")
    private val flac = Uri.parse("content://com.example.cloud/files/live-take.flac")

    @Test fun `the one rule - audio is audio, an export's types are its, a type that says nothing leaves it to the name`() {
        assertThat(RecordIntake.kindOf("audio/flac")).isEqualTo(RecordIntake.Kind.OTHER)
        assertThat(RecordIntake.kindOf("application/zip")).isEqualTo(RecordIntake.Kind.EXPORT)
        assertThat(RecordIntake.kindOf("application/x-zip-compressed")).isEqualTo(RecordIntake.Kind.EXPORT)
        assertThat(RecordIntake.kindOf("application/json; charset=utf-8")).isEqualTo(RecordIntake.Kind.EXPORT)
        for (t in listOf(null, "", "application/octet-stream", "*/*", "application/*", "application/x-zip", "binary/octet-stream")) {
            assertThat(RecordIntake.kindOf(t)).isEqualTo(RecordIntake.Kind.BY_NAME)
        }
        assertThat(RecordIntake.kindOf("image/png")).isEqualTo(RecordIntake.Kind.OTHER)
        assertThat(RecordIntake.kindOf("application/pdf")).isEqualTo(RecordIntake.Kind.OTHER)
        assertThat(RecordIntake.isExportName("my_spotify_data.ZIP")).isTrue()
        assertThat(RecordIntake.isExportName("StreamingHistory_music_0.json")).isTrue()
        assertThat(RecordIntake.isExportName("live-take.flac")).isFalse()
        assertThat(RecordIntake.isExportName(null)).isFalse()
    }

    @Test
    fun `an octet-stream zip goes to the import and an octet-stream FLAC to the library, by their names`() = runTest {
        val gmailZip = Uri.parse("content://com.google.android.gm.sapi/attachment/42")
        val names = mapOf(gmailZip to "my_spotify_data.zip", flac to "live-take.flac")
        val c = ShareClassifier(typeOf = { "application/octet-stream" }, nameOf = { names[it] }, canRead = { true }, io = Dispatchers.IO)

        val split = c.split(listOf(gmailZip, flac), "*/*")

        assertThat(split.exports).containsExactly(gmailZip)
        assertThat(split.others).containsExactly(flac)
    }

    @Test
    fun `a file this app can't read is in neither half`() = runTest {
        val contacts = Uri.parse("content://com.android.contacts/contacts/1")
        val c = ShareClassifier(typeOf = { "application/zip" }, nameOf = { null }, canRead = { it != contacts }, io = Dispatchers.IO)
        assertThat(c.split(listOf(zip, contacts), "*/*")).isEqualTo(ShareSplit(exports = listOf(zip), others = emptyList()))
    }
}

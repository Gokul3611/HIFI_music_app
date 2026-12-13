package com.stash.data.download.files

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.LibraryLayout
import com.stash.core.data.prefs.StoragePreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Importing a file from the device makes a NEW track, so it must never take
 * the place of a library file that is already there or of a path another
 * track records. Found on a Pixel 6: sharing "Roberta Flack - Killing Me
 * Softly With His Song" wrote over the downloaded copy at the same name, and
 * both rows pointed at the one file, so deleting either broke the other.
 *
 * Runs the real [LocalImportCoordinator] over the real [FileOrganizer], once
 * per storage mode: internal storage (plain files) and a SAF tree (an
 * in-memory one whose document URIs follow ExternalStorageProvider's
 * path-based shape, as the real one's do).
 */
class LocalImportCoordinatorTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val storagePreference = mockk<StoragePreference>()
    private val trackDao = mockk<TrackDao>(relaxed = true)
    private val musicRepository = mockk<MusicRepository>(relaxed = true)
    private val inserted = slot<Track>()
    private val source = mockk<Uri>()
    private lateinit var musicDir: File
    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        val filesDir = tmp.newFolder("files")
        musicDir = File(filesDir, "music")
        every { context.filesDir } returns filesDir
        cacheDir = tmp.newFolder("cache")
        every { context.cacheDir } returns cacheDir
        every { context.contentResolver } returns resolver
        every { context.packageName } returns "com.stash.app"
        sharedFromAnotherApp(source, id = 1)
        every { resolver.getType(source) } returns null
        every { resolver.openInputStream(source) } answers { ByteArrayInputStream(IMPORTED) }
        every { storagePreference.libraryLayout } returns flowOf(LibraryLayout.ARTIST_ALBUM)
        coEvery { trackDao.countOtherTracksWithFilePath(any(), any()) } returns 0
        coEvery { musicRepository.insertTrack(capture(inserted)) } returns 2L

        // No tags (the retriever is a stub here), so the import names the
        // track from the shared file's name, as it does for an untagged file.
        mockkStatic(DocumentFile::class)
        val shared = mockk<DocumentFile> { every { name } returns "Roberta Flack - Killing Me Softly With His Song.flac" }
        every { DocumentFile.fromSingleUri(any(), source) } returns shared
    }

    @After
    fun tearDown() {
        unmockkStatic(DocumentFile::class)
    }

    // ── Internal storage ────────────────────────────────────────────────

    private val canonicalFile: File
        get() = File(musicDir, "roberta-flack/singles/killing-me-softly-with-his-song.flac")

    @Test
    fun `an import never writes over a downloaded file at its name`() {
        every { storagePreference.externalTreeUri } returns flowOf(null)
        canonicalFile.parentFile!!.mkdirs()
        canonicalFile.writeBytes(DOWNLOADED)
        coEvery { trackDao.countOtherTracksWithFilePath(canonicalFile.absolutePath, any()) } returns 1

        importOne()

        assertThat(canonicalFile.readBytes()).isEqualTo(DOWNLOADED)
        val importedPath = inserted.captured.filePath!!
        assertThat(importedPath).isNotEqualTo(canonicalFile.absolutePath)
        assertThat(importedPath).isEqualTo(File(canonicalFile.parentFile, "killing-me-softly-with-his-song-2.flac").absolutePath)
        assertThat(File(importedPath).readBytes()).isEqualTo(IMPORTED)
    }

    /** A file nobody records (a leftover) is still never written over. */
    @Test
    fun `an import never writes over a file no track records`() {
        every { storagePreference.externalTreeUri } returns flowOf(null)
        canonicalFile.parentFile!!.mkdirs()
        canonicalFile.writeBytes(DOWNLOADED)

        importOne()

        assertThat(canonicalFile.readBytes()).isEqualTo(DOWNLOADED)
        assertThat(inserted.captured.filePath).endsWith("killing-me-softly-with-his-song-2.flac")
    }

    /** A track whose file has gone missing still owns its path. */
    @Test
    fun `an import never records a path another track records`() {
        every { storagePreference.externalTreeUri } returns flowOf(null)
        coEvery { trackDao.countOtherTracksWithFilePath(canonicalFile.absolutePath, any()) } returns 1

        importOne()

        assertThat(canonicalFile.exists()).isFalse()
        assertThat(inserted.captured.filePath).isEqualTo(
            File(canonicalFile.parentFile, "killing-me-softly-with-his-song-2.flac").absolutePath,
        )
    }

    @Test
    fun `an import takes the next free number`() {
        every { storagePreference.externalTreeUri } returns flowOf(null)
        canonicalFile.parentFile!!.mkdirs()
        canonicalFile.writeBytes(DOWNLOADED)
        val second = File(canonicalFile.parentFile, "killing-me-softly-with-his-song-2.flac").apply { writeBytes(DOWNLOADED) }

        importOne()

        assertThat(canonicalFile.readBytes()).isEqualTo(DOWNLOADED)
        assertThat(second.readBytes()).isEqualTo(DOWNLOADED)
        assertThat(inserted.captured.filePath).endsWith("killing-me-softly-with-his-song-3.flac")
    }

    @Test
    fun `an import with a free name keeps the plain name`() {
        every { storagePreference.externalTreeUri } returns flowOf(null)

        importOne()

        assertThat(inserted.captured.filePath).isEqualTo(canonicalFile.absolutePath)
        assertThat(canonicalFile.readBytes()).isEqualTo(IMPORTED)
    }

    // ── SAF tree ────────────────────────────────────────────────────────

    private val canonicalDoc = "roberta-flack/singles/killing-me-softly-with-his-song.flac"
    private val secondDoc = "roberta-flack/singles/killing-me-softly-with-his-song-2.flac"

    @Test
    fun `a SAF import never writes over a downloaded document at its name`() {
        val tree = FakeSafTree(resolver, storagePreference)
        tree.seed(canonicalDoc, DOWNLOADED)
        coEvery { trackDao.countOtherTracksWithFilePath(tree.uriOf(canonicalDoc), any()) } returns 1

        importOne()

        assertThat(tree.deleted).doesNotContain(tree.uriOf(canonicalDoc))
        assertThat(tree.exists(canonicalDoc)).isTrue()
        assertThat(tree.written[tree.uriOf(canonicalDoc)]).isEqualTo(DOWNLOADED)
        assertThat(inserted.captured.filePath).isEqualTo(tree.uriOf(secondDoc))
        assertThat(tree.written[tree.uriOf(secondDoc)]).isEqualTo(IMPORTED)
    }

    /**
     * The document is gone but a track still records its URI. A new document
     * with that name gets the same URI back, so the import moves on, and the
     * empty document it made to find that out is removed.
     */
    @Test
    fun `a SAF import never records a URI another track records`() {
        val tree = FakeSafTree(resolver, storagePreference)
        tree.seedDir("roberta-flack/singles")
        coEvery { trackDao.countOtherTracksWithFilePath(tree.uriOf(canonicalDoc), any()) } returns 1

        importOne()

        assertThat(inserted.captured.filePath).isEqualTo(tree.uriOf(secondDoc))
        assertThat(tree.written[tree.uriOf(secondDoc)]).isEqualTo(IMPORTED)
        assertThat(tree.exists(canonicalDoc)).isFalse()
    }

    @Test
    fun `a SAF import with a free name keeps the plain name`() {
        val tree = FakeSafTree(resolver, storagePreference)

        importOne()

        assertThat(inserted.captured.filePath).isEqualTo(tree.uriOf(canonicalDoc))
        assertThat(tree.written[tree.uriOf(canonicalDoc)]).isEqualTo(IMPORTED)
    }

    // ── Helpers ─────────────────────────────────────────────────────────

    /** Makes [uri] a content:// document of another app's provider, as the picker hands over. */
    private fun sharedFromAnotherApp(uri: Uri, id: Int) {
        every { uri.scheme } returns "content"
        every { uri.authority } returns "com.android.providers.media.documents"
        every { uri.toString() } returns "content://com.android.providers.media.documents/document/audio%3A$id"
    }

    private fun coordinator() =
        LocalImportCoordinator(context, FileOrganizer(context, storagePreference, trackDao), musicRepository)

    private fun importOne() = runBlocking {
        val coordinator = coordinator()
        coordinator.start(listOf(source))
        val done = withTimeout(10_000) {
            coordinator.state.first { it is LocalImportState.Done || it is LocalImportState.Error }
        }
        assertThat(done).isEqualTo(LocalImportState.Done(imported = 1, failed = 0))
    }

    private companion object {
        val DOWNLOADED = "downloaded flac".toByteArray()
        val IMPORTED = "imported audio".toByteArray()
    }
}

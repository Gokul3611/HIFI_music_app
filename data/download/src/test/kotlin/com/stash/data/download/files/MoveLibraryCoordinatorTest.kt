package com.stash.data.download.files

import android.content.ContentResolver
import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.LibraryLayout
import com.stash.core.data.prefs.StoragePreference
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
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
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The move cannot run alongside the reorganize pass in EITHER start order,
 * never deletes a document another track already moved onto (two internal
 * files can resolve to one name), and stops when cancelled. The SAF side is
 * an in-memory tree ([FakeSafTree]).
 */
class MoveLibraryCoordinatorTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val trackDao = mockk<TrackDao>(relaxed = true)
    private val storagePreference = mockk<StoragePreference>(relaxed = true)
    private val gate = LibraryRewriteGate()
    private lateinit var musicDir: File

    /** What each track's row records now, as markAsDownloaded leaves it. */
    private val recorded = ConcurrentHashMap<Long, String>()

    private val coordinator by lazy { MoveLibraryCoordinator(context, trackDao, storagePreference, gate) }

    @Before
    fun setUp() {
        val filesDir = tmp.newFolder("files")
        musicDir = File(filesDir, "music")
        every { context.filesDir } returns filesDir
        every { context.contentResolver } returns resolver
        every { storagePreference.libraryLayout } returns flowOf(LibraryLayout.SINGLE_FOLDER)
        coEvery { trackDao.markAsDownloaded(any(), any(), any(), any(), any(), any()) } answers {
            recorded[firstArg()] = secondArg()
            1
        }
        coEvery { trackDao.countOtherTracksWithFilePath(any(), any()) } answers {
            val path = firstArg<String>()
            val trackId = secondArg<Long>()
            recorded.count { (id, p) -> id != trackId && p == path }
        }
        mockkStatic(DocumentFile::class)
    }

    @After
    fun tearDown() {
        unmockkStatic(DocumentFile::class)
    }

    /**
     * Single folder names both files `<artist>-intro`. The second move used to
     * delete the first one's document, whose internal copy was already gone.
     */
    @Test fun `a name clash never deletes a track that was already moved`() = runBlocking {
        val tree = FakeSafTree(resolver, storagePreference)
        val studio = internalTrack(1, "Album A", "studio take")
        val live = internalTrack(2, "Live at X", "live take")
        coEvery { trackDao.getDownloadedTracksWithPathPrefix(any()) } returns listOf(studio, live)

        coordinator.start(tree.treeUri)
        val done = withTimeout(10_000) { coordinator.state.first { it is MoveLibraryState.Done } }

        assertThat(done).isEqualTo(MoveLibraryState.Done(moved = 2, failed = 0))
        assertThat(tree.deleted).isEmpty()
        assertThat(recorded[1L]).isEqualTo(tree.uriOf("artist-intro.opus"))
        assertThat(recorded[2L]).isEqualTo(tree.uriOf("artist-intro-live-at-x.opus"))
        assertThat(tree.written[recorded[1L]]).isEqualTo("studio take".toByteArray())
        assertThat(tree.written[recorded[2L]]).isEqualTo("live take".toByteArray())
    }

    /** A leftover nobody records (a move cut short) is still replaced. */
    @Test fun `a leftover document no track records is replaced`() = runBlocking {
        every { storagePreference.libraryLayout } returns flowOf(LibraryLayout.ARTIST_ALBUM)
        val tree = FakeSafTree(resolver, storagePreference)
        tree.seed("artist/album-a/intro.opus", "half".toByteArray())
        coEvery { trackDao.getDownloadedTracksWithPathPrefix(any()) } returns
            listOf(internalTrack(1, "Album A", "studio take"))

        coordinator.start(tree.treeUri)
        withTimeout(10_000) { coordinator.state.first { it is MoveLibraryState.Done } }

        assertThat(recorded[1L]).isEqualTo(tree.uriOf("artist/album-a/intro.opus"))
        assertThat(tree.written[recorded[1L]]).isEqualTo("studio take".toByteArray())
    }

    /**
     * A legacy library can have two rows on one internal file. Moving one of
     * them used to delete the file unconditionally, leaving the other row on
     * nothing. It stays until the last row that records it has moved.
     */
    @Test fun `an internal file another track still records is kept`() = runBlocking {
        val tree = FakeSafTree(resolver, storagePreference)
        val download = internalTrack(1, "Album A", "the song")
        val sharedFile = File(download.filePath!!)
        // The import took the download's file; its move did not run (failed, or
        // not reached yet).
        recorded[1L] = sharedFile.absolutePath
        recorded[2L] = sharedFile.absolutePath
        coEvery { trackDao.getDownloadedTracksWithPathPrefix(any()) } returns listOf(download)

        coordinator.start(tree.treeUri)
        withTimeout(10_000) { coordinator.state.first { it is MoveLibraryState.Done } }

        assertThat(recorded[1L]).isEqualTo(tree.uriOf("artist-intro.opus"))
        assertThat(sharedFile.exists()).isTrue()
        assertThat(recorded[2L]).isEqualTo(sharedFile.absolutePath)
    }

    /** Both rows move, each to its own document; the last one deletes the file. */
    @Test fun `a shared internal file goes with the last row that records it`() = runBlocking {
        val tree = FakeSafTree(resolver, storagePreference)
        val download = internalTrack(1, "Album A", "the song")
        val import = download.copy(id = 2, album = "Imported")
        val sharedFile = File(download.filePath!!)
        recorded[1L] = sharedFile.absolutePath
        recorded[2L] = sharedFile.absolutePath
        coEvery { trackDao.getDownloadedTracksWithPathPrefix(any()) } returns listOf(download, import)

        coordinator.start(tree.treeUri)
        val done = withTimeout(10_000) { coordinator.state.first { it is MoveLibraryState.Done } }

        assertThat(done).isEqualTo(MoveLibraryState.Done(moved = 2, failed = 0))
        assertThat(recorded[1L]).isNotEqualTo(recorded[2L])
        assertThat(tree.written[recorded[1L]]).isEqualTo("the song".toByteArray())
        assertThat(tree.written[recorded[2L]]).isEqualTo("the song".toByteArray())
        assertThat(sharedFile.exists()).isFalse()
    }

    private fun internalTrack(id: Long, album: String, audio: String, title: String = "Intro"): TrackEntity {
        val albumDir = album.lowercase().replace(' ', '-')
        val file = File(musicDir, "artist/$albumDir/${title.lowercase().replace(' ', '-')}.opus")
        file.parentFile!!.mkdirs()
        file.writeText(audio)
        return TrackEntity(
            id = id,
            title = title,
            artist = "Artist",
            album = album,
            durationMs = 200_000L,
            canonicalTitle = title.lowercase(),
            canonicalArtist = "artist",
            filePath = file.absolutePath,
            isDownloaded = true,
        )
    }
}

package com.stash.core.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.KEPT_OUT_MARK
import com.stash.core.data.db.entity.DownloadQueueEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.sync.DownloadJobRegistry
import com.stash.core.data.sync.DownloadQueueState
import com.stash.core.data.sync.SingleTrackDownloadEnqueuer
import com.stash.core.data.sync.SyncPreferences
import com.stash.core.data.sync.SyncPreferencesManager
import com.stash.core.model.DownloadFailureType
import com.stash.core.model.DownloadNetworkMode
import com.stash.core.model.DownloadStatus
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MusicRepositoryQueueDownloadsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: StashDatabase
    private lateinit var jobs: DownloadJobRegistry
    private val enqueuer: SingleTrackDownloadEnqueuer = mockk(relaxed = true)
    private val queueState: DownloadQueueState = mockk(relaxed = true)

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        jobs = DownloadJobRegistry()
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun `queueDownloads deduplicates skips ineligible and starts one discovery drain`() = runTest {
        val fresh1 = insertTrack("Fresh 1", "A")
        val fresh2 = insertTrack("Fresh 2", "B")
        val downloaded = insertTrack("Done", "C", isDownloaded = true)
        val preview = insertTrack("Preview", "D", soundCloudPreview = true)
        val dismissed = insertTrack("Dismissed", "E", matchDismissed = true)
        val repository = spiedRepo()

        val queuedSkipDismissed = repository.queueDownloads(
            listOf(fresh1, fresh1, fresh2, downloaded, preview, dismissed, 9999L),
            skipDismissed = true,
        )
        assertEquals(2, queuedSkipDismissed)
        coVerify(exactly = 1) { repository.startDiscoveryDrain(background = false, anyNetwork = false) }
        coVerify(exactly = 0) { enqueuer.enqueue(any()) }

        val rows = db.downloadQueueDao().getByTrackIds(listOf(fresh1, fresh2, dismissed))
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.syncId == null && it.userRequested && it.status == DownloadStatus.PENDING })

        val queuedWithDismissed = repository.queueDownloads(listOf(dismissed), skipDismissed = false)
        assertEquals(1, queuedWithDismissed)
        coVerify(exactly = 2) { repository.startDiscoveryDrain(background = false, anyNetwork = false) }
    }

    @Test fun `queueDownloads reuses sync row clears sync_id and removes stale duplicates`() = runTest {
        val trackId = insertTrack("Song", "Artist")
        val syncId1 = db.syncHistoryDao().insert(com.stash.core.data.db.entity.SyncHistoryEntity())
        val syncId2 = db.syncHistoryDao().insert(com.stash.core.data.db.entity.SyncHistoryEntity())
        val oldFailedId = db.downloadQueueDao().insert(
            DownloadQueueEntity(
                trackId = trackId,
                syncId = syncId1,
                status = DownloadStatus.FAILED,
                retryCount = 3,
                errorMessage = "boom",
                failureType = DownloadFailureType.NETWORK,
                completedAt = Instant.ofEpochMilli(1234L),
                rejectedVideoId = "bad_vid",
                userRequested = false,
                searchQuery = "Artist - Song",
            ),
        )
        val keptOutCancelledId = db.downloadQueueDao().insert(
            DownloadQueueEntity(
                trackId = trackId,
                syncId = syncId2,
                status = DownloadStatus.SKIPPED,
                errorMessage = KEPT_OUT_MARK,
                completedAt = Instant.ofEpochMilli(5678L),
                userRequested = false,
                searchQuery = "Artist - Song",
            ),
        )
        val repository = spiedRepo()

        val queued = repository.queueDownloads(listOf(trackId))

        assertEquals(1, queued)
        val rows = db.downloadQueueDao().getByTrackIds(listOf(trackId))
        assertEquals(1, rows.size)
        val row = rows.single()
        // Both FAILED and SKIPPED have same priority bucket, higher id wins.
        assertEquals(keptOutCancelledId, row.id)
        assertNull(oldFailedId.takeIf { it == row.id })
        assertEquals(DownloadStatus.PENDING, row.status)
        assertNull(row.syncId)
        assertEquals(0, row.retryCount)
        assertNull(row.errorMessage)
        assertEquals(DownloadFailureType.NONE, row.failureType)
        assertNull(row.completedAt)
        assertNull(row.rejectedVideoId)
        assertTrue(row.userRequested)
    }

    @Test fun `queueDownloads leaves live IN_PROGRESS row running and marks userRequested`() = runTest {
        val trackId = insertTrack("Live", "Artist")
        val syncId = db.syncHistoryDao().insert(com.stash.core.data.db.entity.SyncHistoryEntity())
        val staleRowId = db.downloadQueueDao().insert(
            DownloadQueueEntity(
                trackId = trackId,
                status = DownloadStatus.FAILED,
                errorMessage = "old",
                searchQuery = "Artist - Live",
            ),
        )
        val liveRowId = db.downloadQueueDao().insert(
            DownloadQueueEntity(
                trackId = trackId,
                status = DownloadStatus.IN_PROGRESS,
                syncId = syncId,
                userRequested = false,
                searchQuery = "Artist - Live",
            ),
        )
        val fakeJob = Job()
        jobs.register(liveRowId, fakeJob)
        val repository = spiedRepo()

        val queued = repository.queueDownloads(listOf(trackId))

        assertEquals(0, queued)
        assertEquals(DownloadStatus.IN_PROGRESS, db.downloadQueueDao().getStatusById(liveRowId))
        assertTrue(db.downloadQueueDao().getById(liveRowId)!!.userRequested)
        assertEquals(DownloadStatus.FAILED, db.downloadQueueDao().getStatusById(staleRowId))
        coVerify(exactly = 0) { repository.startDiscoveryDrain(any(), any()) }
        fakeJob.cancel()
    }

    @Test fun `getActiveTrackIdsForPlaylists excludes removed tracks and deduplicates`() = runTest {
        val p1 = db.playlistDao().insert(
            PlaylistEntity(name = "P1", source = MusicSource.BOTH, sourceId = "p1", type = PlaylistType.CUSTOM),
        )
        val p2 = db.playlistDao().insert(
            PlaylistEntity(name = "P2", source = MusicSource.BOTH, sourceId = "p2", type = PlaylistType.CUSTOM),
        )
        val shared = insertTrack("Shared", "A")
        val removed = insertTrack("Removed", "B")
        val unique = insertTrack("Unique", "C")
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(p1, shared, 0))
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(p2, shared, 0))
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(p1, removed, 1, removedAt = Instant.now()))
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(p2, unique, 1))

        val ids = db.playlistDao().getActiveTrackIdsForPlaylists(listOf(p1, p2))

        assertEquals(setOf(shared, unique), ids.toSet())
        assertEquals(2, ids.size)
    }

    private suspend fun insertTrack(
        title: String,
        artist: String,
        isDownloaded: Boolean = false,
        soundCloudPreview: Boolean = false,
        matchDismissed: Boolean = false,
    ): Long = db.trackDao().insert(
        TrackEntity(
            title = title,
            artist = artist,
            durationMs = 180_000L,
            source = MusicSource.YOUTUBE,
            canonicalTitle = title.lowercase(),
            canonicalArtist = artist.lowercase(),
            isDownloaded = isDownloaded,
            soundCloudPreview = soundCloudPreview,
            matchDismissed = matchDismissed,
        ),
    )

    private fun spiedRepo(): MusicRepositoryImpl {
        val network = mockk<DownloadNetworkPreference>()
        coEvery { network.current() } returns DownloadNetworkMode.WIFI_AND_CHARGING
        val streaming = mockk<StreamingPreference>()
        coEvery { streaming.current() } returns false
        val sync = mockk<SyncPreferencesManager>(relaxed = true)
        every { sync.preferences } returns flowOf(SyncPreferences(wifiOnly = true))
        coEvery { queueState.isPaused() } returns false
        val impl = MusicRepositoryImpl(
            context = context,
            trackDao = db.trackDao(),
            playlistDao = db.playlistDao(),
            syncHistoryDao = mockk(relaxed = true),
            downloadQueueDao = db.downloadQueueDao(),
            discoveryQueueDao = mockk(relaxed = true),
            blocklistGuard = mockk(relaxed = true),
            trackMatcher = mockk(relaxed = true),
            stashMixRecipeDao = mockk(relaxed = true),
            downloadNetworkPreference = network,
            streamingPreference = streaming,
            libraryScopePreference = mockk(relaxed = true),
            localFileOps = mockk(relaxed = true),
            syncPreferencesManager = sync,
            singleTrackDownloadEnqueuer = enqueuer,
            lastFmRecommendationSource = mockk(relaxed = true),
            sharedMixDao = mockk(relaxed = true),
            downloadJobs = jobs,
            downloadQueueState = queueState,
        )
        return spyk(impl).also {
            coEvery { it.startDiscoveryDrain(any(), any()) } returns Unit
        }
    }
}

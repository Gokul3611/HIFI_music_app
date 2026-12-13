package com.stash.data.download.ytdlp

import android.content.Context
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tests the once-per-session gate ([YtDlpManager.runFreshenOnce]) that the
 * download path uses to guarantee the freshest yt-dlp (nightly) before the
 * first download in a session, without re-running the (network) update on
 * every subsequent download.
 *
 * The native update operation is injected via [YtDlpManager.freshenOp] so
 * these tests never touch the youtubedl-android singleton.
 */
class YtDlpManagerFreshenTest {

    private fun manager() = YtDlpManager(mockk<Context>(relaxed = true))

    @Test
    fun `runFreshenOnce invokes the freshen op exactly once across many sequential calls`() = runTest {
        val mgr = manager()
        val calls = AtomicInteger(0)
        mgr.freshenOp = { calls.incrementAndGet() }

        repeat(5) { mgr.runFreshenOnce() }

        assertEquals(1, calls.get())
    }
}

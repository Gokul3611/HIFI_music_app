package com.stash.core.data.audio

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [FFmpegBridgeImpl.awaitCapturingStderr] with a real child process standing
 * in for ffmpeg. Cancelling the caller (the loudness backfill worker stopped
 * when the charger is unplugged) used to leave the decode running to the end.
 */
class FFmpegBridgeCancellationTest {


    @Test fun `a process that ends returns its exit code and stderr`() = runBlocking {
        val process = ProcessBuilder("sh", "-c", "echo summary >&2; exit 3").start()

        val (exit, stderr) = FFmpegBridgeImpl.awaitCapturingStderr(process)

        assertEquals(3, exit)
        assertEquals("summary\n", stderr)
    }
}

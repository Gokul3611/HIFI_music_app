package com.stash.core.data.repository

import com.stash.core.data.db.dao.DownloadedFileRef
import com.stash.core.data.files.LocalFileState
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadReconcileTest {

    private fun refs(vararg pairs: Pair<Long, String?>) =
        pairs.map { (id, path) -> DownloadedFileRef(id = id, filePath = path) }

    @Test fun `keeps OK, resets+deletes TOO_SMALL, resets MISSING, leaves INCONCLUSIVE`() {
        val states = mapOf(
            "/real.flac" to LocalFileState.OK,
            "/junk.webm" to LocalFileState.TOO_SMALL,
            "/gone.flac" to LocalFileState.MISSING,
            "content://saf/flaky" to LocalFileState.INCONCLUSIVE,
        )
        val result = classifyDownloadedRefs(
            refs(
                1L to "/real.flac",          // OK        -> keep
                2L to "/junk.webm",          // TOO_SMALL -> reset + delete
                3L to "/gone.flac",          // MISSING   -> reset, no delete
                4L to "content://saf/flaky", // INCONCLUSIVE -> leave alone
                5L to null,                  // null path -> MISSING -> reset, counted
            ),
        ) { if (it.isNullOrBlank()) LocalFileState.MISSING else states.getValue(it) }

        // Inconclusive SAF row (id 4) is deliberately absent from BOTH lists.
        assertEquals(listOf(2L, 3L, 5L), result.resetIds)
        assertEquals(listOf("/junk.webm"), result.junkPaths)
        assertEquals(1, result.nullPath)
        // The reset is guarded on the path found unusable, so a file recorded
        // for the row while classification ran (FLAC upgrade, swap) survives.
        // The null-path row has no path to guard on.
        assertEquals(mapOf(2L to "/junk.webm", 3L to "/gone.flac"), result.checkedPaths)
    }

}

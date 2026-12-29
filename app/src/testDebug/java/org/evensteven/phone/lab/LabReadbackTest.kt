package org.evensteven.phone.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LabReadbackTest {

    @Test
    fun `success readback binds exact run id and payload`() {
        val line = LabReadback.successLine("run42", "lab_recents_agg rows=3")
        assertTrue(line.startsWith("run_id=run42 success=true "))
        assertTrue(LabReadback.exactSuccess(line, "run42"))
        assertFalse(LabReadback.exactFailure(line, "run42"))
    }

    @Test
    fun `failed readback binds same run id with success=false and never matches success`() {
        val line = LabReadback.failureLine("run42")
        assertTrue(LabReadback.exactFailure(line, "run42"))
        assertFalse(LabReadback.exactSuccess(line, "run42"))
        assertTrue(line.startsWith("run_id=run42 success=false"))
    }

    @Test
    fun `wrong run id never matches even on success line`() {
        val line = LabReadback.successLine("runA", "lab_recents_agg rows=1")
        assertFalse(LabReadback.exactSuccess(line, "runB"))
        assertFalse(LabReadback.exactFailure(line, "runB"))
    }

    @Test
    fun `success then failed same-token readback leaves failed binding`() {
        // success -> failed query/write on the same run id: the reader must
        // require exact matching success and must not count the earlier win.
        val afterSuccess = LabReadback.successLine("runX", "lab_recents_agg rows=5")
        assertTrue(LabReadback.exactSuccess(afterSuccess, "runX"))
        val afterFailed = LabReadback.failureLine("runX")
        assertFalse(LabReadback.exactSuccess(afterFailed, "runX"))
        assertTrue(LabReadback.exactFailure(afterFailed, "runX"))
        // The bound file carries one line (atomic rename); even a stale
        // success line appended behind the failed first line must not count.
        assertFalse(LabReadback.exactSuccess(afterFailed + "\n" + afterSuccess, "runX"))
    }

    @Test
    fun `overlapping reads keep independent per-run-id bindings`() {
        val aSuccess = LabReadback.successLine("runA", "lab_recents_agg rows=2")
        val bFailed = LabReadback.failureLine("runB")
        assertTrue(LabReadback.exactSuccess(aSuccess, "runA"))
        assertFalse(LabReadback.exactSuccess(bFailed, "runA"))
        assertFalse(LabReadback.exactSuccess(aSuccess, "runB"))
        assertTrue(LabReadback.exactFailure(bFailed, "runB"))
        assertEquals("lab_recents_agg_runA.txt", LabReadback.fileName("runA"))
        assertTrue(LabReadback.fileName("runA") != LabReadback.fileName("runB"))
    }

    @Test
    fun `empty and unsafe run ids bind unset or sanitized tokens without matching`() {
        assertEquals("unset", LabReadback.token(""))
        assertTrue(LabReadback.token("a b/c") == "a_b_c")
        assertFalse(LabReadback.exactSuccess(LabReadback.successLine("", "x"), "other"))
    }
}
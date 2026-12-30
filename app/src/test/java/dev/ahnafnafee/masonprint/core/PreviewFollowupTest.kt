package dev.ahnafnafee.masonprint.core

import dev.ahnafnafee.masonprint.data.model.CostCenter
import dev.ahnafnafee.masonprint.data.model.FinishingPayload
import dev.ahnafnafee.masonprint.data.model.PrintJob
import dev.ahnafnafee.masonprint.data.model.toJsonObject
import org.junit.Assert.*
import org.junit.Test

class PreviewFollowupTest {
    @Test fun `a department on the account defaults even without a grant flag`() {
        val center = CostCenter("DEPT", null, granted = false, complete = true)
        assertEquals("DEPT", defaultDepartmentCode(null, emptyList(), listOf(center)))
        assertEquals("SAVED", defaultDepartmentCode("DEPT", listOf("SAVED"), listOf(center.copy(active = false))))
        assertNull(defaultDepartmentCode(null, emptyList(), listOf(center.copy(complete = false))))
    }

    @Test fun `page selections normalize without expanding ranges`() {
        assertEquals("2,4-7", normalizePageRange("7, 2, 4–6, 6", 10))
        assertEquals("", normalizePageRange(" "))
        for (invalid in listOf("0", "7-4", "2,", "3-", "1-11", "all")) {
            assertNull(invalid, normalizePageRange(invalid, 10))
        }
    }

    @Test fun `the page range is preserved in update and release payloads`() {
        val job = PrintJob.from("""{"Location":"/printjobs/sample","SupportedFinishingOptions":{"PageRange":"True"}}""".toJsonObject())
        val options = FinishingEdits(pageRange = "2,4-6").optionsFor(job)
        assertEquals("2,4-6", options.pageRange)
        val stored = job.copy(finishing = options.toOptions())
        assertTrue(PrintRequests.update(listOf(job), finishing = options, deviceLocation = null, costCenterCode = null).contains("\"PageRange\":\"2,4-6\""))
        assertTrue(PrintRequests.release(listOf(stored), "/devices/1", null).contains("\"PageRange\":\"2,4-6\""))
        assertEquals("", FinishingEdits(pageRange = "").optionsFor(stored).pageRange)
        val unsupported = job.copy(supportedFinishing = job.supportedFinishing.copy(pageRange = false))
        assertEquals(FinishingPayload.from(job.finishing), FinishingEdits(pageRange = "2").optionsFor(unsupported))
    }
}

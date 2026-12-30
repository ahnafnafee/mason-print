package dev.ahnafnafee.masonprint.ui

import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.Op
import dev.ahnafnafee.masonprint.core.PickedFile
import dev.ahnafnafee.masonprint.core.RunningOp
import dev.ahnafnafee.masonprint.core.UploadPhase
import dev.ahnafnafee.masonprint.core.UploadProgress
import dev.ahnafnafee.masonprint.data.model.PrintJob
import dev.ahnafnafee.masonprint.data.model.SupportedFinishing
import dev.ahnafnafee.masonprint.data.model.toJsonObject
import dev.ahnafnafee.masonprint.data.net.PharosFailure
import org.junit.Assert.*
import org.junit.Test

class QueueJobFactsTest {
    @Test fun `unreported options are not presented as defaults or restrictions`() {
        val job = PrintJob.from("""{"Location":"job","Stats":{"TotalColorPages":2}}""".toJsonObject())
        assertTrue(queuePrintSettings(job).isEmpty())
    }

    @Test fun `colour badge follows the print setting rather than source page counts`() {
        val job = PrintJob.from("""{
            "Location":"job", "Stats":{"TotalColorPages":2},
            "FinishingOptions":{"Mono":"Yes","Duplex":"Yes","Copies":"1"},
            "SupportedFinishingOptions":{"Color":false,"Duplex":true}
        }""".toJsonObject())
        val settings = queuePrintSettings(job)
        assertEquals(QueueSettingKind.Mono, settings.first().kind)
        assertEquals("colour", settings.first().restriction)
        assertNull(settings[1].restriction)
        assertFalse(settings.any { it.kind == QueueSettingKind.Copies })
    }

    @Test fun `explicit restrictions remain visible without values and do not warn on released history`() {
        val job = PrintJob.from("""{"Location":"job"}""".toJsonObject()).copy(
            supportedFinishing = SupportedFinishing(color = false, duplex = false, copies = false),
        )
        assertEquals(listOf("colour", "sides", "copies"), queuePrintSettings(job).map { it.restriction })
        assertTrue(queuePrintSettings(job.copy(pending = false)).none { it.restriction != null })
    }

    @Test fun `only a change blocks another change`() {
        fun running(vararg ops: Op) = ops.associateWith { RunningOp("x") }
        assertNull(writeBlockReason(emptyMap()))
        assertNull(writeBlockReason(running(Op.Refresh, Op.Devices, Op.LoadMore, Op.ResolveCode)))
        assertEquals("Available when the upload finishes.", writeBlockReason(running(Op.Refresh, Op.Upload)))
    }

    @Test fun `a failed read names its cause and age and never claims release is blocked`() {
        val now = 10 * 60_000L
        val stale = AppState(loadedAt = now - 3 * 60_000L, stale = true, readFailure = PharosFailure.Offline)
        val note = queueReadNote(stale, now)!!
        assertTrue(note.body.contains("did not answer"))
        assertTrue(note.body.contains("3 minutes ago"))
        assertFalse((note.title + note.body).contains("release", ignoreCase = true))

        val timeout = queueReadNote(stale.copy(readFailure = PharosFailure.Timeout(writePhase = false)), now)!!
        assertTrue(timeout.body.contains("too long"))
    }

    @Test fun `a balance or next page that failed does not make the queue look old`() {
        val current = AppState(loadedAt = 1_000L, readFailure = PharosFailure.Offline)
        assertEquals("Couldn't update your balance", queueReadNote(current.copy(balanceStale = true), 2_000L)?.title)
        assertTrue(queueReadNote(current, 2_000L)!!.loadingMore)
    }

    @Test fun `nothing is explained for a current queue, a saved one being replaced, or one never read`() {
        assertNull(queueReadNote(AppState(loadedAt = 1_000L), 2_000L))
        val replacing = AppState(loadedAt = 1_000L, stale = true, ops = mapOf(Op.Refresh to RunningOp("Refreshing")))
        assertNull(queueReadNote(replacing, 2_000L))
        assertNotNull(queueReadNote(replacing.copy(ops = emptyMap()), 2_000L))
        assertNull(queueReadNote(AppState(readFailure = PharosFailure.Offline), 2_000L))
    }

    @Test fun `upload progress never invents a percentage`() {
        assertTrue(uploadAmount(2_000_000L, 0.4f, 0L).startsWith("40% of "))
        assertFalse(uploadAmount(-1L, 0f, 3_000_000L).contains("%"))
        assertEquals("Total size unknown.", uploadAmount(-1L, 0f, 0L))
    }

    @Test fun `upload phases read differently`() {
        val files = listOf(PickedFile("a.pdf", "application/pdf", 1L), PickedFile("b.pdf", "application/pdf", 1L))
        assertEquals("Uploading file 2 of 2 · b.pdf", uploadCardTitle(files, 2, UploadPhase.Sending, cancelling = false))
        assertTrue(uploadCardTitle(files, 2, UploadPhase.Finishing, cancelling = false).startsWith("Finishing on the server"))
        assertEquals("Stopping the upload", uploadCardTitle(files, 2, UploadPhase.Finishing, cancelling = true))
    }

    @Test fun `an unconfirmed upload is said to be possibly in the queue`() {
        assertTrue(uploadIssueHint(PharosFailure.Offline, ambiguous = true).contains("may already be in the queue"))
        assertTrue(uploadIssueHint(null, ambiguous = true).contains("may already be in the queue"))
        assertFalse(uploadIssueHint(PharosFailure.Offline).contains("may already"))
    }

    @Test fun `logging off names what is lost`() {
        val idle = signOutEffects(AppState())
        listOf("saved password", "cached queue", "release receipts").forEach { assertTrue(idle.contains(it)) }
        assertFalse(idle.contains("upload"))
        assertTrue(signOutEffects(AppState(uploadRetryable = listOf("a.pdf"))).contains("1 unsent document"))
        assertTrue(signOutEffects(AppState(upload = UploadProgress())).contains("still running"))
    }
}

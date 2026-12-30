package dev.ahnafnafee.masonprint.core

import dev.ahnafnafee.masonprint.data.model.PharosError
import dev.ahnafnafee.masonprint.data.model.PrintJob
import dev.ahnafnafee.masonprint.data.model.toJsonObject
import dev.ahnafnafee.masonprint.data.net.PharosFailure
import dev.ahnafnafee.masonprint.data.net.UploadSource
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionOpsTest {

    private fun job(location: String, name: String = "essay.pdf", state: String = "Queued", age: Double? = null): PrintJob =
        PrintJob.from(
            """{"Location":"$location","Name":"$name","PrintState":"$state"${age?.let { ""","SubmissionTimeDelta":$it""" } ?: ""}}"""
                .toJsonObject(),
        )

    private fun source(name: String) = UploadSource(name, "application/pdf", 10L) { error("not opened in this test") }

    private fun server(status: Int) = PharosFailure.Server(PharosError.EMPTY.copy(status = status))

    @Test
    fun `reads never hold up a write`() {
        val reads = Op.entries.filterNot { it.blocking }.associateWith { RunningOp(it.name) }
        Op.entries.filter { it.blocking }.forEach { assertNull("$it", refusalFor(it, reads)) }
        assertNull(AppState(ops = reads).busy)
        assertFalse(AppState(ops = reads).mutating)
    }

    @Test
    fun `a refused write says why`() {
        val refusal = refusalFor(Op.Release, mapOf(Op.Upload to RunningOp("Uploading essay.pdf")))
        assertEquals("An upload is in progress. Release will be available when it finishes.", refusal?.notice)
        assertNotNull(refusalFor(Op.Release, mapOf(Op.Release to RunningOp("Releasing 1 job(s)")))?.notice)
    }

    @Test
    fun `reads run during an upload and repeat quietly`() {
        val upload = mapOf(Op.Upload to RunningOp("Uploading"))
        assertNull(refusalFor(Op.Devices, upload))
        assertNull(refusalFor(Op.Refresh, upload))
        val repeat = refusalFor(Op.Devices, mapOf(Op.Devices to RunningOp("Finding printers")))
        assertNotNull(repeat)
        assertNull(repeat?.notice)
    }

    @Test
    fun `an absent job proves nothing when the queue is longer than what was read`() {
        val queue = listOf(job("/a"), job("/b", state = "Released"))
        assertEquals(QueueCheck.StillWaiting, queueCheck("/a", queue, complete = false))
        assertEquals(QueueCheck.NoLongerWaiting, queueCheck("/b", queue, complete = false))
        assertEquals(QueueCheck.Unknown, queueCheck("/c", queue, complete = false))
        assertEquals(QueueCheck.NoLongerWaiting, queueCheck("/c", queue, complete = true))
    }

    @Test
    fun `an unanswered release is labelled from the queue`() {
        val outcome = ReleaseOutcome(
            printer = "P", fundingIntent = "My own balance", requested = 2, released = emptyList(),
            refused = listOf("/a", "/b").map { RefusedJob(it, null, null, it, QueueCheck.Checking) },
            balanceBefore = null, balanceAfter = null, transport = PharosFailure.Timeout(false),
        )
        assertEquals(
            listOf(QueueCheck.StillWaiting, QueueCheck.NoLongerWaiting),
            outcome.checkedAgainst(listOf(job("/a")), complete = true).refused.map { it.queue },
        )
        assertEquals(listOf(QueueCheck.Unknown, QueueCheck.Unknown), outcome.uncheckable().refused.map { it.queue })
    }

    @Test
    fun `only a clear no rules a release out`() {
        assertTrue(releaseMayHaveLanded(PharosFailure.Timeout(false)))
        assertTrue(releaseMayHaveLanded(PharosFailure.Offline))
        assertTrue(releaseMayHaveLanded(server(502)))
        assertTrue("an unreadable 200", releaseMayHaveLanded(server(200)))
        assertFalse(releaseMayHaveLanded(server(400)))
        assertFalse(releaseMayHaveLanded(PharosFailure.Unauthenticated(PharosError.EMPTY)))
    }

    @Test
    fun `a recent unanswered release is flagged for the same document only`() {
        val now = 10_000_000L
        val lost = ReleaseRecord("1", "/a", "essay.pdf", "/devices/1", "P", now - 60_000L, accepted = false)
        val history = listOf(
            lost,
            lost.copy(id = "2", accepted = true),
            lost.copy(id = "3", requestedAt = now - UnansweredReleaseMs),
            lost.copy(id = "4", jobLocation = "/b"),
        )
        assertEquals(listOf(lost), unansweredReleases(history, setOf("/a"), now))
    }

    @Test
    fun `a stall is counted in ticks without progress`() {
        val clock = StallClock(tickMs = 10L, sendLimitMs = 30L, confirmLimitMs = 50L)
        assertFalse(clock.tick(0L, false))
        assertFalse(clock.tick(0L, false))
        assertFalse(clock.tick(0L, false))
        assertFalse("bytes moved", clock.tick(5L, false))
        assertFalse(clock.tick(5L, false))
        assertFalse("the body is out, a new wait begins", clock.tick(5L, true))
        repeat(4) { assertFalse(clock.tick(5L, true)) }
        assertTrue(clock.tick(5L, true))
    }

    @Test
    fun `a refusal after the last byte is not a lost answer`() {
        assertTrue(uploadMayHaveArrived(PharosFailure.Timeout(false), allBytesLeft = true))
        assertTrue(uploadMayHaveArrived(server(504), allBytesLeft = true))
        assertFalse(uploadMayHaveArrived(PharosFailure.Timeout(true), allBytesLeft = false))
        assertFalse(uploadMayHaveArrived(PharosFailure.UnsupportedType(null, null), allBytesLeft = true))
        assertFalse(PharosFailure.TooLarge(1L, null).isRetryableUpload)
        assertTrue(PharosFailure.Cancelled(false).isRetryableUpload)
    }

    @Test
    fun `a lost upload is matched to a new job of the same name once`() {
        val now = 1_000_000L
        val first = source("essay.pdf")
        val second = source("essay.pdf")
        val queue = listOf(job("/new", age = 5.0), job("/known", age = 5.0), job("/old", age = 900.0), job("/undated"))
        fun arrived(confirmed: List<String>) =
            arrivedUploads(listOf(first, second), confirmed, queue, setOf("/known"), startedAt = now - 60_000L, now = now)

        assertEquals(listOf(first), arrived(emptyList()))
        assertEquals("a confirmed file owns that job", emptyList<UploadSource>(), arrived(listOf("essay.pdf")))
    }

    @Test
    fun `web cookies count only from the configured server`() {
        val root = "https://print.example.edu/PharosAPI".toHttpUrl()
        assertTrue(isServerOrigin("https://print.example.edu/myprintcenter?x=1", root))
        assertFalse(isServerOrigin("http://print.example.edu/", root))
        assertFalse(isServerOrigin("https://print.example.edu:8443/", root))
        assertFalse(isServerOrigin("https://login.example.edu/", root))
        assertFalse(isServerOrigin("about:blank", root))

        val cookies = webSessionCookies(root, "session=a=b; other=1; broken; =x")
        assertEquals(listOf("session" to "a=b", "other" to "1"), cookies.map { it.name to it.value })
        assertTrue(cookies.all { it.hostOnly && it.secure && !it.persistent && it.matches(root) })
    }
}

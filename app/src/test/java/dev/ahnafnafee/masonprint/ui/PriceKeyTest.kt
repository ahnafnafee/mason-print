package dev.ahnafnafee.masonprint.ui

import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.CostPreview
import dev.ahnafnafee.masonprint.core.Op
import dev.ahnafnafee.masonprint.core.RunningOp
import dev.ahnafnafee.masonprint.data.model.PrintJob
import dev.ahnafnafee.masonprint.data.model.toJsonObject
import dev.ahnafnafee.masonprint.data.net.PharosFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PriceKeyTest {

    private fun job(
        location: String = "/printjobs/1",
        age: String = "2.0",
        cost: String = "0.5",
        copies: String = "1",
        pages: String = "3",
        activity: String = "Completed",
        printState: String = "Queued",
    ): PrintJob = PrintJob.from(
        """
        {"Location":"$location","Name":"notes.pdf","PrintState":"$printState","Cost":$cost,
         "SubmissionTimeDelta":$age,"LastModified":"read-$age",
         "Stats":{"TotalPages":$pages},
         "FinishingOptions":{"Mono":"Yes","Duplex":"No","PagesPerSide":"1","Copies":"$copies"},
         "Activity":{"Name":"Analysing","State":"$activity"}}
        """.toJsonObject(),
    )

    private fun key(vararg jobs: PrintJob, printer: String? = "/devices/1", costCenter: String? = null) =
        priceKeyOf(jobs.toList(), printer, costCenter)

    @Test
    fun `another read of the same job keeps the key`() {
        val first = job(age = "2.0")
        val second = job(age = "9.5")
        assertNotEquals(first, second)
        assertEquals(key(first), key(second))
    }

    @Test
    fun `the order of the queue does not matter`() {
        val a = job("/printjobs/1")
        val b = job("/printjobs/2")
        assertEquals(key(a, b), key(b, a))
    }

    @Test
    fun `everything that can change the price changes the key`() {
        val base = key(job())
        assertNotNull(base)
        assertNotEquals("selection", base, key(job(), job("/printjobs/2")))
        assertNotEquals("document", base, key(job("/printjobs/2")))
        assertNotEquals("options", base, key(job(copies = "2")))
        assertNotEquals("cost", base, key(job(cost = "-1")))
        assertNotEquals("page count", base, key(job(pages = "4")))
        assertNotEquals("analysis running", base, key(job(activity = "Processing...")))
        assertNotEquals("analysis failed", base, key(job(activity = "Failed")))
        assertNotEquals("printer", base, key(job(), printer = "/devices/2"))
        assertNotEquals("funding", base, key(job(), costCenter = "10111-M17041"))
    }

    @Test
    fun `a blank cost centre is the user's own balance`() {
        assertEquals(key(job()), key(job(), costCenter = " "))
    }

    @Test
    fun `there is no key without a printer or a waiting job`() {
        assertNull(key(job(), printer = null))
        assertNull(key())
        assertNull(key(job(), job("/printjobs/2", printState = "Released")))
    }

    @Test
    fun `a price is only good for the question it answered`() {
        val asked = key(job())!!
        val price = CostPreview("$0.50", "My own balance")
        val answer = PricedAnswer(asked, price)
        assertEquals(price, answer.priceFor(key(job(age = "30.0"))))
        assertNull(answer.priceFor(key(job(), printer = "/devices/2")))
        assertNull(answer.priceFor(key(job(), costCenter = "10111-M17041")))
        assertNull(answer.priceFor(null))
        assertNull(null.priceFor(asked))
    }

    @Test
    fun `release waits for a complete price and for other writes, and says so`() {
        val price = CostPreview("$0.50", "My own balance")
        val idle = AppState()
        assertNull(releaseWaitReason(idle, price))
        assertEquals("Checking the price", releaseWaitReason(idle, null))
        assertNotNull(releaseWaitReason(idle, price.copy(blocked = true)))
        assertFalse(price.copy(failed = true, failure = PharosFailure.Offline).releasable)

        val uploading = AppState(ops = mapOf(Op.Upload to RunningOp("Uploading 2 documents")))
        assertTrue(releaseWaitReason(uploading, price)!!.startsWith("Uploading 2 documents"))
        // A background read never holds a release back.
        assertNull(releaseWaitReason(AppState(ops = mapOf(Op.Refresh to RunningOp("Refreshing"))), price))
    }
}

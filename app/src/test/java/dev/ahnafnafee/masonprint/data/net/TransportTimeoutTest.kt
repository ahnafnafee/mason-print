package dev.ahnafnafee.masonprint.data.net

import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class TransportTimeoutTest {
    @Test fun `a call that hits callTimeout returns a timeout to the caller`() = runBlocking {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) { runCatching { server.accept().use { Thread.sleep(10_000) } } }
            val http = OkHttpClient.Builder()
                .callTimeout(500, TimeUnit.MILLISECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val client = PharosClient(http, http)
            val target = PharosTarget.parse("http://127.0.0.1:${server.localPort}")!!
            val result = withTimeoutOrNull(4_000) { client.probe(target) }
            assertNotNull("probe never returned after OkHttp's callTimeout fired", result)
            assertEquals(PharosFailure.Timeout(writePhase = false), (result as ApiResult.Err).failure)
        }
    }
}

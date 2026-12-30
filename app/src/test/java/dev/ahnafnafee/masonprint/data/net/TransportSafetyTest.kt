package dev.ahnafnafee.masonprint.data.net

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.ahnafnafee.masonprint.data.model.Page
import dev.ahnafnafee.masonprint.data.model.PrintJob
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the transport may never do: crash, hang, send a write twice, or call a web page a success. */
class TransportSafetyTest {

    private val jobs = """{"PrintJobs":[{"Location":"/printjobs/example"}]}"""
    private val html = """<!DOCTYPE html><html><head><title>Wi-Fi sign-in</title></head><body>Accept</body></html>"""

    private fun source(name: String, bytes: ByteArray, sizeBytes: Long = bytes.size.toLong()): UploadSource =
        streamSource(name, sizeBytes) { ByteArrayInputStream(bytes) }

    private fun streamSource(name: String, sizeBytes: Long, open: () -> InputStream): UploadSource =
        object : UploadSource(
            fileName = name,
            mimeType = "application/pdf",
            sizeBytes = sizeBytes,
            opener = { throw IllegalStateException("no Android framework here") },
        ) {
            override fun openStream(): InputStream = open()
        }

    private fun client(http: OkHttpClient = OkHttpClient()) =
        PharosClient(http, http).apply { credentials = Credentials("example", "example-secret") }

    private fun target(port: Int): PharosTarget =
        PharosTarget.parse("http://127.0.0.1:$port")!!.apply { setUserUriFromValue("/users/example") }

    private fun httpServer(handle: (HttpExchange) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { handle(it) }
        server.start()
        return server
    }

    private fun HttpExchange.answer(status: Int, body: String, contentType: String = "application/json") {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", contentType)
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    /** A raw server, for the failures an HTTP library refuses to produce. */
    private class RawServer(private val serve: (Socket) -> Unit) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort

        fun start(): RawServer {
            thread(isDaemon = true) {
                while (true) {
                    val connection = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { connection.use { serve(it) } } }
                }
            }
            return this
        }

        override fun close() = socket.close()
    }

    /** Reads one request, body included, and returns its request line, or null at end of stream. */
    private fun readRequest(input: InputStream): String? {
        fun line(): String? {
            val out = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return null
                if (c == '\n'.code) return out.toString().trimEnd('\r')
                out.append(c.toChar())
            }
        }
        val start = line() ?: return null
        var length = 0
        while (true) {
            val header = line() ?: return null
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
        }
        repeat(length) { if (input.read() < 0) return null }
        return start
    }

    private class Endpoint(val name: String, val call: suspend () -> ApiResult<*>)

    private fun endpoints(client: PharosClient, target: PharosTarget): List<Endpoint> = listOf(
        Endpoint("probe") { client.probe(target) },
        Endpoint("settings") { client.settings(target) },
        Endpoint("clientText") { client.clientText(target) },
        Endpoint("logon") { client.logon(target, Credentials("example", "example-secret")) },
        Endpoint("refreshUser") { client.refreshUser(target) },
        Endpoint("printJobs") { client.printJobs(target, 0) },
        Endpoint("nextPage") {
            client.nextPage(target, Page(emptyList<PrintJob>(), 100L, null, "/users/example/printjobs?Skip=50&PageSize=50"))
        },
        Endpoint("devices") { client.devices(target) },
        Endpoint("deviceById") { client.deviceById(target, "PRN-0001") },
        Endpoint("balance") { client.balance(target, null) },
        Endpoint("transactions") { client.transactions(target, 0) },
        Endpoint("costCenters") { client.costCenters(target, "") },
        Endpoint("cost") { client.cost(target, jobs) },
        Endpoint("release") { client.release(target, jobs) },
        Endpoint("patchJobs") { client.patchJobs(target, jobs) },
        Endpoint("deleteJobs") { client.deleteJobs(target, jobs) },
        Endpoint("upload") { client.upload(target, source("essay.pdf", ByteArray(10)), "{}") { } },
        Endpoint("jobContent") {
            val dest = File.createTempFile("content", ".pdf")
            try { client.jobContent(target, "/printjobs/example", dest) } finally { dest.delete() }
        },
    )

    // ------------------------------------------------------------------ answers that are not Pharos --

    @Test(timeout = 60_000)
    fun `a web page is an error on every endpoint, never a crash or a success`(): Unit = runBlocking {
        val problems = mutableListOf<String>()
        for (redirect in listOf(false, true)) {
            val server = httpServer { exchange ->
                exchange.requestBody.use { it.readBytes() }
                if (redirect && !exchange.requestURI.path.startsWith("/portal")) {
                    exchange.responseHeaders.add("Location", "/portal/login")
                    exchange.sendResponseHeaders(302, -1)
                    exchange.close()
                } else exchange.answer(200, html, "text/html; charset=utf-8")
            }
            try {
                for (endpoint in endpoints(client(), target(server.address.port))) {
                    val outcome = try { endpoint.call() } catch (e: Exception) {
                        problems += "redirect=$redirect ${endpoint.name} threw $e"
                        continue
                    }
                    if (outcome !is ApiResult.Err) problems += "redirect=$redirect ${endpoint.name} returned a success"
                }
            } finally { server.stop(0) }
        }
        assertTrue(problems.joinToString("\n", prefix = "\n"), problems.isEmpty())
    }

    @Test(timeout = 20_000)
    fun `release needs a JSON object or array to be a success`(): Unit = runBlocking {
        var body = ""
        val server = httpServer { exchange ->
            exchange.requestBody.use { it.readBytes() }
            exchange.answer(200, body)
        }
        try {
            // "OK" matters: the lenient JSON parser accepts a bare word.
            for (bad in listOf("", "OK", "<html></html>")) {
                body = bad
                assertTrue("\"$bad\" read as released", client().release(target(server.address.port), jobs) is ApiResult.Err)
            }
            body = """[{"Location":"/printjobs/example","Status":200}]"""
            val released = client().release(target(server.address.port), jobs) as ApiResult.Ok
            assertEquals(listOf("/printjobs/example"), released.value.actedLocations)
        } finally { server.stop(0) }
    }

    @Test(timeout = 20_000)
    fun `an answer cut off halfway is a connection failure, not an empty document`(): Unit = runBlocking {
        RawServer { socket ->
            readRequest(socket.getInputStream())
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n{\"Items\":[".toByteArray())
        }.start().use { server ->
            val result = client().printJobs(target(server.port), 0)
            assertEquals(PharosFailure.Offline, (result as ApiResult.Err).failure)
        }
    }

    // ------------------------------------------------------------------ writes are sent once --

    private class Write(val name: String, val send: suspend (PharosClient, PharosTarget) -> ApiResult<*>)

    private val writes: List<Write> = listOf(
        Write("release") { c, t -> c.release(t, jobs) },
        Write("patch") { c, t -> c.patchJobs(t, jobs) },
        Write("delete") { c, t -> c.deleteJobs(t, jobs) },
        Write("gateway") { c, t -> c.gatewayStart(t, "5.00") },
        Write("upload") { c, t -> c.upload(t, source("essay.pdf", ByteArray(100)), "{}") { } },
    )

    @Test(timeout = 60_000)
    fun `a write whose answer was lost is never sent again`(): Unit = runBlocking {
        for (write in writes) {
            val name = write.name
            val seen = CopyOnWriteArrayList<String>()
            RawServer { socket ->
                val input = socket.getInputStream().buffered()
                while (true) {
                    val request = readRequest(input) ?: break
                    if (!request.startsWith("GET")) {
                        seen += request
                        break
                    }
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".toByteArray())
                }
            }.start().use { server ->
                val client = client()
                val target = target(server.port)
                // Warms the pool, which is when OkHttp is willing to replay a request.
                assertTrue(client.settings(target) is ApiResult.Ok)
                assertTrue(name, write.send(client, target) is ApiResult.Err)
                delay(300)
                assertEquals("$name was sent more than once: $seen", 1, seen.size)
            }
        }
    }

    @Test(timeout = 60_000)
    fun `a write is not repeated after 503 retry after zero`(): Unit = runBlocking {
        for (write in writes) {
            val seen = CopyOnWriteArrayList<String>()
            val server = httpServer { exchange ->
                seen += exchange.requestMethod
                exchange.requestBody.use { it.readBytes() }
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.answer(503, "{}")
            }
            try {
                assertTrue(write.name, write.send(client(), target(server.address.port)) is ApiResult.Err)
                assertEquals("${write.name} was repeated", 1, seen.size)
            } finally { server.stop(0) }
        }
    }

    // ------------------------------------------------------------------ the upload body --

    /** Exactly what the app sent before file names outside ASCII were supported. */
    private fun legacyBody(boundary: String, fileName: String, metaData: String, bytes: ByteArray): ByteArray {
        val body = MultipartBody.Builder(boundary).setType(MultipartBody.FORM)
            .addPart(
                Headers.headersOf("Content-Disposition", "form-data; name=\"MetaData\""),
                metaData.toRequestBody("application/json; charset=utf-8".toMediaType()),
            )
            .addPart(
                Headers.headersOf(
                    "Content-Disposition",
                    "form-data; name=\"Content\"; filename=\"${fileName.replace("\"", "")}\"",
                ),
                bytes.toRequestBody("application/pdf".toMediaType()),
            )
            .build()
        return Buffer().also { body.writeTo(it) }.readByteArray()
    }

    /** Uploads [fileName] and returns the boundary and the raw bytes the server received. */
    private suspend fun uploadedBytes(fileName: String, bytes: ByteArray): Pair<String, ByteArray> {
        var boundary = ""
        var received = ByteArray(0)
        val server = httpServer { exchange ->
            boundary = exchange.requestHeaders.getFirst("Content-Type").substringAfter("boundary=")
            received = exchange.requestBody.use { it.readBytes() }
            exchange.responseHeaders.add("Location", "/printjobs/new")
            exchange.answer(201, "{}")
        }
        try {
            val result = client().upload(target(server.address.port), source(fileName, bytes), "{\"a\":1}") { }
            assertEquals("/printjobs/new", (result as ApiResult.Ok).value.jobLocation)
        } finally { server.stop(0) }
        return boundary to received
    }

    @Test(timeout = 20_000)
    fun `an ASCII file name puts the same bytes on the wire as before`(): Unit = runBlocking {
        val bytes = ByteArray(2_000) { it.toByte() }
        for (name in listOf("essay.pdf", "Lab 3 (final); v2 'copy' %20.pdf", "say \"cheese\".pdf")) {
            val (boundary, received) = uploadedBytes(name, bytes)
            assertArrayEquals(name, legacyBody(boundary, name, "{\"a\":1}", bytes), received)
        }
        val (_, received) = uploadedBytes("essay.pdf", bytes)
        assertTrue(
            received.toString(Charsets.ISO_8859_1)
                .contains("\r\nContent-Disposition: form-data; name=\"Content\"; filename=\"essay.pdf\"\r\n"),
        )
    }

    @Test(timeout = 20_000)
    fun `a file name outside ASCII is sent as UTF-8 instead of crashing`(): Unit = runBlocking {
        val name = "R\u00e9sum\u00e9 \u2013 \u62a5\u544a Kevin\u2019s.pdf"
        val (_, received) = uploadedBytes(name, "x".toByteArray())
        assertTrue(received.toString(Charsets.UTF_8).contains("filename=\"$name\""))
    }

    @Test
    fun `a file name cannot inject a header`() {
        val body = uploadMultipart("\u00e9\r\nX-Evil: 1.pdf", "{}", "x".toRequestBody(null))
        assertFalse(Buffer().also { body.writeTo(it) }.readUtf8().contains("\r\nX-Evil"))
    }

    @Test(timeout = 20_000)
    fun `a document that cannot be opened is an error about the document`(): Unit = runBlocking {
        val server = httpServer { exchange -> exchange.answer(201, "{}") }
        try {
            val revoked = UploadSource("essay.pdf", "application/pdf", 3L) { throw SecurityException("grant revoked") }
            val broken = streamSource("scan.pdf", 3L) {
                object : InputStream() {
                    override fun read(): Int = throw IOException("pipe broke")
                }
            }
            for (bad in listOf(revoked, broken)) {
                val result = client().upload(target(server.address.port), bad, "{}") { }
                val failure = (result as ApiResult.Err).failure
                assertTrue("$failure", failure is PharosFailure.SourceUnreadable)
                assertEquals(bad.fileName, (failure as PharosFailure.SourceUnreadable).fileName)
            }
        } finally { server.stop(0) }
    }

    @Test
    fun `an upload body is one-shot, survives a bad type, and reports bytes when the size is unknown`() {
        val fractions = mutableListOf<Float>()
        val beats = mutableListOf<Long>()
        val bytes = ByteArray(600 * 1024)
        val unknownSize = source("scan.pdf", bytes, sizeBytes = -1L)
        val body = unknownSize.toRequestBody({ beats += it }) { fractions += it }
        assertTrue(body.isOneShot())
        assertEquals(-1L, body.contentLength())
        body.writeTo(Buffer())
        assertEquals(bytes.size.toLong(), beats.last())
        assertEquals(1f, fractions.last(), 0f)
        assertTrue(fractions.size > 1 && fractions.dropLast(1).all { it == UnknownUploadFraction })

        val badType = UploadSource("a.bin", "not a type", 1L) { throw IllegalStateException() }.toRequestBody { }
        assertEquals("application/octet-stream", badType.contentType().toString())
    }

    // ------------------------------------------------------------------ which half timed out --

    @Test(timeout = 30_000)
    fun `a timeout after the whole body was sent is not a write timeout`(): Unit = runBlocking {
        RawServer { socket ->
            readRequest(socket.getInputStream().buffered())
            Thread.sleep(10_000)
        }.start().use { server ->
            val http = OkHttpClient.Builder().readTimeout(700, TimeUnit.MILLISECONDS).build()
            val fractions = CopyOnWriteArrayList<Float>()
            val result = client(http).upload(target(server.port), source("essay.pdf", ByteArray(5_000)), "{}") { fractions += it }
            assertEquals(PharosFailure.Timeout(writePhase = false), (result as ApiResult.Err).failure)
            assertEquals("1f marks the moment everything was sent", listOf(1f), fractions.toList())
        }
    }

    @Test(timeout = 30_000)
    fun `a timeout while the body is stuck is a write timeout`(): Unit = runBlocking {
        RawServer { Thread.sleep(20_000) }.start().use { server ->
            val http = OkHttpClient.Builder()
                .writeTimeout(700, TimeUnit.MILLISECONDS).readTimeout(5, TimeUnit.SECONDS).build()
            // Far more than the socket buffers on both ends can absorb.
            val size = 256L * 1024 * 1024
            val endless = streamSource("scan.pdf", size) {
                object : InputStream() {
                    override fun read(): Int = 0
                    override fun read(b: ByteArray, off: Int, len: Int): Int = len
                }
            }
            val fractions = CopyOnWriteArrayList<Float>()
            val result = client(http).upload(target(server.port), endless, "{}") { fractions += it }
            assertEquals(PharosFailure.Timeout(writePhase = true), (result as ApiResult.Err).failure)
            assertFalse(fractions.contains(1f))
        }
    }

    // ------------------------------------------------------------------ mapping and cancellation --

    @Test
    fun `transport exceptions map to what actually happened`() {
        fun failure(e: IOException) = e.toPharosFailure(writePhase = false)
        assertEquals(PharosFailure.Timeout(false), failure(InterruptedIOException("timeout")))
        assertEquals(PharosFailure.Timeout(false), failure(SocketTimeoutException("Read timed out")))
        assertEquals(PharosFailure.Offline, failure(SSLException("Read error: Connection reset by peer")))
        assertEquals(PharosFailure.Offline, failure(IOException("unexpected end of stream on http://example/...")))
        assertTrue(failure(SSLPeerUnverifiedException("wrong host")) is PharosFailure.TlsFailed)
        assertTrue(failure(SSLHandshakeException("protocol_version")) is PharosFailure.TlsFailed)
        val untrusted = SSLHandshakeException("untrusted").apply {
            initCause(UntrustedCertificateException("print.example.edu", "AA:BB", "CN=example", null))
        }
        assertEquals(PharosFailure.TlsNotTrusted("print.example.edu", "AA:BB", "CN=example"), failure(untrusted))
    }

    @Test
    fun `only a real fingerprint can be approved`() {
        assertTrue(List(32) { "0F" }.joinToString(":").isSha256Fingerprint())
        assertFalse("unavailable".isSha256Fingerprint())
        assertFalse("".isSha256Fingerprint())
    }

    @Test(timeout = 20_000)
    fun `cancelling the caller propagates instead of becoming a failure`(): Unit = runBlocking {
        RawServer { Thread.sleep(10_000) }.start().use { server ->
            var outcome: Any? = null
            val job = launch {
                outcome = try { client().settings(target(server.port)) } catch (e: CancellationException) {
                    outcome = e
                    throw e
                }
            }
            delay(300)
            withTimeout(5_000) { job.cancelAndJoin() }
            assertTrue("$outcome", outcome is CancellationException)
        }
    }
}

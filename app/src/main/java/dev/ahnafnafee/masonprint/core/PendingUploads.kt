package dev.ahnafnafee.masonprint.core

import android.app.Application
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.ahnafnafee.masonprint.data.model.PharosJson
import dev.ahnafnafee.masonprint.data.net.UploadSource
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * Documents handed to the app that have not been confirmed in the queue yet.
 *
 * Written at receipt, while a share grant is certainly valid, and kept on disk, so a document
 * survives sign-in and process death and a retry can reopen it. Share grants cannot be persisted,
 * so shared bytes are copied into private storage; picker grants can, so those stay references.
 *
 * These are someone's documents: they live outside backup, are bounded by [PendingLimits], and are
 * wiped on sign-out by [AppGraph.forgetSession].
 */
class PendingUploads internal constructor(
    locate: () -> File,
    private val documents: DocumentAccess,
    private val io: CoroutineDispatcher,
    private val limits: PendingLimits = PendingLimits(),
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    constructor(app: Application, io: CoroutineDispatcher = Dispatchers.IO) :
        this({ File(app.noBackupFilesDir, "pending-uploads") }, AndroidDocuments(app), io)

    @Serializable
    data class Item(
        val id: String,
        val name: String,
        val mimeType: String,
        val sizeBytes: Long,
        /** A persisted picker grant; null for a copied share. */
        val uri: String? = null,
        /** The private copy's file name; null for a picker reference. */
        val file: String? = null,
        val addedAt: Long,
        /** Already given to Session once; only an explicit retry sends it again. */
        val handedOver: Boolean = false,
    )

    /** [failed] holds the names of the documents that could not be kept. */
    class AddResult(val added: Int, val failed: List<String>)

    // Lazy: resolving the directory touches the disk.
    private val dir: File by lazy(locate)
    private val index: File get() = File(dir, "index.json")
    private val serializer = ListSerializer(Item.serializer())

    private val lock = Mutex()
    private var loaded = false

    /** Bumped by [clear], so a copy that began before sign-out cannot be kept after it. */
    @Volatile private var epoch = 0

    private val _items = MutableStateFlow<List<Item>>(emptyList())

    /** Empty until [restore] (or any other suspend call) has read the disk. */
    val items: StateFlow<List<Item>> = _items.asStateFlow()

    /** Not yet handed to Session. */
    val fresh: List<Item> get() = _items.value.filterNot { it.handedOver }

    /** Read the queue back, dropping expired documents and leftovers of interrupted copies. */
    suspend fun restore(): Unit = withContext(io) {
        lock.withLock {
            ensureLoaded()
            expire()
        }
    }

    suspend fun add(uris: List<Uri>, fromPicker: Boolean): AddResult =
        addAddresses(uris.map { it.toString() }, fromPicker)

    internal suspend fun addAddresses(uris: List<String>, fromPicker: Boolean): AddResult = withContext(io) {
        val started = lock.withLock {
            ensureLoaded()
            expire()
            epoch
        }
        val failed = mutableListOf<String>()
        var added = 0
        for (uri in uris.distinct()) {
            // The same picker file, still waiting for its first send.
            if (_items.value.any { it.uri == uri && !it.handedOver }) continue
            val refused = receive(uri, fromPicker, started)
            if (refused == null) added++ else failed += refused
        }
        AddResult(added, failed)
    }

    /** Re-openable sources for [ids], or for every fresh item. */
    fun sources(ids: Collection<String>? = null): List<UploadSource> =
        _items.value.unexpired(now(), limits)
            .filter { if (ids == null) !it.handedOver else it.id in ids }
            .map(::toSource)

    suspend fun markHandedOver(ids: Collection<String>): Unit = withContext(io) {
        lock.withLock {
            ensureLoaded()
            val next = _items.value.map { if (it.id in ids) it.copy(handedOver = true) else it }
            save(next)
            _items.value = next
        }
    }

    /** Forget these documents and delete their copies. */
    suspend fun remove(ids: Collection<String>) {
        if (ids.isEmpty()) return
        withContext(io) {
            lock.withLock {
                ensureLoaded()
                drop(_items.value.filter { it.id in ids })
            }
        }
    }

    /** Sign-out: every copy, reference and half-finished copy goes. */
    suspend fun clear(): Unit = withContext(io) {
        lock.withLock {
            ensureLoaded()
            epoch += 1
            val gone = _items.value
            _items.value = emptyList()
            dir.listFiles()?.forEach { it.delete() }
            gone.forEach { item -> item.uri?.let(documents::releaseGrant) }
        }
    }

    /**
     * Keep one document. Null on success, otherwise the name to report. Runs outside [lock]: a
     * provider that stalls mid-read must not hold up sign-out.
     */
    private suspend fun receive(uri: String, fromPicker: Boolean, started: Int): String? {
        val info = documents.describe(uri) ?: return "document"
        val id = UUID.randomUUID().toString()
        val copy = if (fromPicker && documents.persistGrant(uri)) null else File(dir, id)
        var kept = false
        try {
            val size = if (copy == null) info.sizeBytes else copyTo(copy, uri, info.sizeBytes, started)
            if (size != null) {
                val item = Item(
                    id = id,
                    name = info.name,
                    mimeType = info.mimeType,
                    sizeBytes = size,
                    uri = if (copy == null) uri else null,
                    file = copy?.name,
                    addedAt = now(),
                )
                kept = lock.withLock { epoch == started && admit(item) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The message can carry the document's address, so only the type is logged.
            MpLog.warn("share", "a document could not be kept (${e.javaClass.simpleName})")
        } finally {
            if (!kept) {
                if (copy != null) copy.delete() else releaseUnused(uri)
            }
        }
        return if (kept) null else info.name
    }

    /** Bytes copied, or null when the limits or a sign-out stopped it. */
    private suspend fun copyTo(dest: File, uri: String, declared: Long, started: Int): Long? {
        val budget = minOf(
            limits.maxFileBytes,
            limits.maxTotalBytes - _items.value.copiedBytes(),
            dir.usableSpace - limits.freeSpaceMarginBytes,
        )
        if (budget <= 0 || declared > budget) return null
        val context = currentCoroutineContext()
        var total = 0L
        documents.open(uri).use { input ->
            dest.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    context.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (epoch != started || total > budget) return null
                    output.write(buffer, 0, n)
                }
            }
        }
        return total
    }

    private fun toSource(item: Item): UploadSource {
        val opener: () -> ParcelFileDescriptor = {
            if (item.file != null) {
                ParcelFileDescriptor.open(File(dir, item.file), ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                documents.openDescriptor(item.uri.orEmpty())
            }
        }
        return UploadSource(
            fileName = item.name,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            pendingId = item.id,
            opener = opener,
        )
    }

    // -- Everything below runs under [lock], on [io] ---------------------------------

    private fun ensureLoaded() {
        if (loaded) return
        dir.mkdirs()
        val stored = runCatching { PharosJson.decodeFromString(serializer, index.readText()) }
            .getOrDefault(emptyList())
            .filter { it.file == null || File(dir, it.file).isFile }
        // A process death mid-copy leaves a file the index never mentions.
        val known = stored.mapNotNull { it.file }.toSet() + index.name
        dir.listFiles()?.forEach { if (it.name !in known) it.delete() }
        _items.value = stored
        loaded = true
    }

    private fun admit(item: Item): Boolean {
        if (!limits.admits(_items.value, item)) return false
        val next = _items.value + item
        if (!save(next)) return false
        _items.value = next
        return true
    }

    private fun expire() = drop(_items.value - _items.value.unexpired(now(), limits).toSet())

    private fun drop(gone: List<Item>) {
        if (gone.isEmpty()) return
        val next = _items.value - gone.toSet()
        save(next)
        _items.value = next
        for (item in gone) {
            item.file?.let { File(dir, it).delete() }
            item.uri?.let(::releaseUnused)
        }
    }

    private fun releaseUnused(uri: String) {
        if (_items.value.none { it.uri == uri }) documents.releaseGrant(uri)
    }

    /** Temp + rename, so a process death mid-write cannot lose the documents already kept. */
    private fun save(items: List<Item>): Boolean = runCatching {
        val tmp = File(dir, "index.json.tmp")
        tmp.writeText(PharosJson.encodeToString(serializer, items))
        Files.move(tmp.toPath(), index.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }.isSuccess
}

/** How much of other people's documents this app is willing to hold, and for how long. */
internal data class PendingLimits(
    val maxItems: Int = 50,
    val maxFileBytes: Long = 200L * 1024 * 1024,
    val maxTotalBytes: Long = 400L * 1024 * 1024,
    val maxAgeMs: Long = 24L * 60 * 60 * 1000,
    val freeSpaceMarginBytes: Long = 50L * 1024 * 1024,
) {
    fun admits(items: List<PendingUploads.Item>, candidate: PendingUploads.Item): Boolean =
        items.size < maxItems && (items + candidate).copiedBytes() <= maxTotalBytes
}

/** Picker references cost no storage here, so only copies count. */
internal fun List<PendingUploads.Item>.copiedBytes(): Long =
    sumOf { if (it.file != null) it.sizeBytes else 0L }

/** `abs`, so a clock set back does not keep a document forever. */
internal fun List<PendingUploads.Item>.unexpired(now: Long, limits: PendingLimits): List<PendingUploads.Item> =
    filter { abs(now - it.addedAt) <= limits.maxAgeMs }

/** The content-provider calls [PendingUploads] needs, by address, so its logic runs on the JVM. */
internal interface DocumentAccess {
    class Info(val name: String, val mimeType: String, val sizeBytes: Long)

    /** Null when the document cannot be opened at all. */
    fun describe(uri: String): Info?
    fun open(uri: String): InputStream
    fun openDescriptor(uri: String): ParcelFileDescriptor

    /** False when the provider offers no persistable grant. */
    fun persistGrant(uri: String): Boolean
    fun releaseGrant(uri: String)
}

private class AndroidDocuments(private val app: Application) : DocumentAccess {
    override fun describe(uri: String): DocumentAccess.Info? = runCatching {
        val parsed = Uri.parse(uri)
        // A `file:` address from another app could point into this app's own private storage.
        if (parsed.scheme != ContentResolver.SCHEME_CONTENT) return null
        UploadFactory.fromUri(app, parsed)?.let { DocumentAccess.Info(it.fileName, it.mimeType, it.sizeBytes) }
    }.getOrNull()

    override fun open(uri: String): InputStream =
        app.contentResolver.openInputStream(Uri.parse(uri)) ?: throw FileNotFoundException("The document is gone")

    override fun openDescriptor(uri: String): ParcelFileDescriptor =
        app.contentResolver.openFileDescriptor(Uri.parse(uri), "r") ?: throw FileNotFoundException("The document is gone")

    override fun persistGrant(uri: String): Boolean = runCatching {
        app.contentResolver.takePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }.isSuccess

    override fun releaseGrant(uri: String) {
        runCatching {
            app.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}

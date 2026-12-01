package com.thluozw.netbootEX.data

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import com.thluozw.netbootEX.lan.LanPath
import com.thluozw.netbootEX.lan.LanSourceException
import com.thluozw.netbootEX.lan.LanSources
import com.thluozw.netbootEX.lan.LanTarget
import com.thluozw.netbootEX.lan.RemoteSource
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

data class ImportProgress(val bytes: Long, val total: Long, val verifying: Boolean = false)

@Singleton
class IsoRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    database: AppDatabase,
    private val driverRepository: DriverRepository,
) {
    private val dao = database.isoDao()
    private val isoDirectory = File(context.filesDir, "iso")
    private val recoveryMutex = Mutex()
    private var recovered = false
    private val mutableImportProgress = MutableStateFlow<Map<String, ImportProgress>>(emptyMap())
    val importProgress = mutableImportProgress.asStateFlow()

    fun observeAll(): Flow<List<IsoAssetEntity>> = dao.observeAll()

    /** A SAF source is not retained: an interrupted copy is explicitly retryable by selecting it again. */
    suspend fun recoverInterruptedImports() = recoveryMutex.withLock {
        if (recovered) return@withLock
        withContext(Dispatchers.IO) {
            for (asset in dao.interruptedImports()) {
                val finalFile = File(asset.filePath)
                val temporary = File(asset.filePath + ".importing")
                try {
                    if (finalFile.isFile) {
                        if (asset.fileSize > 0 && finalFile.length() != asset.fileSize) throw IOException("size_mismatch")
                        UsbMediaLayout.requireIso(finalFile)
                        val coroutine = currentCoroutineContext()
                        val hash = sha256(finalFile, { coroutine.ensureActive() })
                        dao.complete(asset.id, IsoState.Ready, finalFile.length(), hash)
                    } else {
                        Files.deleteIfExists(temporary.toPath())
                        dao.setState(asset.id, IsoState.Failed)
                    }
                } catch (_: IOException) {
                    dao.setState(asset.id, IsoState.Failed)
                }
            }
        }
        recovered = true
    }

    suspend fun import(uri: Uri, onCreated: (String) -> Unit = {}): String = withContext(Dispatchers.IO) {
        val metadata = queryMetadata(uri)
        transfer(
            id = UUID.randomUUID().toString(),
            fileName = metadata.name.substringAfterLast('/').substringAfterLast('\\'),
            expectedSize = metadata.size,
            product = LocalProduct,
            source = "import",
            onCreated = onCreated,
            open = { context.contentResolver.openInputStream(uri) ?: throw IOException("source_unavailable") },
            reconnect = null,
        )
    }

    /**
     * Streams a remote image into the same private ISO slot as a SAF import.
     * [LanTarget.path] is the address the user picked; [remotePath] is the file inside it.
     */
    suspend fun importFromLan(
        target: LanTarget,
        remotePath: String,
        id: String = UUID.randomUUID().toString(),
        connections: Int = 4,
        onCreated: (String) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        val fileName = LanPath.name(remotePath)
        require(fileName.endsWith(".iso", ignoreCase = true)) { "not_iso" }
        var source: RemoteSource? = null
        try {
            source = LanSources.connect(target)
            val expectedSize = runCatching { source.size(remotePath) }.getOrDefault(-1L)
            transfer(
                id = id,
                fileName = fileName,
                expectedSize = expectedSize,
                product = LanProduct,
                source = target.source,
                onCreated = onCreated,
                open = { (source ?: throw LanSourceException(IoFailed)).open(remotePath) },
                // One reconnect+restart per import: LAN transports drop idle sockets far more often than SAF does.
                reconnect = {
                    runCatching { source?.close() }
                    source = LanSources.connect(target)
                },
                // A fresh source per segment: single-request round trips are latency bound.
                ranges = { offset ->
                    LanSources.connect(target).use { ranged -> ranged.openRange(remotePath, offset) }
                },
                connections = connections,
            )
        } finally {
            runCatching { source?.close() }
        }
    }

    private suspend fun transfer(
        id: String,
        fileName: String,
        expectedSize: Long,
        product: String,
        source: String,
        onCreated: (String) -> Unit,
        open: suspend () -> InputStream,
        reconnect: (suspend () -> Unit)?,
        ranges: (suspend (Long) -> InputStream)? = null,
        connections: Int = 1,
    ): String {
        recoverInterruptedImports()
        isoDirectory.mkdirs()
        require(expectedSize != 0L) { "empty_source" }
        if (expectedSize > 0) require(availableBytes() > expectedSize) { "insufficient_storage" }
        // Importing the same file twice must not produce a second copy.
        if (expectedSize > 0 && dao.readyByNameAndSize(fileName, expectedSize) != null) {
            throw IllegalArgumentException("image_already_exists")
        }
        val finalFile = File(isoDirectory, "$id.iso")
        val temporaryFile = File(isoDirectory, "$id.iso.importing")
        dao.upsert(
            IsoAssetEntity(
                id = id,
                product = product,
                edition = "",
                language = "",
                architecture = "",
                source = source,
                fileName = fileName,
                filePath = finalFile.absolutePath,
                fileSize = expectedSize.coerceAtLeast(0),
                sha256 = "",
                createdAt = System.currentTimeMillis(),
                state = IsoState.Importing,
            ),
        )
        onCreated(id)
        val coroutine = currentCoroutineContext()
        var lastProgress = 0L
        fun report(bytes: Long, total: Long, verifying: Boolean = false) {
            val now = System.nanoTime()
            if (bytes == 0L || bytes == total || now - lastProgress >= 250_000_000L) {
                mutableImportProgress.update { it + (id to ImportProgress(bytes, total, verifying)) }
                lastProgress = now
            }
        }
        suspend fun discardIncomplete() = withContext(NonCancellable) {
            if (!finalFile.exists()) {
                try { Files.deleteIfExists(temporaryFile.toPath()) } finally { dao.setState(id, IsoState.Failed) }
            }
        }
        try {
            report(0, expectedSize)
            var retried = false
            var parallelDone = false
            if (ranges != null && expectedSize > 0 && connections > 1) {
                parallelDone = try {
                    copyParallel(temporaryFile, expectedSize, connections.coerceAtMost(MaxConnections), coroutine, ranges) { bytes, total ->
                        report(bytes, total)
                    }
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IOException) {
                    // Some servers refuse concurrent sessions or handles; one stream always works.
                    Files.deleteIfExists(temporaryFile.toPath())
                    report(0, expectedSize)
                    false
                }
            }
            if (!parallelDone) while (true) {
                try {
                    copy(open(), temporaryFile, expectedSize, coroutine) { bytes, total -> report(bytes, total) }
                    break
                } catch (error: IOException) {
                    // Validation failures happen after this loop; anything here is a transport or storage fault.
                    if (retried || reconnect == null) throw error
                    retried = true
                    Files.deleteIfExists(temporaryFile.toPath())
                    reconnect.invoke()
                    report(0, expectedSize)
                }
            }
            if (temporaryFile.length() == 0L) throw IOException("empty_source")
            if (expectedSize > 0 && temporaryFile.length() != expectedSize) {
                throw IOException("size_mismatch")
            }
            UsbMediaLayout.requireIso(temporaryFile)
            report(0, temporaryFile.length(), true)
            val sha256 = sha256(temporaryFile, { coroutine.ensureActive() }) { bytes, total -> report(bytes, total, true) }
            // Same bytes under a different name still counts as the same image.
            val sameImage = dao.readyBySha(sha256)
            if (sameImage != null && sameImage.id != id) {
                withContext(NonCancellable) {
                    Files.deleteIfExists(temporaryFile.toPath())
                    dao.deleteIfIdle(id)
                }
                throw IllegalArgumentException("image_already_exists")
            }
            coroutine.ensureActive()
            // Finish the DB commit after publication; startup reconciles process death.
            withContext(NonCancellable) {
                Files.move(temporaryFile.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
                dao.complete(id, IsoState.Ready, finalFile.length(), sha256)
            }
            return id
        } catch (cancelled: CancellationException) {
            discardIncomplete()
            throw cancelled
        } catch (error: IOException) {
            discardIncomplete()
            throw error
        } catch (error: SecurityException) {
            discardIncomplete()
            throw error
        } finally {
            mutableImportProgress.update { it - id }
        }
    }

    /**
     * Segmented copy for LAN sources. One connection per segment is what turns 6 MiB/s into
     * tens of MiB/s: each request is a round trip, so only parallel streams fill the link.
     */
    private suspend fun copyParallel(
        target: File,
        total: Long,
        connections: Int,
        coroutine: CoroutineContext,
        openRange: suspend (Long) -> InputStream,
        report: (Long, Long) -> Unit,
    ) = coroutineScope {
        RandomAccessFile(target, "rw").use { it.setLength(total) }
        val chunk = total / connections
        val progress = AtomicLong(0)
        (0 until connections).map { index ->
            launch(Dispatchers.IO) {
                val start = index * chunk
                val end = if (index == connections - 1) total else start + chunk
                var attempt = 0
                var written = 0L
                while (true) {
                    try {
                        FileChannel.open(target.toPath(), StandardOpenOption.WRITE).use { channel ->
                            openRange(start).use { input ->
                                val buffer = ByteArray(BufferSize)
                                var position = start
                                while (position < end) {
                                    coroutine.ensureActive()
                                    val want = minOf(buffer.size.toLong(), end - position).toInt()
                                    val read = input.read(buffer, 0, want)
                                    if (read < 0) throw IOException("source_unavailable")
                                    var consumed = 0
                                    while (consumed < read) {
                                        consumed += channel.write(ByteBuffer.wrap(buffer, consumed, read - consumed), position + consumed)
                                    }
                                    position += read
                                    written += read
                                    report(progress.addAndGet(read.toLong()), total)
                                }
                            }
                        }
                        return@launch
                    } catch (error: IOException) {
                        // One reconnect per segment; rewind this segment's byte accounting.
                        if (attempt++ >= 1) throw error
                        progress.addAndGet(-written)
                        written = 0L
                    }
                }
            }
        }.joinAll()
    }

    private suspend fun copy(
        input: InputStream,
        target: File,
        total: Long,
        coroutine: CoroutineContext,
        report: (Long, Long) -> Unit,
    ) {
        input.use { stream ->
            target.outputStream().use { output ->
                val buffer = ByteArray(BufferSize)
                var copied = 0L
                while (true) {
                    coroutine.ensureActive()
                    val count = stream.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    copied += count
                    report(copied, total)
                }
                output.fd.sync()
            }
        }
    }

    suspend fun delete(id: String): Boolean = withContext(Dispatchers.IO) {
        val asset = dao.find(id) ?: return@withContext true
        if (asset.state in setOf(IsoState.Downloading, IsoState.Verifying, IsoState.Importing)) {
            return@withContext false
        }
        driverRepository.delete(id)
        val file = File(asset.filePath)
        for (suffix in listOf(".part", ".importing")) {
            Files.deleteIfExists(File(asset.filePath + suffix).toPath())
        }
        if (asset.sha256.matches(Regex("[a-fA-F0-9]{64}"))) {
            val media = File(isoDirectory, "media")
            if (java.nio.file.Files.isSymbolicLink(media.toPath())) throw IOException("media_not_regular")
            for (cached in media.listFiles().orEmpty().filter { it.name.startsWith(asset.sha256.lowercase() + "-") }) {
                if (Files.isSymbolicLink(cached.toPath())) throw IOException("media_not_regular")
                if (!cached.deleteRecursively()) return@withContext false
            }
        }
        if (file.exists() && !file.delete()) {
            return@withContext false
        }
        dao.deleteIfIdle(id) > 0
    }

    suspend fun volumeLabel(id: String): String? = withContext(Dispatchers.IO) {
        val asset = dao.find(id)?.takeIf { it.state == IsoState.Ready } ?: return@withContext null
        try {
            val file = File(asset.filePath)
            if (Files.isSymbolicLink(file.toPath()) || file.canonicalFile.parentFile != isoDirectory.canonicalFile || !file.isFile) return@withContext null
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                NativeMedia.volumeLabel(it.fd)?.trim()?.takeIf { label -> label.isNotEmpty() }
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun managedDirectory(): File = isoDirectory

    fun availableBytes(): Long {
        isoDirectory.mkdirs()
        val storage = context.getSystemService(StorageManager::class.java)
        return storage.getAllocatableBytes(storage.getUuidForPath(isoDirectory))
    }

    private fun queryMetadata(uri: Uri): SourceMetadata {
        var name = "imported.iso"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0) name = cursor.getString(nameIndex) ?: name
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
            }
        }
        if (!name.endsWith(".iso", ignoreCase = true)) {
            throw IllegalArgumentException("not_iso")
        }
        if (size < 0) {
            size = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
        }
        return SourceMetadata(name, size)
    }

    private data class SourceMetadata(val name: String, val size: Long)

    companion object {
        private const val BufferSize = 256 * 1024
        private const val MaxConnections = 8
        private const val LocalProduct = "Local ISO"
        private const val LanProduct = "LAN ISO"
        private const val IoFailed = "lan_io_failed"

        fun sha256(file: File, checkCancelled: () -> Unit = {}, progress: (Long, Long) -> Unit = { _, _ -> }): String {
            val digest = MessageDigest.getInstance("SHA-256")
            var processed = 0L
            val total = file.length()
            FileInputStream(file).buffered(BufferSize).use { input ->
                val buffer = ByteArray(BufferSize)
                while (true) {
                    checkCancelled()
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    processed += read
                    progress(processed, total)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

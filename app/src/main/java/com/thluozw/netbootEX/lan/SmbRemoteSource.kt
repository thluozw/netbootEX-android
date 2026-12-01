package com.thluozw.netbootEX.lan

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/**
 * SMB2/3 through smbj. Chosen after measuring both clients against the same share:
 * jcifs-ng 6.1 MiB/s, smbj 39.7 MiB/s on a single connection (native Windows client 92.9 MiB/s).
 * smbj issues large reads per round trip, which is where jcifs-ng loses the throughput.
 */
internal class SmbRemoteSource(private val target: LanTarget) : RemoteSource {
    private var handle: SmbHandle? = null
    private var transferFile: File? = null
    private var transferStream: InputStream? = null

    override fun list(directory: String): List<RemoteEntry> = guard {
        val path = pathOf(directory)
        handle().share.list(path).mapNotNull { info ->
            val name = info.fileName?.trimEnd('/', '\\')
            if (name.isNullOrEmpty() || name == "." || name == "..") return@mapNotNull null
            val isDirectory = info.fileAttributes and FileAttributeDirectory != 0L
            RemoteEntry(name, isDirectory, if (isDirectory) 0L else info.endOfFile)
        }.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override fun size(path: String): Long = guard {
        handle().share.getFileInformation(pathOf(path), FileStandardInformation::class.java).endOfFile
    }

    override fun open(path: String): InputStream = guard {
        closeTransfer()
        val file = handle().share.openFile(pathOf(path), ReadAccess, null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)
        val stream = file.inputStream
        transferFile = file
        transferStream = stream
        stream
    }

    /** Each range reader owns a connection so parallel segments do not queue on one transport. */
    override fun openRange(path: String, offset: Long): InputStream {
        val independent = try {
            SmbHandle.open(target)
        } catch (error: IOException) {
            throw LanSourceException(classifySmbError(error), error)
        }
        val file = try {
            independent.share.openFile(pathOf(path), ReadAccess, null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)
        } catch (error: Exception) {
            independent.close()
            throw LanSourceException(classifySmbError(error), error)
        }
        return SmbRangeStream(file, independent, offset)
    }

    override fun close() {
        closeTransfer()
        handle?.close()
        handle = null
    }

    private fun closeTransfer() {
        runCatching { transferStream?.close() }
        runCatching { transferFile?.close() }
        transferStream = null
        transferFile = null
    }

    private fun handle(): SmbHandle = handle ?: SmbHandle.open(target).also { handle = it }

    private fun pathOf(path: String): String {
        val normalized = LanPath.normalize(LanProtocol.Smb, path)
        val share = LanPath.share(normalized)
        if (share.isEmpty()) throw LanSourceException(LanPath.ShareRequired)
        return normalized.removePrefix(share).trimStart('/')
    }

    private inline fun <T> guard(block: () -> T): T = try {
        block()
    } catch (error: LanSourceException) {
        throw error
    } catch (error: Exception) {
        throw LanSourceException(classifySmbError(error), error)
    }

    private companion object {
        const val FileAttributeDirectory = 0x10L
        val ReadAccess: Set<AccessMask> = EnumSet.of(AccessMask.GENERIC_READ)
    }
}

/** Stable error codes for the UI; smbj reports NT status codes instead of exceptions per case. */
private fun classifySmbError(error: Throwable): String = when (error) {
    is LanSourceException -> error.code
    is SMBApiException -> when (error.statusCode) {
        StatusLogonFailure, StatusAccessDenied -> "lan_auth_failed"
        StatusObjectNameNotFound, StatusObjectPathNotFound, StatusBadNetworkName -> "lan_not_found"
        else -> "lan_io_failed"
    }
    is SMBRuntimeException -> "lan_connect_failed"
    else -> "lan_io_failed"
}

private const val StatusLogonFailure = 0xC000006DL
private const val StatusAccessDenied = 0xC0000022L
private const val StatusObjectNameNotFound = 0xC0000034L
private const val StatusObjectPathNotFound = 0xC000003AL
private const val StatusBadNetworkName = 0xC00000CCL

/** One smbj client/session/share triple, closed together. */
private class SmbHandle(
    private val client: SMBClient,
    private val connection: Connection,
    private val session: Session,
    val share: DiskShare,
) : Closeable {
    override fun close() {
        runCatching { share.close() }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
    }

    companion object {
        fun open(target: LanTarget): SmbHandle {
            val shareName = LanPath.share(LanPath.normalize(LanProtocol.Smb, target.path))
            if (shareName.isEmpty()) throw LanSourceException(LanPath.ShareRequired)
            val config = SmbConfig.builder()
                .withTimeout(30, TimeUnit.SECONDS)
                .withSoTimeout(30, TimeUnit.SECONDS)
                .build()
            val client = SMBClient(config)
            var connection: Connection? = null
            var session: Session? = null
            try {
                connection = client.connect(target.host, target.port)
                // Anonymous shares only accept the built-in guest account on Windows servers.
                val user = target.username.ifBlank { "guest" }
                session = connection.authenticate(AuthenticationContext(user, target.password.toCharArray(), null))
                val share = session.connectShare(shareName) as? DiskShare ?: throw LanSourceException("lan_not_found")
                return SmbHandle(client, connection, session, share)
            } catch (error: Exception) {
                runCatching { session?.close() }
                runCatching { connection?.close() }
                runCatching { client.close() }
                if (error is LanSourceException) throw error
                throw LanSourceException(classifySmbError(error), error)
            }
        }
    }
}

/** Positional reader over an smbj file handle; closes the whole connection when closed. */
private class SmbRangeStream(
    private val file: File,
    private val owner: SmbHandle,
    offset: Long,
) : InputStream() {
    private var position = offset

    override fun read(): Int {
        val single = ByteArray(1)
        val read = read(single, 0, 1)
        return if (read <= 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val read = try {
            file.read(buffer, position, offset, length)
        } catch (error: IOException) {
            throw LanSourceException("lan_io_failed", error)
        }
        if (read <= 0) return -1
        position += read
        return read
    }

    override fun close() {
        runCatching { file.close() }
        owner.close()
    }
}

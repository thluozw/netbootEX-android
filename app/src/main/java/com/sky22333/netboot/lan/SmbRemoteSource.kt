package com.sky22333.netboot.lan

import java.io.IOException
import java.io.InputStream
import java.util.Properties
import jcifs.CIFSContext
import jcifs.CIFSException
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbException
import jcifs.smb.SmbFile

/** SMB2/SMB3 browsing and transfer through jcifs-ng; the context dies with the source. */
internal class SmbRemoteSource(private val target: LanTarget) : RemoteSource {
    private val context: CIFSContext = buildContext()
    private var transferFile: SmbFile? = null
    private var transferStream: InputStream? = null

    override fun list(directory: String): List<RemoteEntry> = guard {
        val path = pathOf(directory)
        val directoryFile = SmbFile(dirUrl(path), context)
        val children = try {
            directoryFile.listFiles() ?: emptyArray()
        } finally {
            directoryFile.close()
        }
        children.mapNotNull { child ->
            val name = child.name ?: return@mapNotNull null
            try {
                val childDirectory = child.isDirectory
                RemoteEntry(name.trimEnd('/'), childDirectory, if (childDirectory) 0L else child.length())
            } catch (_: SmbException) {
                RemoteEntry(name.trimEnd('/'), false, -1L)
            } finally {
                child.close()
            }
        }.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override fun size(path: String): Long = guard {
        val remote = SmbFile(url(pathOf(path)), context)
        try {
            if (remote.isDirectory) -1L else remote.length()
        } finally {
            remote.close()
        }
    }

    override fun open(path: String): InputStream = guard {
        closeTransfer()
        val remote = SmbFile(url(pathOf(path)), context)
        try {
            val stream = remote.getInputStream()
            transferFile = remote
            transferStream = stream
            stream
        } catch (error: IOException) {
            remote.close()
            throw error
        }
    }

    override fun close() {
        closeTransfer()
        try {
            context.close()
        } catch (_: CIFSException) {
        }
    }

    private fun closeTransfer() {
        try {
            transferStream?.close()
        } catch (_: IOException) {
        }
        transferFile?.close()
        transferStream = null
        transferFile = null
    }

    private fun pathOf(directory: String): String {
        val normalized = LanPath.normalize(LanProtocol.Smb, directory)
        if (normalized.isEmpty()) throw LanSourceException(LanPath.ShareRequired)
        return normalized
    }

    private fun buildContext(): CIFSContext {
        val properties = Properties().apply {
            setProperty("jcifs.smb.client.minVersion", "SMB202")
            setProperty("jcifs.smb.client.maxVersion", "SMB311")
            setProperty("jcifs.smb.client.responseTimeout", ResponseTimeoutMillis.toString())
            setProperty("jcifs.smb.client.connTimeout", ConnectTimeoutMillis.toString())
            setProperty("jcifs.smb.client.soTimeout", ResponseTimeoutMillis.toString())
        }
        val base = try {
            BaseContext(PropertyConfiguration(properties))
        } catch (error: CIFSException) {
            throw LanSourceException(ConnectFailed, error)
        }
        return if (target.username.isEmpty()) base else base.withCredentials(
            NtlmPasswordAuthenticator("", target.username, target.password),
        )
    }

    private fun dirUrl(path: String): String = url(path).let { if (it.endsWith("/")) it else "$it/" }

    private fun url(path: String): String {
        val encoded = path.trim('/').split('/').filter { it.isNotEmpty() }.joinToString("/") { encode(it) }
        return "smb://${target.host}:${target.port}/" + encoded
    }

    private fun encode(segment: String): String {
        val builder = StringBuilder(segment.length)
        for (byte in segment.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 0xFF
            val char = value.toChar()
            if (value < 0x80 && (char.isLetterOrDigit() || char in "-._~")) builder.append(char)
            else builder.append('%').append("%02X".format(value))
        }
        return builder.toString()
    }

    private inline fun <T> guard(block: () -> T): T = try {
        block()
    } catch (error: LanSourceException) {
        throw error
    } catch (error: SmbAuthException) {
        throw LanSourceException(AuthFailed, error)
    } catch (error: SmbException) {
        throw LanSourceException(classify(error), error)
    } catch (error: CIFSException) {
        throw LanSourceException(ConnectFailed, error)
    } catch (error: java.net.UnknownHostException) {
        throw LanSourceException(ConnectFailed, error)
    } catch (error: java.net.SocketException) {
        throw LanSourceException(ConnectFailed, error)
    } catch (error: IOException) {
        throw LanSourceException(IoFailed, error)
    }

    private fun classify(error: SmbException): String {
        val message = error.message.orEmpty().lowercase()
        return when {
            message.contains("logon") || message.contains("access_denied") || message.contains("status_logon_failure") -> AuthFailed
            message.contains("not found") || message.contains("object_name_not_found") || message.contains("bad_net_name") -> NotFound
            else -> IoFailed
        }
    }

    private companion object {
        const val ConnectTimeoutMillis = 15_000
        const val ResponseTimeoutMillis = 30_000
        const val ConnectFailed = "lan_connect_failed"
        const val AuthFailed = "lan_auth_failed"
        const val IoFailed = "lan_io_failed"
        const val NotFound = "lan_not_found"
    }
}

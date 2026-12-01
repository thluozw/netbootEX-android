package com.thluozw.netbootEX.lan

import java.io.IOException
import java.io.InputStream
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply

/** Plain FTP in passive binary mode; the control connection lives and dies with the source. */
internal class FtpRemoteSource(private val target: LanTarget) : RemoteSource {
    private val client = FTPClient()
    private var connected = false
    private var transferPending = false

    override fun list(directory: String): List<RemoteEntry> = guard {
        val path = LanPath.normalize(LanProtocol.Ftp, directory)
        client().listFiles(path).orEmpty().mapNotNull { file ->
            val name = file.name ?: return@mapNotNull null
            if (name == "." || name == "..") return@mapNotNull null
            RemoteEntry(name, file.isDirectory, if (file.isDirectory) 0L else file.size)
        }.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override fun size(path: String): Long = guard {
        val file: FTPFile? = client().mlistFile(LanPath.normalize(LanProtocol.Ftp, path))
        file?.size?.takeIf { it > 0 } ?: -1L
    }

    override fun open(path: String): InputStream = guard {
        closeTransfer()
        val stream = client().retrieveFileStream(LanPath.normalize(LanProtocol.Ftp, path))
            ?: throw LanSourceException(NotFound)
        transferPending = true
        stream
    }

    override fun close() {
        closeTransfer()
        if (connected) {
            try {
                client.logout()
            } catch (_: IOException) {
            }
            try {
                client.disconnect()
            } catch (_: IOException) {
            }
            connected = false
        }
    }

    private fun closeTransfer() {
        if (!transferPending) return
        transferPending = false
        try {
            client.completePendingCommand()
        } catch (_: IOException) {
        }
    }

    override fun openRange(path: String, offset: Long): InputStream {
        val local = connectClient()
        try {
            // REST offset: the server streams from the requested byte for this connection only.
            local.setRestartOffset(offset)
            val stream = local.retrieveFileStream(LanPath.normalize(LanProtocol.Ftp, path))
                ?: throw LanSourceException(NotFound)
            return RangeStream(stream, local)
        } catch (error: LanSourceException) {
            runCatching { local.disconnect() }
            throw error
        } catch (error: IOException) {
            runCatching { local.disconnect() }
            throw LanSourceException(IoFailed, error)
        }
    }

    /** Each range reader owns a control connection so REST offsets cannot collide. */
    private class RangeStream(
        private val delegate: InputStream,
        private val rangeClient: FTPClient,
    ) : java.io.FilterInputStream(delegate) {
        override fun close() {
            runCatching { delegate.close() }
            runCatching { rangeClient.completePendingCommand() }
            runCatching { rangeClient.logout() }
            runCatching { rangeClient.disconnect() }
        }
    }

    private fun connectClient(): FTPClient {
        val fresh = FTPClient()
        try {
            fresh.connectTimeout = ConnectTimeoutMillis
            fresh.defaultTimeout = ResponseTimeoutMillis
            fresh.connect(target.host, target.port)
            if (!FTPReply.isPositiveCompletion(fresh.replyCode)) throw LanSourceException(ConnectFailed)
            val user = target.username.ifBlank { "anonymous" }
            if (!fresh.login(user, target.password)) throw LanSourceException(AuthFailed)
            fresh.enterLocalPassiveMode()
            if (!fresh.setFileType(FTP.BINARY_FILE_TYPE)) throw LanSourceException(IoFailed)
            return fresh
        } catch (error: LanSourceException) {
            runCatching { fresh.disconnect() }
            throw error
        } catch (error: IOException) {
            runCatching { fresh.disconnect() }
            throw LanSourceException(ConnectFailed, error)
        }
    }

    private fun client(): FTPClient {
        if (connected) return client
        try {
            client.connectTimeout = ConnectTimeoutMillis
            client.defaultTimeout = ResponseTimeoutMillis
            client.connect(target.host, target.port)
            if (!FTPReply.isPositiveCompletion(client.replyCode)) {
                throw LanSourceException(ConnectFailed)
            }
            val user = target.username.ifBlank { "anonymous" }
            if (!client.login(user, target.password)) throw LanSourceException(AuthFailed)
            client.enterLocalPassiveMode()
            // Binary mode is mandatory: an ASCII transfer corrupts ISO payloads.
            if (!client.setFileType(FTP.BINARY_FILE_TYPE)) throw LanSourceException(IoFailed)
            connected = true
            return client
        } catch (error: LanSourceException) {
            disconnectQuietly()
            throw error
        } catch (error: IOException) {
            disconnectQuietly()
            throw LanSourceException(ConnectFailed, error)
        }
    }

    private fun disconnectQuietly() {
        try {
            client.disconnect()
        } catch (_: IOException) {
        }
        connected = false
    }

    private inline fun <T> guard(block: () -> T): T = try {
        block()
    } catch (error: LanSourceException) {
        throw error
    } catch (error: IOException) {
        throw LanSourceException(IoFailed, error)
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

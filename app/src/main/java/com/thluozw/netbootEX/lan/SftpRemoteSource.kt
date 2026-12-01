package com.thluozw.netbootEX.lan

import java.io.IOException
import java.io.InputStream
import java.util.Properties
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException

/** Password-authenticated SFTP through JSch; one session per source, closed with it. */
internal class SftpRemoteSource(private val target: LanTarget) : RemoteSource {
    private val jsch = JSch()
    private var session: Session? = null
    private var channel: ChannelSftp? = null
    private var transferStream: InputStream? = null

    override fun list(directory: String): List<RemoteEntry> = guard {
        val path = LanPath.normalize(LanProtocol.Sftp, directory)
        channel().ls(path).mapNotNull { entry ->
            val name = entry.filename ?: return@mapNotNull null
            if (name == "." || name == "..") return@mapNotNull null
            val attributes = entry.attrs
            RemoteEntry(name, attributes?.isDir == true, attributes?.size ?: -1L)
        }.sortedWith(compareByDescending<RemoteEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override fun size(path: String): Long = guard {
        channel().stat(LanPath.normalize(LanProtocol.Sftp, path)).size
    }

    override fun open(path: String): InputStream = guard {
        closeTransfer()
        val stream = channel().get(LanPath.normalize(LanProtocol.Sftp, path))
        transferStream = stream
        stream
    }

    override fun close() {
        closeTransfer()
        try {
            channel?.disconnect()
        } catch (_: RuntimeException) {
        }
        channel = null
        try {
            session?.disconnect()
        } catch (_: RuntimeException) {
        }
        session = null
    }

    private fun closeTransfer() {
        try {
            transferStream?.close()
        } catch (_: IOException) {
        }
        transferStream = null
    }

    override fun openRange(path: String, offset: Long): InputStream {
        val localSession = connectSession()
        val opened = try {
            (localSession.openChannel("sftp") as ChannelSftp).apply { connect(ConnectTimeoutMillis) }
        } catch (error: JSchException) {
            localSession.disconnect()
            throw LanSourceException(IoFailed, error)
        }
        val stream = try {
            opened.get(LanPath.normalize(LanProtocol.Sftp, path), null, offset)
        } catch (error: SftpException) {
            opened.disconnect()
            localSession.disconnect()
            throw LanSourceException(if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) NotFound else IoFailed, error)
        } catch (error: JSchException) {
            opened.disconnect()
            localSession.disconnect()
            throw LanSourceException(IoFailed, error)
        }
        return RangeStream(stream, opened, localSession)
    }

    /** One session per range reader: each stream carries its own connection. */
    private class RangeStream(
        private val delegate: InputStream,
        private val rangeChannel: ChannelSftp,
        private val rangeSession: Session,
    ) : java.io.FilterInputStream(delegate) {
        override fun close() {
            runCatching { delegate.close() }
            runCatching { rangeChannel.disconnect() }
            runCatching { rangeSession.disconnect() }
        }
    }

    private fun connectSession(): Session {
        if (target.username.isBlank()) throw LanSourceException(LanAddress.InvalidAddress)
        return try {
            jsch.getSession(target.username, target.host, target.port).apply {
                setPassword(target.password)
                // Android has no known-hosts store; the user typed this LAN address explicitly.
                setConfig("StrictHostKeyChecking", "no")
                setConfig(Properties().apply { put("PreferredAuthentications", "password,keyboard-interactive") })
                setTimeout(ResponseTimeoutMillis)
                connect(ConnectTimeoutMillis)
            }
        } catch (error: JSchException) {
            throw LanSourceException(classify(error), error)
        }
    }

    private fun channel(): ChannelSftp {
        channel?.let { if (it.isConnected) return it }
        val created = connectSession()
        session = created
        val opened = try {
            created.openChannel("sftp") as ChannelSftp
        } catch (error: JSchException) {
            throw LanSourceException(IoFailed, error)
        }
        try {
            opened.connect(ConnectTimeoutMillis)
        } catch (error: JSchException) {
            throw LanSourceException(IoFailed, error)
        }
        channel = opened
        return opened
    }

    private inline fun <T> guard(block: () -> T): T = try {
        block()
    } catch (error: LanSourceException) {
        throw error
    } catch (error: SftpException) {
        throw LanSourceException(if (error.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) NotFound else IoFailed, error)
    } catch (error: JSchException) {
        throw LanSourceException(classify(error), error)
    } catch (error: IOException) {
        throw LanSourceException(IoFailed, error)
    }

    private fun classify(error: JSchException): String {
        val message = error.message.orEmpty().lowercase()
        return when {
            message.contains("auth") || message.contains("password") -> AuthFailed
            message.contains("unknownhost") || message.contains("unknown host") ||
                message.contains("refused") || message.contains("timed out") || message.contains("timeout") -> ConnectFailed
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

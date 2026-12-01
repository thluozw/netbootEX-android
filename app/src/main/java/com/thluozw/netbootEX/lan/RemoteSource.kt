package com.thluozw.netbootEX.lan

import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/** Protocols the image importer can pull from; the scheme doubles as the persisted source tag. */
enum class LanProtocol(val scheme: String, val defaultPort: Int) {
    Smb("smb", 445),
    Sftp("sftp", 22),
    Ftp("ftp", 21),
    ;

    /** SMB paths start at a share, so the root itself has no listing. */
    val hasShareRoot: Boolean get() = this == Smb

    companion object {
        fun fromScheme(value: String): LanProtocol? = entries.firstOrNull { it.scheme.equals(value, ignoreCase = true) }

        fun fromWireValue(value: String): LanProtocol? = entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

/** One remote location. [password] only lives in memory; the saved row keeps it sealed. */
data class LanTarget(
    val protocol: LanProtocol,
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
    val path: String,
) {
    val source: String get() = "lan:" + protocol.scheme
}

data class RemoteEntry(val name: String, val isDirectory: Boolean, val size: Long) {
    val isImage: Boolean get() = !isDirectory && name.endsWith(".iso", ignoreCase = true)
}

/** Transport failure carrying a stable error code that the UI localizes. */
class LanSourceException(val code: String, cause: Throwable? = null) : IOException(code, cause)

interface RemoteSource : Closeable {
    /** Lists [directory]; an empty SMB path reports the share-missing code instead of guessing a share. */
    fun list(directory: String): List<RemoteEntry>

    /** Returns the byte length of a remote file, or -1 when the server cannot report it. */
    fun size(path: String): Long

    /** Opens [path] at offset 0 for a single streaming pass. */
    fun open(path: String): InputStream

    /**
     * Opens [path] starting at [offset]. Each call must build its own connection so callers can
     * run several range readers in parallel; single-request round trips are latency bound.
     */
    fun openRange(path: String, offset: Long): InputStream
}

object LanSources {
    fun connect(target: LanTarget): RemoteSource = when (target.protocol) {
        LanProtocol.Smb -> SmbRemoteSource(target)
        LanProtocol.Sftp -> SftpRemoteSource(target)
        LanProtocol.Ftp -> FtpRemoteSource(target)
    }
}

/** Address and path rules shared by the form, the browser and the persisted rows. */
object LanAddress {
    const val InvalidAddress = "lan_invalid_address"

    fun parse(input: String): LanTarget {
        val trimmed = input.trim()
        val separator = trimmed.indexOf("://")
        require(separator > 0) { InvalidAddress }
        val protocol = LanProtocol.fromScheme(trimmed.substring(0, separator)) ?: throw IllegalArgumentException(InvalidAddress)
        val remainder = trimmed.substring(separator + 3)
        require(remainder.isNotEmpty()) { InvalidAddress }
        val slash = remainder.indexOf('/')
        val authority = if (slash < 0) remainder else remainder.substring(0, slash)
        val rawPath = if (slash < 0) "" else remainder.substring(slash)
        require(authority.isNotEmpty()) { InvalidAddress }

        val at = authority.lastIndexOf('@')
        val userInfo = if (at >= 0) authority.substring(0, at) else ""
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        val colon = userInfo.indexOf(':')
        val username = if (colon >= 0) userInfo.substring(0, colon) else userInfo
        val password = if (colon >= 0) userInfo.substring(colon + 1) else ""

        // IPv6 literals arrive bracketed; the last colon of an unbracketed host is the port separator.
        val host: String
        val portPart: String
        if (hostPort.startsWith("[")) {
            val closing = hostPort.indexOf(']')
            require(closing > 0) { InvalidAddress }
            host = hostPort.substring(1, closing)
            val tail = hostPort.substring(closing + 1)
            portPart = if (tail.startsWith(":")) tail.substring(1) else ""
        } else {
            val lastColon = hostPort.lastIndexOf(':')
            host = if (lastColon >= 0) hostPort.substring(0, lastColon) else hostPort
            portPart = if (lastColon >= 0) hostPort.substring(lastColon + 1) else ""
        }
        require(host.isNotEmpty()) { InvalidAddress }
        val port = if (portPart.isEmpty()) protocol.defaultPort else portPart.toIntOrNull() ?: throw IllegalArgumentException(InvalidAddress)
        require(port in 1..65535) { InvalidAddress }

        return LanTarget(protocol, host, port, username, password, LanPath.normalize(protocol, rawPath))
    }

    /** Validates a form that was filled field by field rather than pasted as a URI. */
    fun build(protocol: LanProtocol, host: String, port: String, path: String, username: String, password: String): LanTarget {
        val cleanHost = host.trim()
        require(cleanHost.isNotEmpty()) { InvalidAddress }
        require(!cleanHost.contains('/') && !cleanHost.contains(' ')) { InvalidAddress }
        val parsedPort = if (port.isBlank()) protocol.defaultPort else port.trim().toIntOrNull() ?: throw IllegalArgumentException(InvalidAddress)
        require(parsedPort in 1..65535) { InvalidAddress }
        val normalized = LanPath.normalize(protocol, path)
        if (protocol.hasShareRoot) require(LanPath.share(normalized).isNotEmpty()) { "lan_share_required" } else require(normalized.startsWith("/")) { InvalidAddress }
        return LanTarget(protocol, cleanHost, parsedPort, username.trim(), password, normalized)
    }
}

object LanPath {
    const val ShareRequired = "lan_share_required"

    fun normalize(protocol: LanProtocol, rawPath: String): String {
        val segments = rawPath.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        val resolved = ArrayList<String>(segments.size)
        for (segment in segments) {
            if (segment == "..") {
                if (resolved.isNotEmpty()) resolved.removeAt(resolved.lastIndex)
            } else {
                resolved.add(segment)
            }
        }
        val joined = resolved.joinToString("/")
        return if (protocol.hasShareRoot) joined else "/" + joined
    }

    fun share(path: String): String = path.split('/').firstOrNull { it.isNotEmpty() }.orEmpty()

    fun name(path: String): String = path.substringAfterLast('/')

    fun child(parent: String, name: String): String = if (parent.isEmpty() || parent.endsWith("/")) parent + name else "$parent/$name"

    /** Returns null at the browse root so the UI hides the parent row. */
    fun parent(protocol: LanProtocol, path: String): String? {
        val normalized = normalize(protocol, path)
        if (protocol.hasShareRoot) {
            val share = share(normalized)
            if (share.isEmpty() || normalized == share) return null
            val parent = normalized.substringBeforeLast('/', "")
            return if (parent.isEmpty()) share else parent
        }
        if (normalized == "/") return null
        val parent = normalized.substringBeforeLast('/', "")
        return if (parent.isEmpty()) "/" else parent
    }
}

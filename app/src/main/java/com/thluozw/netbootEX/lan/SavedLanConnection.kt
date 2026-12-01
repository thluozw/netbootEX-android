package com.thluozw.netbootEX.lan

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A saved LAN address. The password only appears here sealed by [SecretBox]. */
@Serializable
data class SavedLanConnection(
    val id: String,
    val label: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val username: String,
    val path: String,
    val sealedPassword: String = "",
    val lastUsedAt: Long = 0L,
) {
    val target: LanTarget
        get() = LanTarget(LanProtocol.fromWireValue(protocol) ?: LanProtocol.Smb, host, port, username, "", path)

    val address: String get() = protocol + "://" + host + ":" + port + "/" + path.trimStart('/')

    val hasPassword: Boolean get() = sealedPassword.isNotEmpty()
}

internal object SavedLanConnections {
    private val json = Json { ignoreUnknownKeys = true }

    fun decode(raw: String): List<SavedLanConnection> =
        if (raw.isBlank()) emptyList() else runCatching { json.decodeFromString<List<SavedLanConnection>>(raw) }.getOrDefault(emptyList())

    fun encode(connections: List<SavedLanConnection>): String = json.encodeToString(connections)
}

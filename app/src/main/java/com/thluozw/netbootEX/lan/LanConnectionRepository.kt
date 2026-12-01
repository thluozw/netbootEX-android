package com.thluozw.netbootEX.lan

import com.thluozw.netbootEX.data.SettingsRepository
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Owns the saved LAN addresses: the settings JSON is the record, [SecretBox] seals the password. */
@Singleton
class LanConnectionRepository @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val secretBox: SecretBox,
) {
    val connections: Flow<List<SavedLanConnection>> =
        settingsRepository.lanConnectionsJson.map { SavedLanConnections.decode(it) }

    /** Saves or refreshes the entry for the same address; [keepPassword] false drops any stored secret. */
    suspend fun save(target: LanTarget, label: String, keepPassword: Boolean): SavedLanConnection {
        val sealed = if (keepPassword) secretBox.seal(target.password) else ""
        val current = snapshot()
        val existing = current.firstOrNull { it.matches(target) }
        val entry = SavedLanConnection(
            id = existing?.id ?: UUID.randomUUID().toString(),
            label = label.ifBlank { defaultLabel(target) },
            protocol = target.protocol.name,
            host = target.host,
            port = target.port,
            username = target.username,
            path = target.path,
            sealedPassword = sealed,
            lastUsedAt = System.currentTimeMillis(),
        )
        val updated = current.filterNot { it.id == entry.id } + entry
        settingsRepository.setLanConnectionsJson(SavedLanConnections.encode(updated))
        return entry
    }

    suspend fun touch(entry: SavedLanConnection) {
        val current = snapshot()
        if (current.none { it.id == entry.id }) return
        val updated = current.map { if (it.id == entry.id) it.copy(lastUsedAt = System.currentTimeMillis()) else it }
        settingsRepository.setLanConnectionsJson(SavedLanConnections.encode(updated))
    }

    suspend fun delete(id: String) {
        val updated = snapshot().filterNot { it.id == id }
        settingsRepository.setLanConnectionsJson(SavedLanConnections.encode(updated))
    }

    /** Password for [entry]: the sealed secret when present, otherwise empty. */
    fun password(entry: SavedLanConnection): String = secretBox.open(entry.sealedPassword)

    private suspend fun snapshot(): List<SavedLanConnection> = connections.first()

    private fun defaultLabel(target: LanTarget): String = target.host + target.path.takeIf { it.isNotEmpty() }?.let { "/" + it.trimStart('/') }.orEmpty()

    private fun SavedLanConnection.matches(target: LanTarget): Boolean =
        protocol.equals(target.protocol.name, ignoreCase = true) &&
            host.equals(target.host, ignoreCase = true) &&
            port == target.port &&
            username == target.username &&
            path == target.path
}

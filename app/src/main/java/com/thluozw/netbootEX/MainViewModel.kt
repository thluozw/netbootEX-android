package com.thluozw.netbootEX

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.thluozw.netbootEX.data.AppDatabase
import com.thluozw.netbootEX.data.AppSettings
import com.thluozw.netbootEX.data.BootMode
import com.thluozw.netbootEX.data.BootProfileEntity
import com.thluozw.netbootEX.data.IsoArchitecture
import com.thluozw.netbootEX.data.IsoLanguage
import com.thluozw.netbootEX.data.IsoRepository
import com.thluozw.netbootEX.data.IsoState
import com.thluozw.netbootEX.data.IsoRequest
import com.thluozw.netbootEX.data.PxeFileRepository
import com.thluozw.netbootEX.data.isBootFileUsable
import com.thluozw.netbootEX.data.SettingsRepository
import com.thluozw.netbootEX.data.WimbootRepository
import com.thluozw.netbootEX.data.WindowsVersion
import com.thluozw.netbootEX.data.RuntimeEventEntity
import com.thluozw.netbootEX.download.DownloadRepository
import com.thluozw.netbootEX.download.DownloadService
import com.thluozw.netbootEX.lan.LanBrowseState
import com.thluozw.netbootEX.lan.LanConnectionRepository
import com.thluozw.netbootEX.lan.LanImportService
import com.thluozw.netbootEX.lan.LanSourceException
import com.thluozw.netbootEX.lan.LanSources
import com.thluozw.netbootEX.lan.LanTarget
import com.thluozw.netbootEX.lan.RemoteEntry
import com.thluozw.netbootEX.lan.SavedLanConnection
import com.thluozw.netbootEX.runtime.DhcpPoolAllocator
import com.thluozw.netbootEX.runtime.NetworkAdapter
import com.thluozw.netbootEX.runtime.RuntimeRepository
import com.thluozw.netbootEX.runtime.RuntimeService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class MainViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val settingsRepository: SettingsRepository,
    private val lanConnectionRepository: LanConnectionRepository,
    private val isoRepository: IsoRepository,
    private val wimbootRepository: WimbootRepository,
    private val pxeFileRepository: PxeFileRepository,
    private val downloadRepository: DownloadRepository,
    private val runtimeRepository: RuntimeRepository,
) : ViewModel() {
    val settings = settingsRepository.settings.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings())
    val assets = isoRepository.observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val downloads = downloadRepository.observeTasks().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val networkAdapters = runtimeRepository.observeInterfaces().stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())
    val profiles = database.bootProfileDao().observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val events = database.runtimeEventDao().observeLatest().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val runtime = runtimeRepository.state
    val pxeFiles = pxeFileRepository.files
    val defaultIpxeScript = flow { emit(pxeFileRepository.defaultScript()) }
        .stateIn(viewModelScope, SharingStarted.Lazily, "")
    private val mutableDownloadCreationBusy = MutableStateFlow(false)
    val downloadCreationBusy = mutableDownloadCreationBusy.asStateFlow()
    val importProgress = isoRepository.importProgress
    data class DriverImport(val assetId: String, val bytes: Long = 0)
    private val mutableDriverImport = MutableStateFlow<DriverImport?>(null)
    val driverImport = mutableDriverImport.asStateFlow()
    private var driverJob: Job? = null
    private val imports = ConcurrentHashMap<String, Job>()
    val lanConnections = lanConnectionRepository.connections.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    private val mutableLanBrowse = MutableStateFlow(LanBrowseState())
    val lanBrowse = mutableLanBrowse.asStateFlow()
    private var lanBrowseJob: Job? = null
    private val mutableMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages = mutableMessages.asSharedFlow()

    init {
        // Probe on launch so the home screen reflects root and USB availability.
        refreshCapabilities()
        launch {
            // Recover downloads from persisted state after process death.
            downloadRepository.recoverInterrupted().forEach { DownloadService.start(context, it) }
        }
    }

    fun importIso(uri: Uri) = viewModelScope.launch {
        var assetId: String? = null
        val job = currentCoroutineContext()[Job] ?: return@launch
        try {
            isoRepository.import(uri) { id -> assetId = id; imports[id] = job }
            mutableMessages.emit("import_complete")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: java.io.IOException) {
            mutableMessages.emit(error.message ?: "import_failed")
        } catch (error: IllegalArgumentException) {
            mutableMessages.emit(error.message ?: "import_failed")
        } catch (_: SecurityException) {
            mutableMessages.emit("source_unavailable")
        } finally {
            assetId?.let(imports::remove)
        }
    }

    fun cancelImport(id: String) {
        val job = imports[id]
        if (job != null) job.cancel() else LanImportService.cancel(context, id)
    }

    fun saveLanConnection(target: LanTarget, label: String, keepPassword: Boolean) = launch {
        val saved = lanConnectionRepository.save(target, label, keepPassword)
        val lostPassword = keepPassword && saved.sealedPassword.isEmpty()
        mutableMessages.emit(if (lostPassword) "lan_password_not_saved" else "lan_connection_saved")
    }

    fun deleteLanConnection(id: String) = launch {
        lanConnectionRepository.delete(id)
        mutableMessages.emit("lan_connection_deleted")
    }

    fun lanPassword(connection: SavedLanConnection): String = lanConnectionRepository.password(connection)

    /** Browse one directory; results land in [lanBrowse] and are dropped when the address changes. */
    fun browseLan(target: LanTarget, directory: String) {
        lanBrowseJob?.cancel()
        mutableLanBrowse.value = LanBrowseState(target = target, directory = directory, loading = true)
        lanBrowseJob = viewModelScope.launch {
            val listing = withContext(Dispatchers.IO) {
                runCatching { LanSources.connect(target).use { it.list(directory) } }
            }
            val current = mutableLanBrowse.value
            if (current.target != target || current.directory != directory) return@launch
            mutableLanBrowse.value = listing.fold(
                onSuccess = { entries: List<RemoteEntry> -> current.copy(entries = entries, loading = false, errorCode = null) },
                onFailure = { error: Throwable -> current.copy(entries = emptyList(), loading = false, errorCode = lanErrorCode(error)) },
            )
        }
    }

    fun clearLanBrowse() {
        lanBrowseJob?.cancel()
        lanBrowseJob = null
        mutableLanBrowse.value = LanBrowseState()
    }

    fun startLanImport(target: LanTarget, remotePath: String) = launch {
        LanImportService.start(context, target, remotePath, UUID.randomUUID().toString())
        mutableMessages.emit("lan_import_started")
    }

    private fun lanErrorCode(error: Throwable): String = when (error) {
        is LanSourceException -> error.code
        is IllegalArgumentException -> error.message ?: "lan_invalid_address"
        else -> "lan_io_failed"
    }

    fun changeDrivers(id: String, uri: Uri?) {
        if (driverJob?.isActive == true) return
        driverJob = viewModelScope.launch {
            mutableDriverImport.value = DriverImport(id)
            var lastUpdate = 0L
            try {
                runtimeRepository.changeDrivers(id, uri) { bytes ->
                    val now = System.nanoTime()
                    if (now - lastUpdate >= 250_000_000L) {
                        mutableDriverImport.value = DriverImport(id, bytes)
                        lastUpdate = now
                    }
                }
                mutableMessages.emit("drivers_saved")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: java.io.IOException) {
                mutableMessages.emit(error.message ?: "drivers_invalid")
            } catch (_: SecurityException) {
                mutableMessages.emit("source_unavailable")
            } catch (error: IllegalArgumentException) {
                mutableMessages.emit("drivers_invalid")
            } catch (error: IllegalStateException) {
                mutableMessages.emit(error.message ?: "operation_failed")
            } finally {
                mutableDriverImport.value = null
            }
        }
    }

    fun cancelDriverImport() { driverJob?.cancel() }

    fun download(version: WindowsVersion, language: IsoLanguage, architecture: IsoArchitecture) {
        if (downloadCreationBusy.value) return
        viewModelScope.launch {
            mutableDownloadCreationBusy.value = true
            try {
                val taskId = downloadRepository.create(IsoRequest(version, language, architecture), settings.value.downloadConnections)
                DownloadService.start(context, taskId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableMessages.emit(error.message ?: "operation_failed")
            } finally {
                mutableDownloadCreationBusy.value = false
            }
        }
    }

    fun pauseDownload(id: String) = DownloadService.pause(context, id)
    fun resumeDownload(id: String) = DownloadService.start(context, id)
    fun cancelDownload(id: String, deletePartial: Boolean) = DownloadService.cancel(context, id, deletePartial)
    fun deleteIso(id: String) = launch { check(runtimeRepository.deleteIso(id)) { "image_in_use" } }
    fun importPxeFiles(uris: List<Uri>) = launch { pxeFileRepository.import(uris) }
    suspend fun imageVolumeLabel(id: String): String? = isoRepository.volumeLabel(id)
    fun deletePxeFile(name: String) = launch { pxeFileRepository.delete(name) }

    fun saveProfile(
        mode: BootMode,
        adapter: NetworkAdapter,
        port: Int,
        bootFile: String,
        ipxeScript: String,
        dhcpPoolStart: String,
        dhcpPoolEnd: String,
    ) = launch {
        saveProfileNow(mode, adapter, port, bootFile, ipxeScript, dhcpPoolStart, dhcpPoolEnd)
        mutableMessages.emit("configuration_saved")
    }

    /** Prepares an imported image for the PC menu and starts the server. */
    fun networkBoot(assetId: String) = launch {
        val asset = assets.value.firstOrNull { it.id == assetId } ?: error("asset_not_found")
        require(asset.state == IsoState.Ready) { "asset_not_ready" }
        if (database.bootProfileDao().find(DefaultProfileId) == null) {
            // Network boot from the image page must not require a PXE visit first.
            val adapter = interfaces().firstOrNull() ?: error("network_interface_changed")
            database.bootProfileDao().upsert(
                BootProfileEntity(
                    id = DefaultProfileId,
                    name = "Default",
                    mode = BootMode.Proxy.wireValue,
                    interfaceName = adapter.name,
                    listenAddress = adapter.address,
                    advertiseAddress = adapter.address,
                    httpPort = DefaultHttpPort,
                    bootFile = "",
                    menuJson = context.assets.open("pxe/autoexec.ipxe").bufferedReader().use { it.readText() },
                    dhcpPoolStart = "",
                    dhcpPoolEnd = "",
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
        val profile = database.bootProfileDao().find(DefaultProfileId) ?: error("network_interface_changed")
        val server = "http://${profile.advertiseAddress}:${profile.httpPort}"
        if (wimbootRepository.prepareIfWindows(assetId, server)) mutableMessages.emit("network_boot_prepared")
        RuntimeService.startNetwork(context, DefaultProfileId)
        mutableMessages.emit("network_boot_started")
    }

    fun startNetwork(
        mode: BootMode,
        adapter: NetworkAdapter,
        port: Int,
        bootFile: String,
        ipxeScript: String,
        dhcpPoolStart: String,
        dhcpPoolEnd: String,
    ) = launch {
        saveProfileNow(mode, adapter, port, bootFile, ipxeScript, dhcpPoolStart, dhcpPoolEnd)
        RuntimeService.startNetwork(context, DefaultProfileId)
    }

    private suspend fun saveProfileNow(
        mode: BootMode,
        adapter: NetworkAdapter,
        port: Int,
        bootFile: String,
        ipxeScript: String,
        dhcpPoolStart: String,
        dhcpPoolEnd: String,
    ) {
        require(port in 1024..65535) { "invalid_http_port" }
        require(isBootFileUsable(bootFile, pxeFiles.value)) { "boot_file_not_imported" }
        require(ipxeScript.startsWith("#!ipxe")) { "invalid_ipxe_script" }
        require(adapter in interfaces()) { "network_interface_changed" }
        if (mode == BootMode.Dhcp) {
            // Validate the pool before starting the privileged session.
            runCatching {
                DhcpPoolAllocator.allocate(dhcpPoolStart, dhcpPoolEnd, adapter.address, adapter.subnetMask)
            }.getOrElse { throw IllegalArgumentException("invalid_dhcp_pool") }
        }
        database.bootProfileDao().upsert(
            BootProfileEntity(
                id = DefaultProfileId,
                name = "Default",
                mode = mode.wireValue,
                interfaceName = adapter.name,
                listenAddress = adapter.address,
                advertiseAddress = adapter.address,
                httpPort = port,
                bootFile = bootFile,
                menuJson = ipxeScript,
                dhcpPoolStart = dhcpPoolStart,
                dhcpPoolEnd = dhcpPoolEnd,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    fun stopNetwork() = RuntimeService.stopNetwork(context)
    fun attachIso(id: String) = RuntimeService.attachIso(context, id)
    fun detachIso() = RuntimeService.detachIso(context)
    fun cancelUsbPreparation() = runtimeRepository.cancelUsbPreparation()
    fun refreshCapabilities() = viewModelScope.launch {
        runtimeRepository.probe()
        runtimeRepository.refreshUsbConnection()
    }
    fun setConnections(value: Int) = launch { settingsRepository.setDownloadConnections(value) }
    fun setTheme(value: Int) = launch { settingsRepository.setThemeMode(value) }
    fun clearLogs() = launch {
        database.runtimeEventDao().clear()
        mutableMessages.emit("logs_cleared")
    }

    fun exportLogs(uri: Uri) = launch {
        val events = database.runtimeEventDao().latestChronological()
        withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri, "wt")?.bufferedWriter()?.use { writer ->
                for (event in events) {
                    currentCoroutineContext().ensureActive()
                    writer.append(formatLog(event))
                    writer.newLine()
                }
            } ?: error("log_export_failed")
        }
        mutableMessages.emit("logs_exported")
    }

    fun copyLogs() = launch {
        val text = database.runtimeEventDao().latestChronological(1000).joinToString("\n", transform = ::formatLog)
        if (text.isEmpty()) return@launch
        // Keep Binder clipboard transactions bounded; file export retains the full log.
        val clipped = text.length > 200_000
        val content = if (clipped) context.getString(R.string.logs_copy_truncated) + "\n" + text.takeLast(200_000) else text
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(context.getString(R.string.runtime_logs), content))
        if (Build.VERSION.SDK_INT < 33 || clipped) mutableMessages.emit(if (clipped) "logs_copy_truncated" else "logs_copied")
    }

    private fun formatLog(event: RuntimeEventEntity): String =
        "${Instant.ofEpochMilli(event.timestamp)} ${event.severity.uppercase()} ${event.source} ${event.eventCode}" +
            if (event.argumentsJson == "{}") "" else " ${event.argumentsJson}"

    private suspend fun interfaces(): List<NetworkAdapter> =
        try { runtimeRepository.interfaces() } catch (_: java.net.SocketException) { emptyList() }

    private fun launch(block: suspend () -> Unit) {
        viewModelScope.launch {
            try { block() } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutableMessages.emit(error.message ?: "operation_failed") }
        }
    }

    private companion object {
        const val DefaultProfileId = "default"
        const val DefaultHttpPort = 8080
    }
}

package com.thluozw.netbootEX.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import android.os.ParcelFileDescriptor
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Windows setup media are UDF-only, so the four files wimboot needs are copied out of the ISO
 * into the PXE root first. They live at /wimboot/<asset id>/... and are served by the PXE file
 * handler, which is already limited to that root.
 */
@Singleton
class WimbootRepository @Inject constructor(@ApplicationContext private val context: Context) {
    private val isoDirectory = File(context.filesDir, "iso")
    private val root = File(context.filesDir, "pxe/wimboot")

    fun directory(assetId: String): File = File(root, assetId)

    fun isPrepared(assetId: String): Boolean =
        Entries.all { relative -> File(directory(assetId), relative).let { it.isFile && it.length() > 0 } }

    /** Prepares wimboot inputs only for Windows media; other images boot the ISO directly. */
    suspend fun prepareIfWindows(assetId: String): Boolean = withContext(Dispatchers.IO) {
        val iso = File(isoDirectory, "$assetId.iso")
        require(iso.isFile) { "asset_not_found" }
        val windows = ParcelFileDescriptor.open(iso, ParcelFileDescriptor.MODE_READ_ONLY).use { NativeMedia.isWindows(it.fd) }
        if (windows && !isPrepared(assetId)) prepare(assetId)
        windows
    }

    /** Copies [Entries] out of the asset's ISO; safe to call repeatedly, it rebuilds the folder. */
    suspend fun prepare(assetId: String): Unit = withContext(Dispatchers.IO) {
        val iso = File(isoDirectory, "$assetId.iso")
        require(iso.isFile) { "asset_not_found" }
        val target = directory(assetId)
        target.deleteRecursively()
        check(target.mkdirs()) { "media_write_failed" }
        File(target, "boot").mkdirs()
        File(target, "sources").mkdirs()
        ParcelFileDescriptor.open(iso, ParcelFileDescriptor.MODE_READ_ONLY).use { input ->
            NativeMedia.extractFiles(input.fd, target.absolutePath, Entries.toTypedArray())
        }
        require(isPrepared(assetId)) { "media_read_failed" }
    }

    companion object {
        /** wimboot's fixed input set; paths are relative to the ISO root. */
        val Entries = listOf("bootmgr", "boot/bcd", "boot/boot.sdi", "sources/boot.wim")
    }
}

package com.thluozw.netbootEX.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bakes the media helper and its launcher into a Windows PE image.
 *
 * Windows PE ignores startnet.cmd and winpeshl.ini from anywhere but its own image, so the
 * files are written into every image of boot.wim with wimlib. The launcher streams the ISO from
 * the phone, attaches it with the Windows virtual disk API and starts setup, which is what makes
 * an installation possible without SMB, iSCSI or any third-party driver.
 */
@Singleton
class WinPeMedia @Inject constructor(@ApplicationContext private val context: Context) {

    /** Injects the helper package into [bootWim] using [server] as the download origin. */
    fun inject(bootWim: File, server: String, archive: String) {
        val work = File(context.cacheDir, "winpe-inject").apply {
            deleteRecursively()
            check(mkdirs()) { "media_write_failed" }
        }
        try {
            val helper = File(work, "winmount.exe")
            context.assets.open(HelperAsset).use { input ->
                helper.outputStream().use { output -> input.copyTo(output) }
            }
            val launcher = File(work, "winpeshl.ini").apply {
                writeText("[LaunchApps]\r\n%SYSTEMDRIVE%\\Windows\\System32\\cmd.exe, /k %SYSTEMDRIVE%\\netboot\\startnet.cmd\r\n")
            }
            val script = File(work, "startnet.cmd").apply {
                writeText(scriptFor(server, archive))
            }
            NativeMedia.injectWim(
                bootWim.absolutePath,
                arrayOf(helper.absolutePath, launcher.absolutePath, script.absolutePath),
                arrayOf(HelperPath, LauncherPath, ScriptPath),
            )
        } finally {
            work.deleteRecursively()
        }
    }

    /**
     * The launcher tries disks 0 to 3: the helper refuses any disk that already carries
     * partitions, so a wrong guess costs nothing and the operator disk is never touched.
     */
    private fun scriptFor(server: String, archive: String): String = listOf(
        "@echo off",
        "setlocal",
        "set SERVER=$server",
        "set ISO=$archive",
        "set LOG=X:\\netboot.log",
        "echo ==== NetBoot: preparing the Windows installation media ==== > %LOG%",
        "wpeinit >> %LOG% 2>&1",
        "echo [1] WinPE network ready >> %LOG%",
        "set TRY=0",
        ":trydisk",
        "echo [2] trying disk %TRY% for the scratch partition >> %LOG%",
        "X:\\netboot\\winmount.exe -server %SERVER% -iso %ISO% -disk %TRY% -letter T -log %LOG% -detach >> %LOG% 2>&1",
        "if not errorlevel 1 goto ready",
        "set /a TRY+=1",
        "if %TRY% LEQ 3 goto trydisk",
        "echo [2] no empty disk is available for the installation image >> %LOG%",
        "type %LOG%",
        "echo.",
        "echo NetBoot could not prepare the media. Attach an empty disk and retry,",
        "echo or open a command prompt and read X:\\netboot.log",
        "pause",
        "cmd",
        "goto :eof",
        ":ready",
        "echo [3] installation media attached, setup launched >> %LOG%",
        "type %LOG%",
        "endlocal",
        "",
    ).joinToString("\r\n")

    companion object {
        private const val HelperAsset = "winmount.exe"
        private const val HelperPath = "\\netboot\\winmount.exe"
        private const val LauncherPath = "\\Windows\\System32\\winpeshl.ini"
        private const val ScriptPath = "\\netboot\\startnet.cmd"
    }
}

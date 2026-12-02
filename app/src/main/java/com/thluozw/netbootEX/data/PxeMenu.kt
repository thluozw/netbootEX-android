package com.thluozw.netbootEX.data

/** One bootable entry the PXE menu offers to a PC. */
data class PxeMenuItem(
    val label: String,
    val displayName: String,
    val windows: Boolean,
    /** Library archive name served at /iso/<archive>. */
    val archive: String = "",
    /** Extracted wimboot files live under /wimboot/<id>/ inside the PXE root. */
    val wimbootId: String = "",
    /** False until the Windows setup files have been extracted from the ISO. */
    val wimbootReady: Boolean = true,
)

/**
 * Builds the iPXE script served as boot.ipxe. The menu is generated so an imported image
 * appears without hand-editing, while the user script stays usable as one menu entry.
 */
object PxeMenu {
    const val ServerVariable = "server"

    fun build(server: String, items: List<PxeMenuItem>, customScript: String): String {
        val build = StringBuilder()
        build.append("#!ipxe\n")
        build.append("set ").append(ServerVariable).append(' ').append(server).append('\n')
        if (items.isEmpty() && customScript.isBlank()) {
            build.append("echo NetBoot has no images yet.\n")
            build.append("prompt Press any key to stop...\n")
            return build.toString()
        }
        build.append(":start\n")
        build.append("menu Net Boot EX\n")
        if (items.isNotEmpty()) {
            build.append("item --gap -- Images\n")
            items.forEach { item ->
                if (!item.windows) {
                    build.append("item ").append(item.label).append(' ')
                        .append(item.displayName).append(" [iso]").append('\n')
                    return@forEach
                }
                val hint = if (item.wimbootReady) " [windows]" else " [windows 未解包]"
                build.append("item ").append(item.label).append(' ').append(item.displayName).append(hint).append('\n')
            }
        }
        if (customScript.isNotBlank()) {
            build.append("item --gap -- Custom\n")
            build.append("item custom Custom iPXE script\n")
        }
        val default = items.firstOrNull()?.label ?: "custom"
        build.append("choose --default ").append(default).append(" --timeout 60000 selected\n")
        build.append("goto \${selected}\n")
        items.forEach { item ->
            build.append(':').append(item.label).append('\n')
            if (item.windows) {
                appendWindows(build, item)
            } else {
                build.append("sanboot \${").append(ServerVariable).append("}/iso/")
                    .append(item.archive).append(" || goto failed\n")
            }
        }
        if (customScript.isNotBlank()) {
            build.append(":custom\n")
            build.append(customScript.removePrefix("#!ipxe").trim()).append('\n')
        }
        build.append(":failed\n")
        build.append("echo Boot failed. Press any key to return to the menu.\n")
        build.append("prompt\n")
        build.append("goto start\n")
        return build.toString()
    }

    /**
     * Windows setup boots into WinPE, which then needs the installation medium. The injected
     * launcher streams the ISO from this server and attaches it as a CD drive through the
     * Windows virtual disk API, so the menu only has to boot the patched boot.wim.
     */
    private fun appendWindows(build: StringBuilder, item: PxeMenuItem) {
        val server = "\${" + ServerVariable + "}"
        // wimboot ships per firmware; the PXE root holds wimboot.pcbios and wimboot.efi.
        build.append("kernel ").append(server).append("/wimboot.\${platform} || goto failed\n")
        val files = listOf(
            "bootmgr" to "bootmgr",
            "BCD" to "boot/bcd",
            "boot.sdi" to "boot/boot.sdi",
            "boot.wim" to "sources/boot.wim",
        )
        files.forEach { (name, path) ->
            build.append("initrd --name ").append(name).append(' ').append(server)
                .append("/wimboot/").append(item.wimbootId).append('/').append(path)
                .append(" || goto failed\n")
        }
        build.append("boot || goto failed\n")
    }
}

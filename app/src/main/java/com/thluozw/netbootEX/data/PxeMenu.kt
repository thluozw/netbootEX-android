package com.thluozw.netbootEX.data

/** One bootable entry the PXE menu offers to a PC. */
/** Where the iSCSI targets live; Windows install media can only boot through them. */
data class PxeIscsi(val host: String, val port: Int, val prefix: String)

data class PxeMenuItem(
    val label: String,
    val displayName: String,
    val windows: Boolean,
    /** Library archive name served at /iso/<archive>. */
    val archive: String = "",
    /** Extracted wimboot files live under /wimboot/<id>/ inside the PXE root. */
    val wimbootId: String = "",
    val ready: Boolean = true,
)

/**
 * Builds the iPXE script served as boot.ipxe. The menu is generated so an imported image
 * appears without hand-editing, while the user script stays usable as one menu entry.
 */
object PxeMenu {
    const val ServerVariable = "server"
    private const val NameHttpSuffix = "_http"

    fun build(server: String, items: List<PxeMenuItem>, customScript: String, iscsi: PxeIscsi? = null): String {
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
                val suffix = when {
                    !item.ready -> " [not prepared]"
                    item.windows -> " [windows/iscsi]"
                    else -> " [iso]"
                }
                build.append("item ").append(item.label).append(' ')
                    .append(item.displayName).append(suffix).append('\n')
                if (item.windows && item.ready) {
                    // HTTP sanboot needs no target name, so it is the fallback worth trying.
                    build.append("item ").append(item.label).append(NameHttpSuffix).append(' ')
                        .append(item.displayName).append(" [windows/http]").append('\n')
                }
            }
        }
        if (customScript.isNotBlank()) {
            build.append("item --gap -- Custom\n")
            build.append("item custom Custom iPXE script\n")
        }
        val default = items.firstOrNull { it.ready }?.label ?: "custom"
        build.append("choose --default ").append(default).append(" --timeout 60000 selected\n")
        build.append("goto \${selected}\n")
        items.filter { it.ready }.forEach { item ->
            build.append(':').append(item.label).append('\n')
            if (item.windows && iscsi != null) {
                // Windows setup only ever sees an installation medium through a block device.
                appendIscsi(build, item, iscsi)
                build.append(':').append(item.label).append(NameHttpSuffix).append('\n')
                build.append("sanboot \${").append(ServerVariable).append("}/iso/")
                    .append(item.archive).append(" || goto failed\n")
            } else if (item.windows) {
                appendWimboot(build, item)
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
     * iPXE takes the iSCSI URI as an RFC 4173 root path split into exactly five parts:
     * servername:protocol:port:lun:targetname. Anything shorter fails to parse before a single
     * packet is sent, which is why the target IQN may hold colons but only as the last part.
     */
    private fun appendIscsi(build: StringBuilder, item: PxeMenuItem, iscsi: PxeIscsi) {
        val target = iscsi.prefix + ":" + item.wimbootId
        build.append("sanboot iscsi:").append(iscsi.host)
            .append(":6:").append(iscsi.port).append(":0:").append(target)
            .append(" || goto failed\n")
    }

    private fun appendWimboot(build: StringBuilder, item: PxeMenuItem) {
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

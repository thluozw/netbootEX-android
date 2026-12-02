package com.thluozw.netbootEX.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PxeMenuTest {
    private val linux = PxeMenuItem(
        label = "image1",
        displayName = "ubuntu.iso",
        windows = false,
        archive = "aaa.iso",
    )

    private val windows = PxeMenuItem(
        label = "image2",
        displayName = "win11.iso",
        windows = true,
        archive = "bbb.iso",
        wimbootId = "bbb",
    )

    private val iscsi = PxeIscsi("192.168.8.5", 3260, "iqn.test:lib")

    @Test
    fun `linux entries boot the whole archive with sanboot`() {
        val script = PxeMenu.build("http://192.168.8.5:8080", listOf(linux), "")
        assertTrue(script.startsWith("#!ipxe"))
        assertTrue(script.contains("set server http://192.168.8.5:8080"))
        assertTrue(script.contains("sanboot \${server}/iso/aaa.iso"))
        assertFalse(script.contains("kernel "))
    }

    @Test
    fun `windows entries hook the ISO then boot WinPE with wimboot`() {
        val script = PxeMenu.build("http://host:8080", listOf(windows), "")
        val hook = script.indexOf("sanhook -d 0x80 \${server}/iso/bbb.iso || goto failed")
        val kernel = script.indexOf("kernel \${server}/wimboot.\${platform}")
        assertTrue(hook >= 0, "the ISO must be attached as a SAN drive")
        assertTrue(kernel > hook, "wimboot has to load after the ISO is hooked")
        assertTrue(script.contains("initrd --name bootmgr \${server}/wimboot/bbb/bootmgr"))
        assertTrue(script.contains("initrd --name BCD \${server}/wimboot/bbb/boot/bcd"))
        assertTrue(script.contains("initrd --name boot.sdi \${server}/wimboot/bbb/boot/boot.sdi"))
        assertTrue(script.contains("initrd --name boot.wim \${server}/wimboot/bbb/sources/boot.wim"))
        assertTrue(script.contains("boot || goto failed"))
    }

    @Test
    fun `windows entries also offer the iscsi CD when configured`() {
        val script = PxeMenu.build("http://host:8080", listOf(windows), "", iscsi)
        assertTrue(script.contains("item image2_iscsi win11.iso [windows/iscsi]"))
        assertTrue(script.contains("sanboot iscsi:192.168.8.5:6:3260:0:iqn.test:lib:bbb || goto failed"))
    }

    @Test
    fun `unprepared windows images say so in the menu`() {
        val script = PxeMenu.build("http://host:8080", listOf(linux, windows.copy(wimbootReady = false)), "")
        assertTrue(script.contains("win11.iso [windows/wimboot 未解包]"))
    }

    @Test
    fun `the user script stays reachable as one menu entry`() {
        val custom = "#!ipxe\necho hello\nshell"
        val script = PxeMenu.build("http://host:8080", listOf(linux), custom)
        assertTrue(script.contains("item custom Custom iPXE script"))
        assertTrue(script.contains(":custom"))
        assertTrue(script.contains("echo hello"))
        assertFalse(script.contains("#!ipxe\necho hello"))
    }

    @Test
    fun `an empty library still produces a valid script`() {
        val script = PxeMenu.build("http://host:8080", emptyList(), "")
        assertEquals("#!ipxe\nset server http://host:8080\necho NetBoot has no images yet.\nprompt Press any key to stop...\n", script)
    }
}

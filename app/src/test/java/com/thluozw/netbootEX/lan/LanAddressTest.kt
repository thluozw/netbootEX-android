package com.thluozw.netbootEX.lan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LanAddressTest {
    @Test
    fun `parses smb uri with share path`() {
        val target = LanAddress.parse("smb://nas/share/iso/win11.iso")
        assertEquals(LanProtocol.Smb, target.protocol)
        assertEquals("nas", target.host)
        assertEquals(445, target.port)
        assertEquals("share/iso/win11.iso", target.path)
        assertEquals("lan:smb", target.source)
    }

    @Test
    fun `parses sftp user and explicit port`() {
        val target = LanAddress.parse("sftp://backup@10.0.0.5:2222/volume1/images/win.iso")
        assertEquals(LanProtocol.Sftp, target.protocol)
        assertEquals("backup", target.username)
        assertEquals(2222, target.port)
        assertEquals("/volume1/images/win.iso", target.path)
    }

    @Test
    fun `parses ftp defaults and bracketed ipv6`() {
        val target = LanAddress.parse("ftp://[fd00::10]/pub/win.iso")
        assertEquals("fd00::10", target.host)
        assertEquals(21, target.port)
        assertEquals("/pub/win.iso", target.path)
        assertEquals("", target.username)
    }

    @Test
    fun `rejects missing scheme and empty host`() {
        assertThrows(IllegalArgumentException::class.java) { LanAddress.parse("nas/share/win.iso") }
        assertThrows(IllegalArgumentException::class.java) { LanAddress.parse("smb:///share") }
        assertThrows(IllegalArgumentException::class.java) { LanAddress.parse("smb://nas:99999/share") }
    }

    @Test
    fun `build requires a share for smb and a leading slash elsewhere`() {
        assertThrows(IllegalArgumentException::class.java) {
            LanAddress.build(LanProtocol.Smb, "nas", "", "", "u", "p")
        }
        val smb = LanAddress.build(LanProtocol.Smb, "nas", "", "share/dir/", "u", "p")
        assertEquals("share/dir", smb.path)
        val sftp = LanAddress.build(LanProtocol.Sftp, "nas", "22", "data/iso", "u", "p")
        assertEquals("/data/iso", sftp.path)
    }
}

class LanPathTest {
    @Test
    fun `normalizes traversal and keeps protocol root style`() {
        assertEquals("share/a/win.iso", LanPath.normalize(LanProtocol.Smb, "/share/b/../a/./win.iso"))
        assertEquals("/data/win.iso", LanPath.normalize(LanProtocol.Ftp, "data//win.iso"))
        assertEquals("/", LanPath.normalize(LanProtocol.Sftp, ""))
        assertEquals("", LanPath.normalize(LanProtocol.Smb, ""))
    }

    @Test
    fun `walks parents without leaving the share root`() {
        assertNull(LanPath.parent(LanProtocol.Smb, "share"))
        assertEquals("share", LanPath.parent(LanProtocol.Smb, "share/dir"))
        assertEquals("share/dir", LanPath.parent(LanProtocol.Smb, "share/dir/win.iso"))
        assertNull(LanPath.parent(LanProtocol.Sftp, "/"))
        assertEquals("/", LanPath.parent(LanProtocol.Sftp, "/data"))
    }

    @Test
    fun `joins children and reports names`() {
        assertEquals("share/dir/win.iso", LanPath.child("share/dir", "win.iso"))
        assertEquals("/data/win.iso", LanPath.child("/data", "win.iso"))
        assertEquals("win.iso", LanPath.name("/data/win.iso"))
        assertEquals("share", LanPath.share("share/dir"))
    }
}

package org.kavo.sftpexplorer.vfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SftpPathsTest {

    @Test
    fun `encode and decode round-trip`() {
        assertEquals("/sftp", SftpPaths.CONNECTIONS_DIR)
        assertEquals("/sftp/c1", SftpPaths.connectionRoot("c1"))
        assertEquals("/sftp/c1/var/log/app.log", SftpPaths.remote("c1", "/var/log/app.log"))
        assertEquals("/sftp/c1", SftpPaths.remote("c1", "/"))
        assertEquals("/sftp/c1", SftpPaths.remote("c1", ""))
        assertEquals("/sftp/c1/var/log", SftpPaths.remote("c1", "/var/log/")) // trailing slash collapses

        assertEquals(SftpPaths.Target.Root, SftpPaths.decode("/"))
        assertEquals(SftpPaths.Target.Connections, SftpPaths.decode("/sftp"))
        assertEquals(SftpPaths.Target.Connection("c1"), SftpPaths.decode("/sftp/c1"))
        assertEquals(SftpPaths.Target.Remote("c1", "/var/log"), SftpPaths.decode("/sftp/c1/var/log"))
    }

    @Test
    fun `foreign and malformed paths decode to null`() {
        assertNull(SftpPaths.decode("/local/path"))
        assertNull(SftpPaths.decode("/sftp/"))          // empty connection id
        assertNull(SftpPaths.decode("/sftp//var"))      // empty connection id
    }

    @Test
    fun `connection node spellings collapse to one canonical target`() {
        assertEquals(SftpPaths.Target.Connection("c1"), SftpPaths.decode("/sftp/c1/"))
        assertEquals(SftpPaths.Target.Connection("c1"), SftpPaths.decode("/sftp/c1/."))
    }

    @Test
    fun `remoteOf covers files, deep paths and the connection root`() {
        assertEquals("/var/log/app.log", SftpPaths.remoteOf("/sftp/c1/var/log/app.log"))
        assertEquals("/", SftpPaths.remoteOf("/sftp/c1"))
        assertNull(SftpPaths.remoteOf("/sftp"))
        assertNull(SftpPaths.remoteOf("/"))
    }

    @Test
    fun `normalizeRemote collapses slashes`() {
        assertEquals("/", SftpPaths.normalizeRemote(""))
        assertEquals("/", SftpPaths.normalizeRemote("///"))
        assertEquals("/a/b", SftpPaths.normalizeRemote("//a//b/./"))
    }

    @Test
    fun `parent and name split remote paths`() {
        assertEquals("/", SftpPaths.remoteParent("/etc"))
        assertEquals("/var", SftpPaths.remoteParent("/var/log"))
        assertEquals("/", SftpPaths.remoteParent("/"))
        assertEquals("app.log", SftpPaths.remoteName("/var/log/app.log"))
        assertEquals("etc", SftpPaths.remoteName("/etc"))
        assertEquals("", SftpPaths.remoteName("/"))
    }

    @Test
    fun `connection ids containing slashes stay addressable`() {
        // Ids are UUIDs in practice, but the grammar must not silently mis-decode them.
        val target = SftpPaths.decode("/sftp/a/b/c")
        assertEquals(SftpPaths.Target.Remote("a", "/b/c"), target)
    }
}

package org.kavo.sftpexplorer.vfs

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.kavo.sftpexplorer.SftpExplorerSettings
import org.kavo.sftpexplorer.config.SftpServerProfile
import org.kavo.sftpexplorer.registry.Connection
import java.io.IOException
import java.io.OutputStream

/**
 * Exercises the `sftp://` file system against the fake [FakeRemoteServer] — including the
 * registration of the `virtualFileSystem` extension point from plugin.xml (the light test runs
 * with the real plugin descriptor, so [fs] is the production instance resolved via
 * [VirtualFileManager]; the fakes are swapped in through the companion test seam).
 */
class SftpFileSystemTest : BasePlatformTestCase() {

    private lateinit var server: FakeRemoteServer
    private val fs get() = VirtualFileManager.getInstance().getFileSystem(SftpPaths.SCHEME) as SftpFileSystem

    override fun setUp() {
        super.setUp()
        server = FakeRemoteServer()
        server.seed("/srv/app.log", "hello log")
        server.seedDir("/srv/empty")
        SftpFileSystem.testConnections = server
        SftpFileSystem.testIo = server
        fs.invalidateCaches()
    }

    override fun tearDown() {
        try {
            SftpFileSystem.testConnections = null
            SftpFileSystem.testIo = null
            fs.invalidateCaches()
        } finally {
            super.tearDown()
        }
    }

    // ------------------------------------------------------------------
    // Registration and path space
    // ------------------------------------------------------------------

    fun testRegisteredUnderSftpScheme() {
        assertEquals("sftp", fs.protocol)
        assertNotNull(VirtualFileManager.getInstance().getFileSystem("sftp"))
    }

    fun testHierarchyRootConnectionsConnectionRemote() {
        val connections = fs.findFileByPath("/sftp")!!
        val dev = fs.findFileByPath("/sftp/dev")!!
        val appLog = fs.findFileByPath("/sftp/dev/srv/app.log")!!

        assertSame(connections, dev.parent)
        assertSame(dev, fs.findFileByPath("/sftp/dev/srv")!!.parent)
        assertSame(dev, appLog.parent!!.parent)
        assertEquals("/sftp/dev/srv/app.log", appLog.path)
        assertEquals("app.log", appLog.name)
        assertEquals("sftp:///sftp/dev/srv/app.log", appLog.url)
    }

    fun testForeignAndUnknownPathsResolveToNull() {
        assertNull(fs.findFileByPath("/sftp/nosuchconnection"))
        assertNull(fs.findFileByPath("/sftp/dev/nope.txt"))
        assertNull(fs.findFileByPath("/local/path"))
    }

    fun testListNames() {
        val dev = fs.findFileByPath("/sftp/dev")!!
        assertSameElements(listOf("srv"), fs.list(dev).toList())
        val srv = fs.findFileByPath("/sftp/dev/srv")!!
        assertSameElements(listOf("app.log", "empty"), fs.list(srv).toList())
    }

    // ------------------------------------------------------------------
    // Contents: read + write-through
    // ------------------------------------------------------------------

    fun testReadThroughVfs() {
        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        assertFalse(file.isDirectory)
        assertTrue(file.isValid)
        assertTrue(file.isWritable)
        assertEquals(9L, file.length)
        assertEquals("hello log", String(file.contentsToByteArray()))
        assertEquals(FakeRemoteServer.FIXED_TIME, file.timeStamp)
    }

    fun testSaveWritesThroughOnClose() {
        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        val oldStamp = file.modificationStamp
        saveThrough(file, "new content")
        assertEquals("new content", server.content("/srv/app.log"))
        assertEquals(11L, file.length)
        assertTrue("modification stamp must advance after save", oldStamp != file.modificationStamp)
    }

    fun testPrefetchMakesTheEditorReadCacheOnly() {
        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        fs.prefetch(file) // what openInEditor does on a pooled thread before FileEditorManager opens the tab
        val afterPrefetch = server.downloadCalls.get()
        assertEquals("hello log", String(file.contentsToByteArray()))
        assertEquals("the platform's read-action content load must not touch the network", afterPrefetch, server.downloadCalls.get())
    }

    fun testContentCacheTracksServerSideChanges() {
        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        assertEquals("hello log", String(file.contentsToByteArray()))

        server.seed("/srv/app.log", "changed remotely")
        fs.invalidateListing("/sftp/dev/srv")
        fs.findFileByPath("/sftp/dev/srv")!!.children // re-list: the size change updates the entry

        assertEquals("content cached under the old size/mtime must not be served", "changed remotely", String(file.contentsToByteArray()))
    }

    fun testSaveSeedsTheContentCache() {
        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        saveThrough(file, "new content")
        val afterSave = server.downloadCalls.get()
        assertEquals("new content", String(file.contentsToByteArray()))
        assertEquals("the bytes just uploaded must not be downloaded back", afterSave, server.downloadCalls.get())
    }

    fun testBigFileIsReadOnlyUnderSizeGuard() {
        val guardMb = SftpExplorerSettings.getInstance().sizeGuardMb
        server.seedBytes("/srv/big.bin", ByteArray(guardMb * 1024 * 1024 + 1))
        val big = fs.findFileByPath("/sftp/dev/srv/big.bin")!!
        assertFalse("file above the size guard must not be writable", big.isWritable)
        try {
            big.getOutputStream(null, -1, -1)
            fail("expected IOException from the output stream of a guarded file")
        } catch (expected: IOException) {
            // correct
        }
    }

    // ------------------------------------------------------------------
    // Structure
    // ------------------------------------------------------------------

    fun testCreateFileAndDirectory() {
        val srv = fs.findFileByPath("/sftp/dev/srv")!!
        val file = fs.createChildFile(null, srv, "new.txt")
        assertTrue(server.exists("/srv/new.txt"))
        assertEquals("/sftp/dev/srv/new.txt", file.path)

        val dir = fs.createChildDirectory(null, srv, "sub")
        assertTrue(dir.isDirectory)
        assertTrue(server.exists("/srv/sub"))

        assertSameElements(listOf("app.log", "empty", "new.txt", "sub"), srv.children!!.map { it.name })
    }

    fun testDeleteRemovesTreeAndInvalidatesNode() {
        server.seedDir("/srv/sub")
        server.seed("/srv/sub/x.txt", "x")
        val sub = fs.findFileByPath("/sftp/dev/srv/sub")!!
        fs.deleteFile(null, sub)
        assertFalse(server.exists("/srv/sub"))
        assertFalse(server.exists("/srv/sub/x.txt"))
        assertFalse(sub.isValid)
        assertNull(fs.findFileByPath("/sftp/dev/srv/sub"))
    }

    fun testRenameKeepsTheNodeAndCacheConsistent() {
        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        fs.renameFile(null, file, "app2.log")

        assertEquals("/sftp/dev/srv/app2.log", file.path)
        assertEquals("app2.log", file.name)
        assertTrue(server.exists("/srv/app2.log"))
        assertFalse(server.exists("/srv/app.log"))
        assertSame(file, fs.findFileByPath("/sftp/dev/srv/app2.log"))
        assertSameElements(
            listOf("app2.log", "empty"),
            fs.findFileByPath("/sftp/dev/srv")!!.children!!.map { it.name },
        )
    }

    fun testRenameDirectoryShiftsCachedDescendants() {
        server.seed("/srv/sub/x.txt", "x")
        val sub = fs.findFileByPath("/sftp/dev/srv/sub")!!
        val x = fs.findFileByPath("/sftp/dev/srv/sub/x.txt")!!

        fs.renameFile(null, sub, "moved")

        assertEquals("/sftp/dev/srv/moved", sub.path)
        assertEquals("/sftp/dev/srv/moved/x.txt", x.path)
        assertSame(sub, x.parent)
        assertTrue(server.exists("/srv/moved/x.txt"))
        assertSame(x, fs.findFileByPath("/sftp/dev/srv/moved/x.txt"))
    }

    fun testMoveBetweenDirectories() {
        server.seedDir("/srv/other")
        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        val other = fs.findFileByPath("/sftp/dev/srv/other")!!
        fs.moveFile(null, file, other)

        assertEquals("/sftp/dev/srv/other/app.log", file.path)
        assertTrue(server.exists("/srv/other/app.log"))
        assertFalse(server.exists("/srv/app.log"))
    }

    fun testCrossConnectionMoveRejected() {
        val second = FakeRemoteServer(
            connection = Connection(
                SftpServerProfile("dev2", "Second", "", "h", 22, "u", "", ""),
                hasPassword = true,
            ),
        )
        SftpFileSystem.testConnections = object : ConnectionSource {
            override fun connections(): List<Connection> = listOf(server.connection, second.connection)
            override fun password(connection: Connection): String? = "s"
        }
        fs.invalidateCaches()

        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        val foreignDir = fs.findFileByPath("/sftp/dev2")!!
        try {
            fs.moveFile(null, file, foreignDir)
            fail("cross-connection move must throw")
        } catch (expected: IOException) {
            // correct
        }
    }

    fun testCopyFileThroughVfs() {
        val srv = fs.findFileByPath("/sftp/dev/srv")!!
        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        val copy = fs.copyFile(null, file, srv, "copy.log")
        assertEquals("hello log", String(copy.contentsToByteArray()))
        assertEquals("hello log", server.content("/srv/copy.log"))
    }

    // ------------------------------------------------------------------
    // Invalidation must not break open files (the platform's "Invalid file" error)
    // ------------------------------------------------------------------

    fun testListingAncestorsKeepsDeepCachedFilesValid() {
        server.seed("/srv/sub/deep/deeper/file.txt", "deep")
        val file = fs.findFileByPath("/sftp/dev/srv/sub/deep/deeper/file.txt")!!

        // Re-list every ancestor the way a tree refresh / reload does.
        fs.findFileByPath("/sftp/dev")!!.children
        fs.findFileByPath("/sftp/dev/srv")!!.children
        fs.findFileByPath("/sftp/dev/srv/sub")!!.children

        assertTrue("listing an ancestor must not invalidate a cached deep file", file.isValid)
        assertTrue("the file must stay editable", file.isWritable)
        assertEquals("deep", String(file.contentsToByteArray()))
        assertSame(file, fs.findFileByPath("/sftp/dev/srv/sub/deep/deeper/file.txt"))
    }

    fun testVanishedDirectoryStillInvalidatesItsCachedSubtree() {
        server.seed("/srv/sub/deep/file.txt", "x")
        fs.findFileByPath("/sftp/dev/srv/sub")
        val file = fs.findFileByPath("/sftp/dev/srv/sub/deep/file.txt")!!

        // Remove the whole subtree on the server behind the VFS's back.
        server.removeFile("dev", "/srv/sub/deep/file.txt")
        server.removeDirectory("dev", "/srv/sub/deep")
        server.removeDirectory("dev", "/srv/sub")

        fs.invalidateListing("/sftp/dev/srv")
        fs.findFileByPath("/sftp/dev/srv")!!.children

        assertFalse("a genuinely vanished subtree must still be invalidated", file.isValid)
        assertNull(fs.findFileByPath("/sftp/dev/srv/sub"))
    }

    fun testReloadKeepsOpenFilesUsable() {
        val file = fs.findFileByPath("/sftp/dev/srv/app.log")!!
        fs.invalidateCaches()

        assertTrue("a Reload must not invalidate files open in editors", file.isValid)
        assertTrue(file.isWritable)
        assertEquals("hello log", String(file.contentsToByteArray()))
        saveThrough(file, "edited")
        assertEquals("edited", server.content("/srv/app.log"))
    }

    // ------------------------------------------------------------------
    // Refresh contract
    // ------------------------------------------------------------------

    fun testFileSystemRefreshNeverTouchesTheNetwork() {
        val dev = fs.findFileByPath("/sftp/dev")!!
        dev.children // warm the caches with at least one remote call
        val before = server.ioCalls.get()
        fs.refresh(false)
        assertEquals("refresh() must not do remote I/O (the platform calls it on the EDT)", before, server.ioCalls.get())
    }

    fun testFileSystemRefreshKeepsListingsWarm() {
        val srv = fs.findFileByPath("/sftp/dev/srv")!!
        srv.children
        val before = server.ioCalls.get()
        fs.refresh(false)
        srv.children
        assertEquals(
            "refresh() must not cold-start the listing cache: the platform would re-LIST the tree " +
                "via its code-style/EditorConfig probes after every frame activation",
            before, server.ioCalls.get(),
        )
    }

    /**
     * The platform's code-style/EditorConfig machinery probes cached tree nodes (findChild walks
     * the ancestors) inside a read action on every document change — a blocking LIST there freezes
     * the UI behind pending write actions. A read action must therefore get the stale listing
     * immediately while the refetch runs in the background.
     */
    fun testReadActionGetChildrenServesStaleAndRefreshesInBackground() {
        val srv = fs.findFileByPath("/sftp/dev/srv")!!
        assertSameElements(listOf("app.log", "empty"), srv.children!!.map { it.name }) // warm

        server.seed("/srv/late.txt", "late") // a remote change the cached listing does not know
        fs.expireListingsForTest()

        val seen = ReadAction.compute<Array<VirtualFile>, RuntimeException> { srv.children }
        assertSameElements("the read action must be served from the cache, not wait on the network", listOf("app.log", "empty"), seen!!.map { it.name })

        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (fs.findFileByPath("/sftp/dev/srv")!!.children!!.any { it.name == "late.txt" }) return
            Thread.sleep(25)
        }
        fail("the stale listing must be refetched in the background")
    }

    fun testFindChildUsesTheCachedListingWithoutRoundTrips() {
        val srv = fs.findFileByPath("/sftp/dev/srv")!!
        srv.children // warm
        val before = server.ioCalls.get()
        assertNotNull(srv.findChild("app.log"))
        assertNull(srv.findChild("missing.txt"))
        assertEquals("a cached listing answers findChild with zero remote calls", before, server.ioCalls.get())
    }

    fun testListingsCachedUntilInvalidated() {
        val srv = fs.findFileByPath("/sftp/dev/srv")!!
        srv.children
        val afterFirst = server.ioCalls.get()
        srv.children
        assertEquals("second listing must be served from the cache", afterFirst, server.ioCalls.get())

        fs.invalidateCaches()
        fs.findFileByPath("/sftp/dev/srv")!!.children
        assertTrue("after invalidateCaches() the listing is refetched", server.ioCalls.get() > afterFirst)
    }

    /** The editor save path: ⌘S ends up writing bytes and closing the stream. */
    private fun saveThrough(file: com.intellij.openapi.vfs.VirtualFile, content: String) {
        file.getOutputStream(null, -1, -1).use { stream: OutputStream ->
            stream.write(content.toByteArray())
        }
    }
}

package org.kavo.sftpexplorer.vfs

import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.FileDocumentManagerImpl
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Covers the [SftpAutoSaveVetoer] registered from plugin.xml: the IDE's autosave paths
 * (frame deactivation, idle timeout) save with `isExplicit = false` — those must never upload a
 * remote file — while the user's own ⌘S / Save All saves explicitly and must go through.
 */
class SftpAutoSaveVetoerTest : BasePlatformTestCase() {

    private lateinit var server: FakeRemoteServer
    private val fs get() = VirtualFileManager.getInstance().getFileSystem(SftpPaths.SCHEME) as SftpFileSystem

    override fun setUp() {
        super.setUp()
        server = FakeRemoteServer()
        server.seed("/srv/app.log", "hello log")
        SftpFileSystem.testConnections = server
        SftpFileSystem.testIo = server
        fs.invalidateCaches()
    }

    override fun tearDown() {
        try {
            runWriteAction { (FileDocumentManagerImpl.getInstance() as FileDocumentManagerImpl).dropAllUnsavedDocuments() }
            SftpFileSystem.testConnections = null
            SftpFileSystem.testIo = null
            fs.invalidateCaches()
        } finally {
            super.tearDown()
        }
    }

    fun testOnlyExplicitSavesMayTouchRemoteDocuments() {
        val doc = editedDocument(fs.findFileByPath("/sftp/dev/srv/app.log")!!)
        val vetoer = SftpAutoSaveVetoer()
        assertFalse("autosave must not write sftp files back", vetoer.maySaveDocument(doc, false))
        assertTrue("the user's save must go through", vetoer.maySaveDocument(doc, true))
    }

    fun testLocalDocumentsAreNotVetoed() {
        val local = myFixture.createFile("local.txt", "x")
        val doc = editedDocument(local)
        assertTrue(SftpAutoSaveVetoer().maySaveDocument(doc, false))
    }

    /** The autosave → veto → manual-save flow through the real FileDocumentManager. */
    fun testAutoSaveLeavesRemoteDocumentDirtyAndManualSaveUploads() {
        val doc = editedDocument(fs.findFileByPath("/sftp/dev/srv/app.log")!!)
        val manager = FileDocumentManager.getInstance()

        (manager as FileDocumentManagerImpl).saveAllDocuments(false) // frame-deactivation/idle autosave
        assertTrue("a vetoed document must stay unsaved (with its edits)", manager.isDocumentUnsaved(doc))
        assertEquals("nothing may reach the server on autosave", "hello log", server.content("/srv/app.log"))

        manager.saveDocument(doc) // the user's ⌘S
        assertFalse(manager.isDocumentUnsaved(doc))
        assertEquals("edited remotely", server.content("/srv/app.log"))
    }

    private fun editedDocument(file: VirtualFile): Document {
        val doc = FileDocumentManager.getInstance().getDocument(file)!!
        runWriteAction { doc.setText("edited remotely") }
        return doc
    }
}

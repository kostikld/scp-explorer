package org.kavo.sftpexplorer.vfs

import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentSynchronizationVetoer

/**
 * Remote files are written back to the server only on an explicit save (⌘S / Save All).
 *
 * The IDE's autosave — frame deactivation, idle timeout — reaches the document manager with
 * `isSaveExplicit = false`; without this veto it would silently upload half-finished remote edits
 * over SFTP. A vetoed save is a no-op: the document stays dirty in the editor, so nothing is lost
 * and the next ⌘S uploads it.
 */
class SftpAutoSaveVetoer : FileDocumentSynchronizationVetoer() {

    override fun maySaveDocument(document: Document, isSaveExplicit: Boolean): Boolean {
        if (isSaveExplicit) return true
        val file = FileDocumentManager.getInstance().getFile(document) ?: return true
        return file.fileSystem.protocol != SftpPaths.SCHEME
    }
}

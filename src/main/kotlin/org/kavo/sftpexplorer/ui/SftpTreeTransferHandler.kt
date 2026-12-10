package org.kavo.sftpexplorer.ui

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.VirtualFile
import org.kavo.sftpexplorer.SftpNotifications
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.File
import javax.swing.JComponent
import javax.swing.JTree
import javax.swing.TransferHandler
import javax.swing.tree.TreePath

/**
 * Drag & drop on the tree:
 * - local files (copy in Finder/Explorer, drop from anywhere) -> upload via the VFS write API;
 * - tree-internal drags of remote nodes -> move (same connection).
 */
class SftpTreeTransferHandler(private val panel: SftpExplorerPanel) : TransferHandler() {

    private var dropTargetPath: TreePath? = null

    override fun canImport(support: TransferSupport): Boolean {
        val flavors = support.transferable.transferDataFlavors.toList()
        val hasLocal = flavors.any { it == DataFlavor.javaFileListFlavor }
        val hasRemote = flavors.any { it == FLAVOR }
        if (!hasLocal && !hasRemote) return false
        val tree = support.component as? JTree ?: return false
        val location = support.dropLocation?.dropPoint
        var path = location?.let { tree.getPathForLocation(it.x, it.y) } ?: tree.selectionPath ?: return false
        val node = path.lastPathComponent
        // Dropping onto a file targets its parent directory.
        if (node is FileNode && !node.file.isDirectory && path.parentPath != null) {
            path = path.parentPath
        }
        val target = path.lastPathComponent
        val accepted = target is ConnectionTreeNode || (target is FileNode && target.file.isDirectory)
        if (accepted) dropTargetPath = path else dropTargetPath = null
        return accepted
    }

    override fun importData(support: TransferSupport): Boolean {
        val tree = support.component as? JTree ?: return false
        val path = dropTargetPath ?: tree.selectionPath ?: return false
        val connectionId: String?
        val dirFile: VirtualFile?
        when (val node = path.lastPathComponent) {
            is FileNode -> {
                connectionId = null
                dirFile = node.file
            }
            // A connection node: its start directory may need a remote stat, so it is resolved
            // on the background thread below — never here, on the EDT.
            is ConnectionTreeNode -> {
                connectionId = node.connectionId
                dirFile = null
            }
            else -> return false
        }
        val transferable = support.transferable

        // Local files: upload recursively through the VFS (create child + write-through stream).
        if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
            return try {
                @Suppress("UNCHECKED_CAST")
                val files = transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File>
                panel.background("Drop upload") {
                    val dir = dirFile ?: panel.startDirFile(connectionId!!)
                    if (dir == null) {
                        panel.onEdt { SftpNotifications.error("Drop upload failed: cannot reach the start directory") }
                    } else {
                        panel.actions.uploadLocalFiles(dir, files)
                    }
                }
                true
            } catch (error: Exception) {
                SftpNotifications.error("Drop upload failed: ${error.message}")
                false
            }
        }

        // Remote move inside one connection.
        if (transferable.isDataFlavorSupported(FLAVOR)) {
            val sourcePath = transferable.getTransferData(FLAVOR) as? String ?: return false
            panel.background("Move") {
                val dir = dirFile ?: panel.startDirFile(connectionId!!) ?: return@background
                val source = panel.fileSystem.findFileByPath(sourcePath) ?: return@background
                if (source.path == dir.path || source.path.startsWith("${dir.path}/")) return@background
                try {
                    ProgressManager.checkCanceled()
                    panel.fileSystem.moveFile(null, source, dir)
                    panel.onEdt { panel.refreshAfterMove(source) }
                } catch (error: Exception) {
                    panel.reportError("Move '${source.name}'", error)
                }
            }
            return true
        }
        return false
    }

    override fun getSourceActions(c: JComponent): Int = COPY_OR_MOVE

    override fun createTransferable(component: JComponent): Transferable? {
        val tree = component as? JTree ?: return null
        val path = tree.selectionPath ?: return null
        val node = path.lastPathComponent as? FileNode ?: return null
        return RemoteTransferable(node.file.path)
    }

    private class RemoteTransferable(private val path: String) : Transferable {
        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(FLAVOR)
        override fun isDataFlavorSupported(flavor: DataFlavor?): Boolean = flavor == FLAVOR
        override fun getTransferData(flavor: DataFlavor?): Any {
            if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(FLAVOR)
            return path
        }
    }

    companion object {
        val FLAVOR: DataFlavor = DataFlavor(String::class.java, "application/x-sftp-explorer-path")
    }
}

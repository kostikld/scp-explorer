package org.kavo.sftpexplorer.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import org.kavo.sftpexplorer.vfs.SftpFileSystem
import org.kavo.sftpexplorer.sftp.SftpEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode

/** A folder group node ("DEV-CBM", nested folders become nested nodes). */
class FolderNode(val folderPath: String) : DefaultMutableTreeNode(folderPath) {
    val displayName: String get() = folderPath.substringAfterLast('/')

    // JTree treats childless nodes as leaves: it draws no expander and BasicTreeUI's
    // right-arrow ignores them. Group folders are containers even when emptied.
    override fun isLeaf(): Boolean = false
}

/** One configured SFTP server, from this plugin's own list. */
class ConnectionTreeNode(val connectionId: String, name: String, val host: String, val hasPassword: Boolean) :
    DefaultMutableTreeNode(name) {
    var loaded: Boolean = false

    // Never a leaf even while unloaded (see FolderNode): otherwise the right-arrow can't
    // reach expandPath and the lazy listing never starts from the keyboard.
    override fun isLeaf(): Boolean = false
}

/** A remote file/directory (or the start directory shown under a connection node). */
class FileNode(val file: VirtualFile) : DefaultMutableTreeNode(file) {
    var loaded: Boolean = false

    // A remote directory must not look like a leaf before its first load (see FolderNode);
    // VirtualFile.isDirectory is a cached flag — no remote I/O.
    override fun isLeaf(): Boolean = !file.isDirectory
}

/** Placeholder shown while a directory is being listed. */
class LoadingNode : DefaultMutableTreeNode("Loading...")

class SftpTreeRenderer : ColoredTreeCellRenderer() {
    override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
        val node = value as? DefaultMutableTreeNode ?: return
        when (node) {
            is FolderNode -> {
                icon = AllIcons.Nodes.ModuleGroup
                append(node.displayName, SimpleTextAttributes.REGULAR_ATTRIBUTES)
            }
            is ConnectionTreeNode -> {
                icon = SERVER_ICON
                append(node.userObject as? String ?: node.connectionId, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                append("  ${node.host}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (!node.hasPassword) {
                    append("  no password", SimpleTextAttributes.ERROR_ATTRIBUTES)
                }
                toolTipText = "<html>${node.userObject} — ${node.host}</html>"
            }
            is LoadingNode -> {
                icon = AllIcons.Process.Step_1
                append("Loading...", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
            is EmptyDirNode -> {
                icon = AllIcons.Nodes.Folder
                append("(empty)", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
            }
            is ErrorNode -> {
                icon = AllIcons.General.Error
                append(node.userObject as? String ?: "Cannot list this directory", SimpleTextAttributes.ERROR_ATTRIBUTES)
            }
            is FileNode -> {
                renderFile(node.file)
            }
            else -> {
                icon = AllIcons.FileTypes.Unknown
                append(node.toString())
            }
        }
    }

    private fun renderFile(file: VirtualFile) {
        val node = file as? SftpFileSystem.SftpVirtualFile
        icon = fileIcon(file, node)
        append(file.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
        node?.entryOrNull()?.let { entry ->
            if (!entry.isDirectory) {
                append("  ${humanSize(entry.size)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        toolTipText = tooltip(file, node?.entryOrNull())
    }

    private fun fileIcon(file: VirtualFile, node: SftpFileSystem.SftpVirtualFile?): Icon =
        when {
            node == null || node.kind == SftpFileSystem.Kind.ROOT || node.kind == SftpFileSystem.Kind.CONNECTIONS -> AllIcons.Nodes.Plugin
            node.kind == SftpFileSystem.Kind.CONNECTION -> SERVER_ICON
            file.isDirectory -> AllIcons.Nodes.Folder
            else -> fileTypeIcon(file.name)
        }

    private fun tooltip(file: VirtualFile, entry: SftpEntry?): String {
        if (entry == null) return "<html>${file.url}</html>"
        val modified = DATE_FORMAT.format(Date(entry.lastModified))
        return "<html>${entry.name}<br>Path: ${entry.path}<br>Size: ${humanSize(entry.size)}<br>Modified: $modified<br>" +
            "Permissions: ${permissions(entry.permissions)}<br>URL: ${file.url}</html>"
    }

    companion object {
        @JvmField
        val SERVER_ICON: Icon = IconLoader.getIcon("/icons/sftpServer.svg", SftpTreeRenderer::class.java)

        /** Per-name icon cache (icons themselves are shared instances, so this stays small). */
        private val fileTypeIcons = ConcurrentHashMap<String, Icon>()

        /**
         * Name/extension-only file type lookup. Never use `VirtualFile.getFileType()` here: for
         * unregistered extensions it falls back to content detection, which downloads the whole
         * file over SFTP — from the EDT, on every paint, freezing the UI.
         */
        private fun fileTypeIcon(fileName: String): Icon =
            fileTypeIcons.getOrPut(fileName) {
                FileTypeManager.getInstance().getFileTypeByFileName(fileName).icon ?: AllIcons.FileTypes.Unknown
            }

        val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd HH:mm:ss")

        fun humanSize(bytes: Long): String = when {
            bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
            bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
            bytes >= 1L shl 10 -> "%.1f KB".format(bytes / (1L shl 10).toDouble())
            else -> "$bytes B"
        }

        fun permissions(mode: Int): String {
            val chars = "rwxrwxrwx"
            return buildString {
                for (i in 0 until 9) {
                    append(if (mode and (1 shl (8 - i)) != 0) chars[i] else '-')
                }
            }
        }
    }
}

package org.kavo.sftpexplorer.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import org.kavo.sftpexplorer.SftpExplorerSettings
import org.kavo.sftpexplorer.SftpNotifications
import org.kavo.sftpexplorer.config.UploaderImport
import org.kavo.sftpexplorer.registry.ImportSummary
import org.kavo.sftpexplorer.sftp.SftpRemoteException
import org.kavo.sftpexplorer.sftp.toAddress
import org.kavo.sftpexplorer.vfs.SftpFileSystem
import org.kavo.sftpexplorer.vfs.SftpPaths
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.File
import javax.swing.SwingUtilities

/**
 * Every command of the tool window. The actions capture the panel directly instead of relying on
 * data keys: they live and die with the tool window content.
 */
class SftpExplorerActions(private val panel: SftpExplorerPanel) {

    private val fs get() = panel.fileSystem
    private val settings get() = SftpExplorerSettings.getInstance()

    fun toolbarActions(): List<AnAction> = listOf(
        ReloadAction(),
        AddServerAction(),
        ImportFromUploaderAction(),
        NavigateAction(),
        upAction,
        RefreshAction(),
        OpenAction(),
        CollapseAction(),
    )

    /** Toolbar *Go to Parent*; the panel also binds it to ⌘↑ while the tree has focus. */
    val upAction: AnAction = UpAction()

    private inner class UpAction :
        AnAction("Go to Parent", "Open the directory this one was drilled into from, or the server list", AllIcons.Nodes.UpFolder) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

        override fun update(e: AnActionEvent) {
            // EDT: reads the panel's tree-root state directly.
            e.presentation.isEnabled = panel.isReRooted
        }

        override fun actionPerformed(e: AnActionEvent) = panel.navigateUp()
    }

    fun createTreePopup(): com.intellij.openapi.actionSystem.ActionGroup {
        val group = DefaultActionGroup()
        val node = panel.selectedNode()
        val file = panel.selectedFile()
        val isConnection = node is ConnectionTreeNode

        if (file != null && !file.isDirectory) group.add(OpenAction())
        if (panel.isReRooted) group.add(upAction)
        group.add(Separator())
        if (file != null) {
            group.add(DownloadAsAction(file))
            group.add(CopyPathAction(file))
            group.add(CopyUrlAction(file))
        }
        group.add(Separator())
        // While drilled in the root has no row, so right-clicking the background must still offer
        // the rooted directory as a target (targetDir() falls back to it).
        if (node is FileNode || isConnection || node is FolderNode || panel.isReRooted) {
            group.add(PasteUploadAction(targetDir()))
            group.add(NewFolderAction(targetDir()))
            group.add(NewFileAction(targetDir()))
        }
        if (file != null && node is FileNode) {
            group.add(Separator())
            group.add(RenameAction(file))
            group.add(DeleteAction(file))
        }
        if (isConnection) {
            group.add(Separator())
            group.add(TestConnectionAction((node as ConnectionTreeNode).connectionId))
            group.add(SetStartDirAction(node.connectionId))
            group.add(EditServerAction(node.connectionId))
            group.add(RemoveServerAction(node.connectionId))
        }
        if (file != null) {
            group.add(Separator())
            group.add(PropertiesAction(file))
        }
        return group
    }

    /** The directory new files/pastes go to. EDT-safe: uses only cached VFS nodes. */
    private fun targetDir(): VirtualFile? =
        when (val node = panel.selectedNode()) {
            is FileNode -> if (node.file.isDirectory) node.file else node.file.parent
            is ConnectionTreeNode -> panel.startDirFileIfCached(node.connectionId)
            else -> panel.rootedDirFile // the hidden root of a drilled-in view
        }

    // ------------------------------------------------------------------
    // Toolbar
    // ------------------------------------------------------------------

    private inner class ReloadAction :
        AnAction("Reload", "Re-read this plugin's server list and the stored passwords", AllIcons.Actions.Refresh) {
        override fun actionPerformed(e: AnActionEvent) = panel.refreshConnections()
    }

    // ------------------------------------------------------------------
    // Servers of this plugin's own list (reachable from the empty-tree links, hence public)
    // ------------------------------------------------------------------

    fun addServer() {
        val dialog = ServerDialog(panel.project(), null)
        if (!dialog.showAndGet()) return
        val server = dialog.server ?: return
        panel.registry.save(server, dialog.password)
        SftpNotifications.info("Added '${server.name}' (${server.host}:${server.port}).")
        panel.onEdt { panel.selectConnection(server.id) }
    }

    private inner class AddServerAction :
        AnAction("Add Server…", "Add an SFTP server to this plugin's own list", AllIcons.General.Add) {
        override fun actionPerformed(e: AnActionEvent) = addServer()
    }

    /**
     * Reads `sftpUploader.xml` here and now - never on startup, never automatically - and copies what
     * the user ticks into the own list. Every outcome is reported because the user asked for it.
     */
    fun importServers() {
        val file = UploaderImport.optionsFile()
        when (val preview = UploaderImport.preview(file)) {
            is UploaderImport.Preview.NoFile -> SftpNotifications.info(
                "Nothing to import: this IDE product has no ${file.fileName} in ${file.parent}. " +
                    "Add servers with Add Server instead.",
            )

            is UploaderImport.Preview.Unreadable -> SftpNotifications.error(preview.message)
            is UploaderImport.Preview.Invalid -> SftpNotifications.error(preview.message)
            is UploaderImport.Preview.Found -> {
                if (preview.servers.isEmpty()) {
                    SftpNotifications.info("No SFTP servers in ${file.fileName}.")
                    return
                }
                val dialog = ImportServersDialog(panel.project(), preview.servers, preview.ignored) {
                    panel.registry.isImported(it)
                }
                if (!dialog.showAndGet()) return
                reportImport(panel.registry.importFrom(dialog.selected))
            }
        }
    }

    private fun reportImport(summary: ImportSummary) {
        if (summary.imported.isEmpty()) {
            when {
                summary.alreadyPresent.isNotEmpty() ->
                    SftpNotifications.info("Nothing to import: ${summary.alreadyPresent.size} server(s) are already in the list.")

                summary.skipped.isNotEmpty() ->
                    SftpNotifications.warn("Nothing imported: ${summary.skipped.joinToString("; ")}")
            }
            return
        }
        val withoutSecret = summary.imported.size - summary.secretsCopied
        SftpNotifications.info(
            buildString {
                append("Imported ${summary.imported.size} server(s) from SFTP Uploader")
                if (withoutSecret > 0) append(", $withoutSecret without a stored password (set it in Edit Server)")
                if (summary.alreadyPresent.isNotEmpty()) append("; ${summary.alreadyPresent.size} already imported")
                if (summary.skipped.isNotEmpty()) append("; ${summary.skipped.size} unusable")
                append(".")
            },
        )
    }

    private inner class ImportFromUploaderAction :
        AnAction(
            "Import from SFTP Uploader…",
            "Copy the servers of the SFTP Uploader plugin into this plugin's own list",
            AllIcons.Actions.Download,
        ) {
        override fun actionPerformed(e: AnActionEvent) = importServers()
    }

    private inner class EditServerAction(private val connectionId: String) :
        AnAction("Edit Server…", "Change this server's address, user or password", AllIcons.Actions.Edit) {
        override fun actionPerformed(e: AnActionEvent) {
            val existing = panel.registry.profile(connectionId) ?: return
            val dialog = ServerDialog(panel.project(), existing)
            if (!dialog.showAndGet()) return
            val server = dialog.server ?: return
            panel.registry.save(server, dialog.password)
            SftpNotifications.info("Saved '${server.name}' (${server.host}:${server.port}).")
        }
    }

    private inner class RemoveServerAction(private val connectionId: String) :
        AnAction("Remove Server…", "Remove this server here and forget its stored password", AllIcons.Actions.GC) {
        override fun actionPerformed(e: AnActionEvent) {
            val profile = panel.registry.profile(connectionId) ?: return
            val answer = Messages.showYesNoDialog(
                panel,
                "Remove '${profile.name}' from SFTP Explorer?\n\n" +
                    "Its stored password is deleted too. The SFTP Uploader's own settings are not touched.",
                "Remove Server",
                Messages.getWarningIcon(),
            )
            if (answer != Messages.YES) return
            panel.registry.remove(connectionId)
        }
    }

    private inner class NavigateAction :
        AnAction("Navigate to Path", "Open a remote path on the selected connection", AllIcons.Actions.Search) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(e: AnActionEvent) {
            // BGT: no tree access here; without a connection the dialog can't do anything either.
            e.presentation.isEnabled = panel.registryHasConnections()
        }

        override fun actionPerformed(e: AnActionEvent) {
            val connectionId = panel.selectedConnectionId() ?: panel.singleConnectionIdOrNull() ?: return
            val dialog = NavigateToPathDialog(panel, connectionId)
            if (dialog.showAndGet()) navigated(connectionId, dialog.enteredPath)
        }
    }

    private fun navigated(connectionId: String, path: String) {
        panel.background("Navigate") {
            val file = try {
                fs.refreshAndFindFileByPath(SftpPaths.remote(connectionId, path))
            } catch (error: SftpRemoteException) {
                onEdtNotify("Cannot open '$path': ${error.message}")
                return@background
            }
            if (file == null) {
                onEdtNotify("No such remote path: $path")
            } else {
                panel.onEdt { panel.selectAndExpand(file) }
            }
        }
    }

    private fun onEdtNotify(message: String) = panel.onEdt { SftpNotifications.warn(message) }

    private inner class RefreshAction :
        AnAction("Refresh", "Re-read the selected directory from the server", AllIcons.Actions.Restart) {
        override fun actionPerformed(e: AnActionEvent) = panel.refreshSelection()
    }

    private inner class OpenAction :
        AnAction("Open Selected", "Open the selected file in the editor", AllIcons.Actions.Edit) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun update(e: AnActionEvent) {
            // BGT: reads a volatile flag maintained by the tree's selection listener.
            e.presentation.isEnabled = panel.selectionIsFile
        }

        override fun actionPerformed(e: AnActionEvent) {
            (panel.selectedNode() as? FileNode)?.let { panel.openInEditor(it.file) }
        }
    }

    private inner class CollapseAction :
        AnAction("Collapse All", "Collapse the whole tree", AllIcons.Actions.Collapseall) {
        override fun actionPerformed(e: AnActionEvent) = panel.collapseAll()
    }

    // ------------------------------------------------------------------
    // Context actions
    // ------------------------------------------------------------------

    private inner class DownloadAsAction(private val file: VirtualFile) :
        AnAction("Download As…", null, AllIcons.Actions.Download) {
        override fun actionPerformed(e: AnActionEvent) {
            val descriptor = FileChooserDescriptor(true, false, false, false, false, false)
                .withFileFilter { it.isDirectory }
            val chosen = FileChooser.chooseFile(descriptor, panel, null, null) ?: return
            panel.project().let { project ->
                ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Downloading ${file.name}", true) {
                    override fun run(indicator: ProgressIndicator) {
                        indicator.isIndeterminate = false
                        indicator.text = "Downloading ${file.name}..."
                        try {
                            val bytes = fs.contentsToByteArray(file)
                            java.nio.file.Files.write(
                                java.nio.file.Paths.get(chosen.path),
                                bytes,
                            )
                            panel.onEdt { SftpNotifications.info("Downloaded to ${chosen.path}") }
                        } catch (error: Exception) {
                            panel.onEdt { SftpNotifications.error("Download failed: ${error.message}") }
                        }
                    }
                })
            }
        }
    }

    private inner class CopyPathAction(private val file: VirtualFile) :
        AnAction("Copy Path", "Copy the remote path", AllIcons.Actions.Copy) {
        override fun actionPerformed(e: AnActionEvent) {
            val remote = SftpPaths.remoteOf(file.path) ?: file.path
            CopyPasteManager.getInstance().setContents(StringSelection(remote))
        }
    }

    private inner class CopyUrlAction(private val file: VirtualFile) :
        AnAction("Copy URL", "Copy the sftp:// URL", AllIcons.Actions.Copy) {
        override fun actionPerformed(e: AnActionEvent) {
            CopyPasteManager.getInstance().setContents(StringSelection(file.url))
        }
    }

    private inner class PasteUploadAction(private val dir: VirtualFile?) :
        AnAction("Paste / Upload", "Upload files from the clipboard into this directory", AllIcons.Actions.MenuPaste) {
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = dir != null && localClipboardFiles() != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val files = localClipboardFiles() ?: return
            uploadLocalFiles(dir!!, files)
        }
    }

    private inner class NewFolderAction(private val dir: VirtualFile?) :
        AnAction("New Folder", "Create a directory on the server", AllIcons.Actions.NewFolder) {
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = dir != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val name = Messages.showInputDialog(panel, "Folder name:", "New Folder", Messages.getQuestionIcon()) ?: return
            panel.background("Create folder") {
                try {
                    val created = fs.createChildDirectory(null, dir!!, name)
                    panel.onEdt { panel.refreshAfterCreate(dir, created) }
                } catch (error: Exception) {
                    panel.reportError("Create folder '$name'", error)
                }
            }
        }
    }

    private inner class NewFileAction(private val dir: VirtualFile?) :
        AnAction("New File", "Create an empty file on the server", AllIcons.General.Add) {
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = dir != null
        }

        override fun actionPerformed(e: AnActionEvent) {
            val name = Messages.showInputDialog(panel, "File name:", "New File", Messages.getQuestionIcon()) ?: return
            panel.background("Create file") {
                try {
                    val created = fs.createChildFile(null, dir!!, name)
                    panel.onEdt {
                        panel.refreshAfterCreate(dir, created)
                        panel.openInEditor(created)
                    }
                } catch (error: Exception) {
                    panel.reportError("Create file '$name'", error)
                }
            }
        }
    }

    private inner class RenameAction(private val file: VirtualFile) :
        AnAction("Rename…", null, AllIcons.Actions.Edit) {
        override fun actionPerformed(e: AnActionEvent) {
            val newName = Messages.showInputDialog(panel, "New name:", "Rename", Messages.getQuestionIcon(), file.name, null) ?: return
            if (newName == file.name) return
            panel.background("Rename") {
                try {
                    fs.renameFile(null, file, newName)
                    panel.onEdt { panel.refreshAfterMove(file) }
                } catch (error: Exception) {
                    panel.reportError("Rename '${file.name}' -> '$newName'", error)
                }
            }
        }
    }

    private inner class DeleteAction(private val file: VirtualFile) :
        AnAction("Delete", "Delete the file or directory on the server", AllIcons.Actions.GC) {
        override fun actionPerformed(e: AnActionEvent) {
            val answer = Messages.showYesNoDialog(
                panel,
                "Delete '${file.name}'${if (file.isDirectory) " and everything inside it" else ""} on the server? This cannot be undone.",
                "Delete on Server",
                Messages.getWarningIcon(),
            )
            if (answer != Messages.YES) return
            val parent = file.parent
            panel.background("Delete") {
                try {
                    fs.deleteFile(null, file)
                    panel.onEdt {
                        (parent as? SftpFileSystem.SftpVirtualFile)?.let { panel.reloadNodeFor(it) }
                    }
                } catch (error: Exception) {
                    panel.reportError("Delete '${file.name}'", error)
                }
            }
        }
    }

    private inner class TestConnectionAction(private val connectionId: String) :
        AnAction("Test Connection", "Open an SFTP session and run pwd", AllIcons.Actions.Diff) {
        override fun actionPerformed(e: AnActionEvent) {
            val profile = panel.registry.profile(connectionId)
            if (profile == null) {
                SftpNotifications.warn("'${connectionId}' is no longer in the list — press Reload.")
                return
            }
            SftpConnectionTester(panel.project())
                .test(profile.toAddress(), panel.registry.password(profile))
        }
    }

    private inner class SetStartDirAction(private val connectionId: String) :
        AnAction("Set Start Directory…", "Directory shown under this connection", AllIcons.General.Settings) {
        override fun actionPerformed(e: AnActionEvent) {
            val current = panel.startDirOf(connectionId)
            val proposed = Messages.showInputDialog(panel, "Start directory on the server:", "Set Start Directory", Messages.getQuestionIcon(), current, null) ?: return
            settings.startDirs[connectionId] = proposed.trim()
            panel.onEdt {
                (panel.findConnectionNode(connectionId) as? ConnectionTreeNode)?.let { panel.loadChildren(it) }
            }
        }
    }

    private inner class PropertiesAction(private val file: VirtualFile) :
        AnAction("Properties", null, AllIcons.General.BalloonInformation) {
        override fun actionPerformed(e: AnActionEvent) = PropertiesDialog(panel.project(), file).show()
    }

    // ------------------------------------------------------------------
    // Shared uploads (Paste + drag&drop)
    // ------------------------------------------------------------------

    fun uploadLocalFiles(dir: VirtualFile, files: List<File>) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(panel.project(), "Uploading to ${dir.name}", true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    files.forEachIndexed { index, local ->
                        indicator.checkCanceled()
                        indicator.fraction = index.toDouble() / files.size.coerceAtLeast(1)
                        indicator.text2 = local.name
                        uploadOne(indicator, dir, local, local.name)
                    }
                    panel.onEdt { panel.reloadNodeFor(dir) }
                } catch (canceled: com.intellij.openapi.progress.ProcessCanceledException) {
                    throw canceled
                } catch (error: Exception) {
                    panel.onEdt { SftpNotifications.error("Upload failed: ${error.message}") }
                }
            }
        })
    }

    private fun uploadOne(indicator: ProgressIndicator, dir: VirtualFile, local: File, name: String) {
        indicator.checkCanceled()
        if (local.isDirectory) {
            val childDir = fs.createChildDirectory(null, dir, name)
            local.listFiles()?.forEach { uploadOne(indicator, childDir, it, it.name) }
        } else {
            val created = fs.createChildFile(null, dir, name)
            created.getOutputStream(null, -1, -1).use { output ->
                local.inputStream().use { it.copyTo(output, 64 * 1024) }
            }
        }
    }

    // ------------------------------------------------------------------

    private fun localClipboardFiles(): List<File>? {
        val clipboard = try {
            CopyPasteManager.getInstance().getContents(DataFlavor.javaFileListFlavor) as? List<*>
        } catch (error: Exception) {
            null
        } ?: return null
        return clipboard.filterIsInstance<File>().ifEmpty { null }
    }

    private fun Separator() = com.intellij.openapi.actionSystem.Separator()
}

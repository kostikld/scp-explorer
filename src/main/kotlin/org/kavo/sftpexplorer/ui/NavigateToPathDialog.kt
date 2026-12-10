package org.kavo.sftpexplorer.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import org.kavo.sftpexplorer.SftpExplorerSettings
import org.kavo.sftpexplorer.sftp.remoteName
import org.kavo.sftpexplorer.sftp.remoteParent
import org.kavo.sftpexplorer.vfs.SftpFileSystem
import org.kavo.sftpexplorer.vfs.SftpPaths
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.ComboBoxModel
import javax.swing.DefaultComboBoxModel
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

/**
 * BigDataTools-style "Navigate to Path": type a remote path on the connection; a completion popup
 * lists the children of the directory being typed (Tab accepts the first match, clicking a popup
 * row completes the segment).
 */
class NavigateToPathDialog(private val panel: SftpExplorerPanel, private val connectionId: String) :
    DialogWrapper(panel.project(), false) {

    private val model: ComboBoxModel<String> = DefaultComboBoxModel(
        (listOf(currentRemotePath()) + SftpExplorerSettings.getInstance().navigationHistory)
            .distinct().toTypedArray(),
    )
    private val combo = JComboBox(model).apply {
        isEditable = true
        selectedItem = currentRemotePath()
    }
    private val fs get() = panel.fileSystem

    /** The remote path the user confirmed. */
    var enteredPath: String = currentRemotePath()
        private set

    private var completionToken = 0
    private var completionPopup: JBPopup? = null

    /**
     * The remote directory of the last async completion and its unfiltered children, so Tab accepts
     * from memory: resolving it synchronously would `stat` and list on the EDT.
     */
    @Volatile
    private var lastCompletion: Pair<String, List<SftpFileSystem.SftpVirtualFile>>? = null

    init {
        title = "Navigate to Path — ${panel.registry.profile(connectionId)?.name ?: connectionId}"
        setOKButtonText("Go")
        init()
        editor()?.document?.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = scheduleCompletion()
        })
        editor()?.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_TAB) {
                    e.consume()
                    acceptBestCompletion()
                }
            }
        })
    }

    private fun editor(): JTextComponent? = combo.editor.editorComponent as? JTextComponent

    override fun createCenterPanel(): JComponent {
        val label = JBLabel("Remote path on ${panel.registry.profile(connectionId)?.host ?: connectionId}:")
        return FormBuilder.createFormBuilder()
            .addLabeledComponent(label, combo)
            .panel
            .apply { border = JBUI.Borders.empty(4, 0, 4, 8) }
    }

    override fun dispose() {
        completionPopup?.cancel()
        completionPopup = null
        super.dispose()
    }

    override fun doOKAction() {
        completionPopup?.cancel()
        val path = (combo.selectedItem as? String ?: "/").trim().ifBlank { "/" }
        enteredPath = if (path.startsWith("/")) path else "/$path"
        val history = SftpExplorerSettings.getInstance().navigationHistory
        history.remove(enteredPath)
        history.add(0, enteredPath)
        while (history.size > 20) history.removeAt(history.size - 1)
        super.doOKAction()
    }

    private fun currentRemotePath(): String {
        val file = panel.selectedFile() ?: return "/"
        val remote = SftpPaths.remoteOf(file.path) ?: return "/"
        return if (file.isDirectory) SftpPaths.normalizeRemote("$remote/") else remote
    }

    // ------------------------------------------------------------------
    // Completion
    // ------------------------------------------------------------------

    private fun scheduleCompletion() {
        val token = ++completionToken
        val typed = (combo.selectedItem as? String).orEmpty()
        if (typed.isBlank()) return
        val parent = remoteParent(typed)
        val partial = remoteName(typed).lowercase()
        ApplicationManager.getApplication().executeOnPooledThread {
            val children = try {
                (fs.findFileByPath(SftpPaths.remote(connectionId, parent)) as? SftpFileSystem.SftpVirtualFile)
                    ?.let { dir -> fs.childrenOf(dir).filterIsInstance<SftpFileSystem.SftpVirtualFile>() }
                    .orEmpty()
            } catch (error: Exception) {
                emptyList()
            }
            lastCompletion = parent to children
            val candidates = children
                .filter { it.name.lowercase().startsWith(partial) && it.name.lowercase() != partial }
                .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            if (candidates.isEmpty() || token != completionToken) return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater {
                if (token != completionToken || !combo.isShowing) return@invokeLater
                showCompletion(candidates.map { if (it.isDirectory) "${it.name}/" else it.name })
            }
        }
    }

    private fun showCompletion(candidates: List<String>) {
        completionPopup?.cancel()
        completionPopup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(candidates)
            .setRenderer(SimpleListCellRenderer.create("") { it })
            .setItemChosenCallback { chosen -> applyCompletion(chosen.removeSuffix("/")) }
            .setMovable(false)
            .setResizable(false)
            .createPopup()
        completionPopup?.showUnderneathOf(combo)
    }

    /** Completes the typed segment from the cached listing of its parent — never from the network. */
    private fun acceptBestCompletion() {
        val typed = (combo.selectedItem as? String) ?: return
        val parent = remoteParent(typed)
        val partial = remoteName(typed).lowercase()
        val children = lastCompletion?.takeIf { it.first == parent }?.second ?: return
        val match = children.firstOrNull { it.name.lowercase().startsWith(partial) } ?: return
        applyCompletion(match.name)
    }

    private fun applyCompletion(name: String) {
        val typed = (combo.selectedItem as? String) ?: return
        val parent = remoteParent(typed)
        combo.selectedItem = SftpPaths.normalizeRemote("$parent/$name")
        scheduleCompletion()
    }
}

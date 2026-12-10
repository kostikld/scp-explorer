package org.kavo.sftpexplorer.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import org.kavo.sftpexplorer.vfs.SftpFileSystem
import org.kavo.sftpexplorer.vfs.SftpPaths
import java.awt.Font
import javax.swing.JComponent
import javax.swing.JPanel

/** Read-only detail sheet for a remote file/directory. */
class PropertiesDialog(project: Project, private val file: com.intellij.openapi.vfs.VirtualFile) :
    DialogWrapper(project, false) {

    init {
        title = "Properties: ${file.name}"
        isResizable = false
        init()
    }

    override fun createCenterPanel(): JComponent {
        val node = file as? SftpFileSystem.SftpVirtualFile
        val entry = node?.entryOrNull()
        val builder = FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("Name:"), JBLabel(file.name))
            .addLabeledComponent(JBLabel("Type:"), JBLabel(if (file.isDirectory) "Directory" else "File"))
        if (entry != null) {
            builder
                .addLabeledComponent(JBLabel("Remote path:"), mono(entry.path))
                .addLabeledComponent(JBLabel("Size:"), JBLabel(SftpTreeRenderer.humanSize(entry.size)))
                .addLabeledComponent(JBLabel("Modified:"), JBLabel(SftpTreeRenderer.DATE_FORMAT.format(java.util.Date(entry.lastModified))))
                .addLabeledComponent(JBLabel("Permissions:"), mono(SftpTreeRenderer.permissions(entry.permissions)))
        }
        if (node?.connectionId != null) {
            val profile = SftpConnectionRegistryAccess.profile(node.connectionId!!)
            if (profile != null) {
                builder.addLabeledComponent(
                    JBLabel("Server:"),
                    JBLabel("${profile.name} — ${profile.username}@${profile.host}:${profile.port}"),
                )
            }
        }
        builder.addLabeledComponent(JBLabel("URL:"), mono(file.url))
        builder.addLabeledComponent(JBLabel("Writable:"), JBLabel(if (file.isWritable) "yes" else "no (size guard or read-only)"))
        return builder.panel.apply { border = JBUI.Borders.empty(4, 8, 4, 8) }
    }

    private fun mono(text: String) = JBLabel(text).apply { font = Font(Font.MONOSPACED, Font.PLAIN, font.size) }
}

/** Small accessor so the dialog does not need the panel; profile-only, no PasswordSafe read. */
private object SftpConnectionRegistryAccess {
    fun profile(connectionId: String): org.kavo.sftpexplorer.config.SftpServerProfile? =
        org.kavo.sftpexplorer.registry.SftpConnectionRegistry.getInstance().profile(connectionId)
}

package org.kavo.sftpexplorer.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import org.kavo.sftpexplorer.SftpNotifications
import org.kavo.sftpexplorer.config.SftpBrowserServers
import org.kavo.sftpexplorer.config.SftpServerProfile
import org.kavo.sftpexplorer.registry.SftpConnectionRegistry
import org.kavo.sftpexplorer.sftp.SftpAddress
import org.kavo.sftpexplorer.sftp.SftpClientService
import org.kavo.sftpexplorer.sftp.toAddress
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.ComboBoxModel
import javax.swing.DefaultComboBoxModel
import javax.swing.JComboBox
import javax.swing.JComponent

/**
 * Adds or edits one of this plugin's own servers. Nothing here touches the SFTP Uploader's settings:
 * an imported server is an ordinary local row after the import, editable like any other.
 *
 * The password field is write-only, like every PasswordSafe field in the IDE. Leaving it empty while
 * editing keeps the stored secret; on add it means "no secret yet", which the tree labels as such.
 */
class ServerDialog(private val project: Project, private val existing: SftpServerProfile?) :
    DialogWrapper(project, false) {

    private val nameField = JBTextField()
    private val hostField = JBTextField()
    private val portField = JBTextField().apply { columns = 6 }
    private val usernameField = JBTextField()
    private val passwordField = JBPasswordField()
    private val startDirField = JBTextField()
    private val folderCombo = JComboBox<String>(folderSuggestions()).apply {
        isEditable = true
        selectedItem = existing?.folder.orEmpty()
    }

    /** The confirmed server; null until the dialog is accepted. */
    var server: SftpServerProfile? = null
        private set

    /** The password to store: null means "leave the stored secret untouched", empty means "forget it". */
    var password: String? = null
        private set

    /** Declared before `init`: DialogWrapper#init builds the buttons, and this is one of them. */
    private val testAction = object : AbstractAction("Test Connection") {
        override fun actionPerformed(e: ActionEvent) {
            SftpConnectionTester(project).test(draft().toAddress(), secretForTest())
        }
    }

    init {
        title = if (existing == null) "Add SFTP Server" else "Edit SFTP Server — ${existing.name}"
        setOKButtonText(if (existing == null) "Add" else "OK")
        existing?.let {
            nameField.text = it.name
            hostField.text = it.host
            portField.text = it.port.toString()
            usernameField.text = it.username
            startDirField.text = it.sshDir
        }
        if (existing == null) portField.text = SftpBrowserServers.DEFAULT_PORT.toString()
        init()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent(JBLabel("Name:"), nameField, 1, false)
        .addLabeledComponent(JBLabel("Host:"), hostField, 1, false)
        .addLabeledComponent(JBLabel("Port:"), portField, 1, false)
        .addLabeledComponent(JBLabel("Username:"), usernameField, 1, false)
        .addLabeledComponent(JBLabel("Password:"), passwordField, 1, false)
        .addLabeledComponent(JBLabel("Start directory:"), startDirField, 1, false)
        .addLabeledComponent(JBLabel("Group (folder):"), folderCombo, 1, false)
        .panel
        .apply { border = JBUI.Borders.empty(4, 0, 4, 8) }

    override fun createActions(): Array<Action> = arrayOf(testAction, okAction, cancelAction)

    override fun doValidate(): ValidationInfo? {
        if (hostField.text.isBlank()) return ValidationInfo("Host is required", hostField)
        if (usernameField.text.isBlank()) return ValidationInfo("Username is required", usernameField)
        val port = portField.text.trim().ifBlank { SftpBrowserServers.DEFAULT_PORT.toString() }
        if (port.toIntOrNull() !in 1..65535) return ValidationInfo("Port must be between 1 and 65535", portField)
        return null
    }

    override fun doOKAction() {
        server = draft()
        val typed = String(passwordField.password)
        password = when {
            typed.isNotEmpty() -> typed
            existing == null -> ""
            else -> null
        }
        super.doOKAction()
    }

    /** The form as a profile: validation has run before this is used. */
    private fun draft(): SftpServerProfile = SftpServerProfile(
        id = existing?.id ?: SftpConnectionRegistry.newConnectionId(),
        name = nameField.text.trim().ifBlank { hostField.text.trim() },
        folder = normalizeFolder(folderCombo.editor.item?.toString()),
        host = hostField.text.trim(),
        port = portField.text.trim().toIntOrNull() ?: SftpBrowserServers.DEFAULT_PORT,
        username = usernameField.text.trim(),
        credentialsId = "",
        sshDir = startDirField.text.trim(),
        importedFrom = existing?.importedFrom,
    )

    private fun secretForTest(): String? {
        String(passwordField.password).takeIf { it.isNotEmpty() }?.let { return it }
        val profile = existing?.let { SftpConnectionRegistry.getInstance().profile(it.id) } ?: return null
        return SftpConnectionRegistry.getInstance().password(profile)
    }

    private fun normalizeFolder(folder: String?): String = folder.orEmpty().trim().trim('/')

    private companion object {
        /** The folders already used, so grouping a new server is a pick rather than a retyped name. */
        fun folderSuggestions(): ComboBoxModel<String> =
            DefaultComboBoxModel(SftpConnectionRegistry.getInstance().folders().toTypedArray())
    }
}

/**
 * Runs a "can we log in and open SFTP" check against [SftpAddress] in a cancellable modal task, so
 * both the tool window's *Test Connection* and the server dialog report it the same way.
 */
class SftpConnectionTester(private val project: Project) {

    fun test(address: SftpAddress, password: String?) {
        val where = "${address.username}@${address.host}:${address.port}"
        ProgressManager.getInstance().run(object : Task.Modal(project, "Testing connection to ${address.host}...", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.text = "Connecting to $where..."
                val failure = try {
                    project.service<SftpClientService>()
                        .testConnection(address, password) { ProgressManager.checkCanceled() }
                    null
                } catch (canceled: com.intellij.openapi.progress.ProcessCanceledException) {
                    throw canceled
                } catch (error: Exception) {
                    error.message ?: error.javaClass.simpleName
                }
                ApplicationManager.getApplication().invokeLater {
                    if (failure == null) SftpNotifications.info("Connected to $where")
                    else SftpNotifications.error("Cannot connect to $where: $failure")
                }
            }
        })
    }
}

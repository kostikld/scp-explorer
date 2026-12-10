package org.kavo.sftpexplorer.ui

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import org.kavo.sftpexplorer.config.SftpServerProfile
import org.kavo.sftpexplorer.config.UploaderImport
import java.awt.BorderLayout
import java.awt.Component
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * One-shot import of the SFTP Uploader's servers into this plugin's own list.
 *
 * Copy, not link: what is confirmed here becomes a normal local server and the uploader's file is
 * never written. Rows that are already in the list (same id, or the same host/port/username) are
 * shown disabled, so pressing Import twice is harmless.
 */
class ImportServersDialog(
    project: Project,
    candidates: List<SftpServerProfile>,
    private val notes: List<String>,
    isDuplicate: (SftpServerProfile) -> Boolean,
) : DialogWrapper(project, false) {

    private class Row(val profile: SftpServerProfile, val duplicate: Boolean) {
        val check: JBCheckBox = JBCheckBox(label()).apply { isSelected = !duplicate }

        init {
            check.isEnabled = !duplicate
        }

        private fun label(): String = buildString {
            append(profile.name.ifBlank { profile.host })
            append("  —  ")
            append(profile.host)
            if (profile.port != DEFAULT_PORT) append(":${profile.port}")
            append("  ·  ${profile.username}")
            if (profile.folder.isNotBlank()) append("  ·  ${profile.folder}")
            if (duplicate) append("   (already imported)")
        }
    }

    private val rows = candidates.map { Row(it, isDuplicate(it)) }

    /** The profiles the user confirmed; empty when nothing was ticked. */
    val selected: List<SftpServerProfile> get() = rows.filter { it.check.isSelected }.map { it.profile }

    init {
        title = "Import from SFTP Uploader"
        setOKButtonText("Import")
        isOKActionEnabled = rows.any { !it.duplicate }
        init()
    }

    override fun createCenterPanel(): JComponent {
        val list = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(2, 4)
        }
        rows.forEach { row -> list.add(row.check.also { it.alignmentX = Component.LEFT_ALIGNMENT }) }
        if (rows.isEmpty()) list.add(JBLabel("No SFTP servers in ${UploaderImport.optionsFile().fileName}."))

        val scroll = JBScrollPane(list).apply {
            preferredSize = JBUI.size(560, (rows.size.coerceIn(1, 8)) * 26 + 24)
            border = JBUI.Borders.empty()
        }

        val header = JBLabel(
            "<html>Servers found in <b>${UploaderImport.optionsFile().toString().escape()}</b>. Every imported server " +
                "is copied into this plugin's own list, its password included; the two configurations stay " +
                "independent afterwards.${notesBlock(notes)}</html>",
        )

        return JPanel(BorderLayout(JBUI.scale(0), JBUI.scale(6))).apply {
            add(header, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }
    }

    private fun notesBlock(notes: List<String>): String {
        if (notes.isEmpty()) return ""
        val shown = notes.take(3).joinToString("; ") { it.escape() }
        val more = if (notes.size > 3) " (+${notes.size - 3} more)" else ""
        return "<br><br><font color='gray'>Skipped while reading: $shown$more</font>"
    }

    private fun String.escape(): String = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private companion object {
        const val DEFAULT_PORT = 22
    }
}

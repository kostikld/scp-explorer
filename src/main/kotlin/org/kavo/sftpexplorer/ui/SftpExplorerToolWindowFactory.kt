package org.kavo.sftpexplorer.ui

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Queryable
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import org.kavo.sftpexplorer.vfs.SftpFileSystem

/**
 * The "SFTP Explorer" tool window (right stripe). Its own server list is read as soon as the window
 * content is created; the SFTP Uploader's configuration is only ever read on demand, by the
 * *Import from SFTP Uploader* command.
 */
class SftpExplorerToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = SftpExplorerPanel(project, toolWindow)
        Disposer.register(toolWindow.disposable, panel as Disposable)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
        panel.refreshConnections()
    }

    override fun init(toolWindow: ToolWindow) {
        toolWindow.stripeTitle = "SFTP"
    }
}

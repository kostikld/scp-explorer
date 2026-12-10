package org.kavo.sftpexplorer

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType

/** Balloon + event-log notifications of this plugin (group "SFTP Explorer" in plugin.xml). */
object SftpNotifications {

    private const val GROUP_ID = "SFTP Explorer"

    fun info(content: String) = notify(content, NotificationType.INFORMATION)

    fun warn(content: String) = notify(content, NotificationType.WARNING)

    fun error(content: String) = notify(content, NotificationType.ERROR)

    private fun notify(content: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(GROUP_ID)
            ?.createNotification(content, type)
            ?.notify(null)
    }
}

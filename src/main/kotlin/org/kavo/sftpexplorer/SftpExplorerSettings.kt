package org.kavo.sftpexplorer

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/**
 * The explorer's own persisted state (`sftpExplorer.xml`) - UI settings only, never credentials.
 * Connections themselves live in `sftpBrowserServers.xml` (see `SftpBrowserServers`); this file only
 * stores per-connection start-directory overrides, the *Navigate to Path* history and the size guard.
 */
@Service(Service.Level.APP)
@State(name = "SftpExplorerSettings", storages = [Storage("sftpExplorer.xml")])
class SftpExplorerSettings : PersistentStateComponent<SftpExplorerSettings> {

    /** Files above this size open read-only (no save-back buffering). 0 disables the guard. */
    var sizeGuardMb: Int = DEFAULT_SIZE_GUARD_MB

    /** Connection id -> remote start directory; empty/absent means the profile's sshDir or "/". */
    val startDirs: MutableMap<String, String> = HashMap()

    /** Recent "Navigate to Path" inputs, newest first. */
    val navigationHistory: MutableList<String> = ArrayList()

    override fun getState(): SftpExplorerSettings = this

    override fun loadState(state: SftpExplorerSettings) {
        sizeGuardMb = state.sizeGuardMb
        startDirs.clear()
        startDirs.putAll(state.startDirs)
        navigationHistory.clear()
        navigationHistory.addAll(state.navigationHistory)
    }

    companion object {
        const val DEFAULT_SIZE_GUARD_MB = 32

        fun getInstance(): SftpExplorerSettings =
            ApplicationManager.getApplication().getService(SftpExplorerSettings::class.java)
    }
}

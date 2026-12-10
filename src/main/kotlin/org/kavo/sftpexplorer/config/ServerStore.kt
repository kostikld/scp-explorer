package org.kavo.sftpexplorer.config

/** Where this plugin's own server list lives; the platform-backed implementation is [SftpBrowserServers]. */
interface ServerStore {
    /** An immutable snapshot, safe to read from background threads. */
    fun read(): List<SftpServerProfile>

    /** Replaces the whole list. */
    fun write(servers: List<SftpServerProfile>)
}

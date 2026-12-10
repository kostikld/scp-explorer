package org.kavo.sftpexplorer.config

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.annotations.Attribute

/**
 * This plugin's own server list, persisted in `options/sftpBrowserServers.xml`.
 *
 * The explorer is standalone: the connections it shows live here and nowhere else. The SFTP Uploader's
 * `sftpUploader.xml` is read on demand only, when the user runs *Import from SFTP Uploader* (see
 * [UploaderImport]), and never written - so each plugin works on its own and neither can corrupt the
 * other's settings.
 *
 * No secret is ever stored in this file: [Server.secretKey] only names the PasswordSafe entry.
 */
@Service(Service.Level.APP)
@State(name = "SftpBrowserServers", storages = [Storage("sftpBrowserServers.xml")])
class SftpBrowserServers : PersistentStateComponent<SftpBrowserServers.State>, ServerStore {

    /** The persisted form of one server. Public bean properties, defaults are omitted by the serializer. */
    class Server {
        @Attribute("id") var id: String = ""
        @Attribute("name") var name: String = ""
        @Attribute("folder") var folder: String = ""
        @Attribute("host") var host: String = ""
        @Attribute("port") var port: Int = DEFAULT_PORT
        @Attribute("username") var username: String = ""
        @Attribute("sshDir") var sshDir: String = ""
        @Attribute("secretKey") var secretKey: String = ""
        @Attribute("importedFrom") var importedFrom: String = ""

        constructor()

        constructor(profile: SftpServerProfile) {
            id = profile.id
            name = profile.name
            folder = profile.folder
            host = profile.host
            port = profile.port
            username = profile.username
            sshDir = profile.sshDir
            secretKey = profile.secretKey.orEmpty()
            importedFrom = profile.importedFrom.orEmpty()
        }

        fun toProfile(): SftpServerProfile {
            val key = secretKey.ifBlank { SecretsResolver.browserKey(id) }
            return SftpServerProfile(
                id = id,
                name = name.ifBlank { host },
                folder = folder,
                host = host,
                port = if (port > 0) port else DEFAULT_PORT,
                username = username,
                credentialsId = "",
                sshDir = sshDir,
                secretKey = key,
                importedFrom = importedFrom.ifBlank { null },
            )
        }
    }

    /** The serialized state: `<option name="servers"><list><Server .../></list></option>`. */
    class State {
        var servers: MutableList<Server> = ArrayList()
    }

    private val current = State()

    override fun getState(): State = current

    override fun loadState(state: State) = synchronized(this) {
        current.servers = ArrayList(state.servers)
    }

    @Synchronized
    override fun read(): List<SftpServerProfile> = current.servers.map { it.toProfile() }

    @Synchronized
    override fun write(servers: List<SftpServerProfile>) {
        current.servers = ArrayList(servers.map { Server(it) })
    }

    companion object {
        const val DEFAULT_PORT = 22

        fun getInstance(): SftpBrowserServers =
            ApplicationManager.getApplication().getService(SftpBrowserServers::class.java)
    }
}

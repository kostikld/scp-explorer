package org.kavo.sftpexplorer.config

import com.intellij.openapi.util.JDOMUtil
import org.jdom.Element

/**
 * Hand-rolled reader for the SFTP Uploader's persisted `options/sftpUploader.xml`. Called only by
 * [UploaderImport], i.e. only when the user asks to import servers - never on startup.
 *
 * The format is `PersistentStateComponent` XML written by the uploader plugin:
 * ```
 * <application>
 *   <component name="SftpUploaderSettings">
 *     <option name="servers"><list><ServerProfile><option name="..." value="..."/>...</ServerProfile></list></option>
 *     <option name="folders"><list><option value="..."/></list></option>
 *     ...
 *   </component>
 * </application>
 * ```
 * It is an internal format of another plugin, so parsing is deliberately defensive:
 * unknown tags are ignored and one broken profile only drops that profile, never the whole list.
 * Enum options serialize as strings (`<option name="type" value="LOCAL"/>`); an absent option means
 * the field default (xmlb omits default values), so `port` absent means 22 and `type` absent means SFTP.
 */
object UploaderConfigParser {

    const val COMPONENT_NAME = "SftpUploaderSettings"
    const val FILE_NAME = "sftpUploader.xml"

    @Throws(org.jdom.JDOMException::class)
    fun parse(xml: String): UploaderConfig {
        val root: Element = JDOMUtil.load(xml)
        val component = findComponent(root) ?: return UploaderConfig()

        val ignored = mutableListOf<String>()
        val servers = mutableListOf<SftpServerProfile>()
        parseServers(component, servers, ignored)

        val folders = parseFolders(component).toMutableList()
        // Servers may name folders that are not in the explicit folders list; group them anyway.
        servers.map { it.folder }.filter { it.isNotBlank() }.distinct().forEach { folders.add(it) }

        return UploaderConfig(
            servers = servers,
            folders = folders.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted(),
            ignored = ignored,
        )
    }

    private fun findComponent(root: Element): Element? {
        if (root.name == "component" && root.getAttributeValue("name") == COMPONENT_NAME) return root
        val children: List<Element> = root.getChildren("component")
        for (child in children) {
            if (child.getAttributeValue("name") == COMPONENT_NAME) return child
        }
        // The file may be saved without the surrounding <application> wrapper.
        if (root.getAttributeValue("name") == COMPONENT_NAME) return root
        return null
    }

    private fun parseServers(component: Element, servers: MutableList<SftpServerProfile>, ignored: MutableList<String>) {
        val listElement = optionList(component, "servers") ?: return
        val profiles: List<Element> = listElement.getChildren("ServerProfile")
        for (profileElement in profiles) {
            val profile = parseProfile(profileElement, ignored) ?: continue
            servers.add(profile)
        }
    }

    private fun parseProfile(element: Element, ignored: MutableList<String>): SftpServerProfile? {
        return try {
            val id = optionValue(element, "id").orEmpty()
            val host = optionValue(element, "host").orEmpty()
            val username = optionValue(element, "username").orEmpty()
            val type = optionValue(element, "type")?.uppercase() ?: "SFTP"
            val label = host.ifBlank { id }.ifBlank { "<no id>" }

            if (id.isEmpty()) {
                ignored.add("profile without id (host $host)")
                return null
            }
            if (type != "SFTP") {
                // The `local` profile and any future non-SFTP types are the uploader's business.
                return null
            }
            if (id == LOCAL_PROFILE_ID) return null
            if (host.isBlank() || username.isBlank()) {
                ignored.add("profile '$label': host or username missing")
                return null
            }
            SftpServerProfile(
                id = id,
                name = optionValue(element, "name").orEmpty().ifBlank { host },
                folder = normalizeFolder(optionValue(element, "folder")),
                host = host,
                port = optionValue(element, "port")?.toIntOrNull() ?: 22,
                username = username,
                credentialsId = optionValue(element, "credentialsId").orEmpty(),
                // `sshDir` is the per-server start folder of the uploader; the legacy `basePath` tag
                // belongs to the renamed `localDir` (the LOCAL profile's copy target) and is ignored here.
                sshDir = optionValue(element, "sshDir").orEmpty(),
            )
        } catch (error: RuntimeException) {
            ignored.add("unreadable profile element: ${error.message}")
            null
        }
    }

    private fun parseFolders(component: Element): List<String> {
        val listElement = optionList(component, "folders") ?: return emptyList()
        val options: List<Element> = listElement.getChildren("option")
        return options.mapNotNull { it.getAttributeValue("value") }
    }

    private fun optionList(component: Element, optionName: String): Element? {
        val options: List<Element> = component.getChildren("option")
        return options.firstOrNull { it.getAttributeValue("name") == optionName }?.getChild("list")
    }

    private fun optionValue(parent: Element, name: String): String? {
        val options: List<Element> = parent.getChildren("option")
        return options.firstOrNull { it.getAttributeValue("name") == name }?.getAttributeValue("value")
    }

    private const val LOCAL_PROFILE_ID = "local"

    private fun normalizeFolder(folder: String?): String =
        folder.orEmpty().trim().trim('/')
}

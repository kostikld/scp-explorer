package org.kavo.sftpexplorer.config

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import java.nio.file.Files
import java.nio.file.Path

/**
 * The single place this plugin reads the SFTP Uploader's configuration.
 *
 * Nothing here runs automatically: the explorer works from its own list ([SftpBrowserServers]) and
 * `options/sftpUploader.xml` is only read when the user asks to import servers from it. A missing
 * file is the normal answer (the uploader is not installed, or has nothing configured yet), so it is
 * reported as a plain result - no logging, no notification. Only a file that exists but cannot be
 * read or parsed is worth showing to the user, and only because they pressed the button.
 */
object UploaderImport {

    /** The file the uploader's `PersistentStateComponent` writes in THIS IDE product's options dir. */
    fun optionsFile(): Path = Path.of(PathManager.getOptionsPath(), UploaderConfigParser.FILE_NAME)

    /** Whether the uploader has saved anything here; drives action enablement and empty-state text. */
    fun isAvailable(optionsFile: Path = optionsFile()): Boolean = Files.isRegularFile(optionsFile)

    sealed interface Preview {
        /** Servers the uploader has configured, plus notes about profiles that could not be used. */
        data class Found(val servers: List<SftpServerProfile>, val ignored: List<String>) : Preview
        object NoFile : Preview
        data class Unreadable(val message: String) : Preview
        data class Invalid(val message: String) : Preview
    }

    fun preview(optionsFile: Path = optionsFile()): Preview {
        if (!Files.isRegularFile(optionsFile)) return Preview.NoFile
        val xml = try {
            String(Files.readAllBytes(optionsFile), Charsets.UTF_8)
        } catch (error: Exception) {
            logger<UploaderImport>().warn("cannot read ${optionsFile.fileName}", error)
            return Preview.Unreadable("Cannot read ${optionsFile.fileName}: ${error.message}")
        }
        return try {
            val config = UploaderConfigParser.parse(xml)
            Preview.Found(config.servers, config.ignored)
        } catch (error: org.jdom.JDOMException) {
            logger<UploaderImport>().warn("cannot parse ${optionsFile.fileName}", error)
            Preview.Invalid("Cannot parse ${optionsFile.fileName}: ${error.message}")
        }
    }
}

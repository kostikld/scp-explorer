package org.kavo.sftpexplorer.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fixture mirrors the real `options/sftpUploader.xml` written by the SFTP Uploader
 * (PersistentStateComponent format, enums as strings, defaults omitted, extra tags the
 * explorer must ignore: credentials list, mappings, actions, facilities).
 */
class UploaderConfigParserTest {

    private val fixture = javaClass.getResourceAsStream("/fixtures/sftpUploader.xml")!!
        .reader(Charsets.UTF_8).readText()

    @Test
    fun `parses sftp profiles from the real uploader format`() {
        val config = UploaderConfigParser.parse(fixture)

        assertEquals(listOf("dev161", "ci179"), config.servers.map { it.name })

        val dev = config.servers.first { it.id == "0100edaa-797b-45bd-87c1-92efa7b1f4b1" }
        assertEquals("10.122.24.161", dev.host)
        assertEquals(22, dev.port) // absent option -> default
        assertEquals("netcrk", dev.username)
        assertEquals("6ade21ae-c7a9-43d6-9364-b314098083f9", dev.credentialsId)
        assertEquals("/u02/app", dev.sshDir)
        assertEquals("", dev.folder)

        val ci = config.servers.first { it.id == "da9f3ebb-98d7-4e04-ae86-1274bb485ae3" }
        assertEquals(2222, ci.port)
        assertEquals("CI", ci.folder)
        assertEquals("", ci.credentialsId)
        assertEquals("", ci.sshDir)
    }

    @Test
    fun `skips the local profile and notes unusable ones`() {
        val config = UploaderConfigParser.parse(fixture)

        assertTrue("local profile must not leak", config.servers.none { it.id == "local" })
        assertTrue("profile without host must be ignored, not crash", config.ignored.any { "broken-1" in it })
    }

    @Test
    fun `folders come from the explicit list plus server folders`() {
        val config = UploaderConfigParser.parse(fixture)
        assertEquals(listOf("CI", "PROD"), config.folders)
    }

    @Test
    fun `unrelated and missing components yield an empty config`() {
        val empty = UploaderConfigParser.parse("<application><component name=\"Other\"><option name=\"x\" value=\"y\"/></component></application>")
        assertEquals(emptyList<SftpServerProfile>(), empty.servers)
        assertEquals(emptyList<String>(), empty.folders)

        val bare = UploaderConfigParser.parse("<application/>")
        assertEquals(emptyList<SftpServerProfile>(), bare.servers)
    }

    @Test
    fun `one broken profile does not drop the others`() {
        val xml = """
            <application><component name="SftpUploaderSettings"><option name="servers"><list>
              <ServerProfile>
                <option name="host" value="a.invalid" /><option name="id" value="ok-1" /><option name="username" value="u" />
              </ServerProfile>
              <ServerProfile><option name="port" value="not-a-number"/></ServerProfile>
              <ServerProfile>
                <option name="host" value="b.invalid" /><option name="id" value="ok-2" /><option name="username" value="u" />
              </ServerProfile>
            </list></option></component></application>
        """.trimIndent()
        val config = UploaderConfigParser.parse(xml)
        assertEquals(listOf("ok-1", "ok-2"), config.servers.map { it.id })
        // The port-less/blank-host profile is reported as ignored, the list survives.
        assertTrue(config.ignored.isNotEmpty())
    }

    @Test
    fun `folder values are trimmed of slashes and whitespace`() {
        val xml = """
            <component name="SftpUploaderSettings"><option name="servers"><list>
              <ServerProfile>
                <option name="host" value="a.invalid" /><option name="id" value="x" />
                <option name="username" value="u" /><option name="folder" value=" /team/prod/ " />
              </ServerProfile>
            </list></option></component>
        """.trimIndent()
        assertEquals("team/prod", UploaderConfigParser.parse(xml).servers.single().folder)
    }

    @Test
    fun `name falls back to the host when absent`() {
        val xml = """
            <component name="SftpUploaderSettings"><option name="servers"><list>
              <ServerProfile>
                <option name="host" value="a.invalid" /><option name="id" value="x" /><option name="username" value="u" />
              </ServerProfile>
            </list></option></component>
        """.trimIndent()
        assertEquals("a.invalid", UploaderConfigParser.parse(xml).servers.single().name)
    }
}

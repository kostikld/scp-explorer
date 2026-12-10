package org.kavo.sftpexplorer.config

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import org.kavo.sftpexplorer.registry.SftpConnectionRegistry

/**
 * The production wiring, inside a running platform: the own server list is an application service the
 * registry reaches without any test seam, and it must survive a save/load cycle exactly as written.
 */
class SftpBrowserServersPlatformTest : BasePlatformTestCase() {

    private val servers get() = SftpBrowserServers.getInstance()
    private val registry get() = SftpConnectionRegistry.getInstance()

    private fun server(id: String, name: String, folder: String = "") = SftpServerProfile(
        id = id,
        name = name,
        folder = folder,
        host = "$id.example.invalid",
        port = 2222,
        username = "deploy",
        credentialsId = "",
        sshDir = "/var/www",
        secretKey = SecretsResolver.browserKey(id),
    )

    override fun tearDown() {
        try {
            servers.write(emptyList())
        }
        finally {
            super.tearDown()
        }
    }

    fun testServiceIsResolvableAndRoundTripsThroughXml() {
        servers.write(listOf(server("a", "Alpha", folder = "PROD"), server("b", "Beta")))
        val before = servers.read()

        val element = XmlSerializer.serialize(servers.state)
        servers.loadState(XmlSerializer.deserialize(element, SftpBrowserServers.State::class.java))

        assertEquals(before, servers.read())
        assertEquals("PROD", servers.read().first().folder)
    }

    fun testRegistryReadsTheOwnListWithoutAnyInjection() {
        servers.write(listOf(server("a", "Alpha")))

        assertTrue(registry.hasConnections())
        assertEquals(listOf("a"), registry.connections().map { it.profile.id })
        assertEquals("a.example.invalid", registry.connection("a")!!.profile.host)
        assertEquals("an uploader profile is never in the list", null, registry.connection("uploader-1"))
    }

    fun testSaveAndRemoveThroughTheDefaultStore() {
        val saved = registry.save(server("fresh", "Fresh"), null)

        assertEquals(SecretsResolver.browserKey("fresh"), saved.secretKey)
        assertEquals(listOf("fresh"), registry.connections().map { it.profile.id })

        assertTrue(registry.remove("fresh"))
        assertFalse(registry.hasConnections())
    }
}

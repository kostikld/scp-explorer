package org.kavo.sftpexplorer.config

import com.intellij.util.xmlb.XmlSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The own list must survive a save/load cycle through the platform's XML serializer, because that is
 * the only copy the plugin has: what is written to `sftpBrowserServers.xml` is what the user has.
 */
class SftpBrowserServersTest {

    private fun roundTrip(profiles: List<SftpServerProfile>): List<SftpServerProfile> {
        val written = SftpBrowserServers()
        written.write(profiles)

        val element = XmlSerializer.serialize(written.state)
        val readBack = SftpBrowserServers()
        readBack.loadState(XmlSerializer.deserialize(element, SftpBrowserServers.State::class.java))
        return readBack.read()
    }

    private fun profile(id: String, name: String = "Server $id", folder: String = "", sshDir: String = "/srv/app") =
        SftpServerProfile(
            id = id,
            name = name,
            folder = folder,
            host = "example.invalid",
            port = 2222,
            username = "deploy",
            credentialsId = "",
            sshDir = sshDir,
            secretKey = SecretsResolver.browserKey(id),
            importedFrom = SecretsResolver.profileKey("uploader-$id"),
        )

    @Test
    fun `every field survives the round trip`() {
        val restored = roundTrip(listOf(profile("a-1", folder = "PROD/deploy")))

        assertEquals(1, restored.size)
        assertEquals(profile("a-1", folder = "PROD/deploy").copy(secretKey = SecretsResolver.browserKey("a-1")), restored.single())
    }

    @Test
    fun `an empty list round trips as an empty list`() {
        assertEquals(emptyList<SftpServerProfile>(), roundTrip(emptyList()))
    }

    @Test
    fun `a row without a key or port still gets this plugin's defaults`() {
        val bare = SftpServerProfile("b-1", "B", "", "h", 0, "u", "", "")
        val restored = roundTrip(listOf(bare)).single()

        assertEquals(SecretsResolver.browserKey("b-1"), restored.secretKey)
        assertEquals(SftpBrowserServers.DEFAULT_PORT, restored.port)
        assertNull("an absent source stays absent", restored.importedFrom)
    }

    @Test
    fun `read returns snapshots the caller cannot corrupt the store with`() {
        val store = SftpBrowserServers()
        store.write(listOf(profile("a-1")))

        val first = store.read()
        store.write(emptyList())

        assertEquals("a snapshot keeps its content", 1, first.size)
        assertTrue(store.read().isEmpty())
    }
}

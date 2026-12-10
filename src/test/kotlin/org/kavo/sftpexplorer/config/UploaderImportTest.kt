package org.kavo.sftpexplorer.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

/**
 * The import source is another plugin's private file, so every outcome is a value the caller shows on
 * request only: a missing file is the normal case and must not look like a failure.
 */
class UploaderImportTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val fixture = javaClass.getResourceAsStream("/fixtures/sftpUploader.xml")!!
        .reader(Charsets.UTF_8).readText()

    private fun written(xml: String): Path = temp.newFile("sftpUploader.xml").toPath().also {
        Files.write(it, xml.toByteArray(Charsets.UTF_8))
    }

    @Test
    fun `a missing file is reported without reading anything`() {
        val absent = temp.root.toPath().resolve("nowhere").resolve("sftpUploader.xml")

        assertEquals(UploaderImport.Preview.NoFile, UploaderImport.preview(absent))
        assertEquals(false, UploaderImport.isAvailable(absent))
    }

    @Test
    fun `the uploader's profiles are offered with its own secret keys`() {
        val file = written(fixture)
        val preview = UploaderImport.preview(file)

        assertTrue("expected Found, got $preview", preview is UploaderImport.Preview.Found)
        val found = preview as UploaderImport.Preview.Found
        assertEquals(listOf("dev161", "ci179"), found.servers.map { it.name })
        assertEquals(
            listOf(
                SecretsResolver.credentialsKey("6ade21ae-c7a9-43d6-9364-b314098083f9"),
                SecretsResolver.profileKey("0100edaa-797b-45bd-87c1-92efa7b1f4b1"),
            ),
            found.servers.first().secretKeys,
        )
        assertNull("an offered profile is never owned by this plugin", found.servers.first().secretKey)
        assertTrue(found.ignored.isNotEmpty())
        assertEquals(true, UploaderImport.isAvailable(file))
    }

    @Test
    fun `a file that is not the uploader's yields no servers`() {
        val preview = UploaderImport.preview(written("<application><component name=\"Other\"/></application>"))

        assertEquals(emptyList<SftpServerProfile>(), (preview as UploaderImport.Preview.Found).servers)
    }

    @Test
    fun `broken xml is a result, never an exception`() {
        val preview = UploaderImport.preview(written("<application><component name=\"SftpUploaderSettings\">"))

        assertTrue("expected Invalid, got $preview", preview is UploaderImport.Preview.Invalid)
        assertTrue((preview as UploaderImport.Preview.Invalid).message.contains("sftpUploader.xml"))
    }
}

package app.sightline.update

import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NewVersionTest {
    @get:Rule val folder = TemporaryFolder()
    private val bytes = ByteArray(200_000) { (it * 7).toByte() }
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun describe(file: String = "next.apk", sha256: String = hash, size: Int = bytes.size): URL {
        val json = File(folder.root, "update.json")
        json.writeText("""{"versionCode":7,"versionName":"1.2","file":"$file","size":$size,"sha256":"$sha256","notes":["a","b"]}""")
        File(folder.root, "next.apk").writeBytes(bytes)
        return json.toURI().toURL()
    }

    private fun load(from: URL) = NewVersion.load(NewVersion.ask(from), File(folder.root, "kept"), { true }) { }

    @Test
    fun `the right file is loaded once and then kept`() {
        val from = describe()
        assertEquals(listOf("a", "b"), NewVersion.ask(from).notes)
        assertEquals(bytes.toList(), load(from).readBytes().toList())
        File(folder.root, "next.apk").delete()
        load(from)
    }

    @Test
    fun `a changed, longer or cut file is refused`() {
        assertThrows(IOException::class.java) { load(describe(sha256 = "0".repeat(64))) }
        assertThrows(IOException::class.java) { load(describe(size = bytes.size - 1)) }
        assertThrows(IOException::class.java) { load(describe(size = bytes.size + 1)) }
        assertFalse(File(folder.root, "kept").listFiles()!!.any { it.extension == "apk" })
    }

    @Test
    fun `a file from anywhere else is refused`() {
        for (file in listOf("https://example.com/next.apk", "../next.apk", "//example.com/next.apk", "a/next.apk", "")) {
            assertThrows(file, IOException::class.java) { NewVersion.ask(describe(file)) }
        }
    }

    @Test
    fun `nonsense is refused`() {
        for (json in listOf("", "<html>", "{}", """{"versionCode":"x"}""")) {
            assertThrows(json, IOException::class.java) { NewVersion.read(json, URL("https://github.com/x/update.json")) }
        }
    }
}

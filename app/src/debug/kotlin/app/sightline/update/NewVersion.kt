package app.sightline.update

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONException
import org.json.JSONObject

/**
 * A newer test build, as described by the `update.json` next to it. The debug signing key is public,
 * so the signature alone proves nothing: the file must come from the same place as its description,
 * over https, and match the [sha256] written there.
 */
data class NewVersion(val code: Long, val name: String, val file: URL, val size: Long, val sha256: String, val notes: List<String>) {

    val megabytes: Long get() = (size + 999_999) / 1_000_000

    companion object {
        private val FILE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.apk")
        private val HASH = Regex("[0-9a-f]{64}")
        private const val LARGEST = 400_000_000L

        /** @throws IOException when it isn't a description this app trusts. */
        fun read(json: String, from: URL): NewVersion = try {
            val all = JSONObject(json)
            val file = all.getString("file")
            val hash = all.getString("sha256")
            val size = all.getLong("size")
            if (!FILE_NAME.matches(file)) throw IOException("not a file next to the description: $file")
            if (!HASH.matches(hash)) throw IOException("not a checksum")
            if (size !in 1..LARGEST) throw IOException("impossible size $size")
            val notes = all.optJSONArray("notes")
            NewVersion(
                code = all.getLong("versionCode"),
                name = all.getString("versionName").take(20),
                file = URL(from, file),
                size = size,
                sha256 = hash,
                notes = List(notes?.length() ?: 0) { notes!!.getString(it).take(160) }.take(4),
            )
        } catch (broken: JSONException) {
            throw IOException("the description can't be read", broken)
        }

        fun ask(from: URL): NewVersion = open(from).use { stream ->
            read(String(stream.readNBytesCompat(20_000)), from)
        }

        /** Loads the file into [folder], or keeps the one already there. [onPart] gets 0 to 1. */
        fun load(version: NewVersion, folder: File, isWanted: () -> Boolean, onPart: (Float) -> Unit): File {
            val target = File(folder, "${version.sha256}.apk")
            folder.mkdirs()
            folder.listFiles()?.filter { it != target }?.forEach { it.delete() }
            if (target.length() == version.size && hashOf(target) == version.sha256) return target
            val part = File(folder, "loading")
            var done = 0L
            open(version.file).use { from ->
                part.outputStream().use { to ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (!isWanted()) throw IOException("stopped")
                        val count = from.read(buffer)
                        if (count < 0) break
                        done += count
                        if (done > version.size) throw IOException("longer than it should be")
                        to.write(buffer, 0, count)
                        onPart(done.toFloat() / version.size)
                    }
                }
            }
            if (done != version.size || hashOf(part) != version.sha256) {
                part.delete()
                throw IOException("the download isn't the file it should be")
            }
            if (!part.renameTo(target)) throw IOException("can't keep the download")
            return target
        }

        private fun open(url: URL): java.io.InputStream {
            val connection = url.openConnection().apply {
                connectTimeout = 10_000
                readTimeout = 20_000
                useCaches = false
            }
            if (connection is HttpURLConnection && connection.responseCode != 200) {
                connection.disconnect()
                throw IOException("the server said ${connection.responseCode}")
            }
            return connection.getInputStream()
        }

        private fun java.io.InputStream.readNBytesCompat(most: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val count = read(buffer)
                if (count < 0) return out.toByteArray()
                out.write(buffer, 0, count)
                if (out.size() > most) throw IOException("the description is too long")
            }
        }

        private fun hashOf(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { from ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = from.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

package nl.bert.faceid

import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import javax.net.ssl.HttpsURLConnection

/** Apache 2.0 small models from https://alphacephei.com/vosk/models. */
internal enum class VoiceModel(
    val id: String,
    private val bytes: Long,
    private val sha256: String,
    val commands: Map<String, String>
) {
    EN(
        "vosk-model-small-en-us-0.15", 41_205_931,
        "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498",
        mapOf(
            "who is this" to "who", "who is there" to "who",
            "take a picture" to "photo", "take a photo" to "photo", "capture" to "photo"
        )
    ),
    NL(
        "vosk-model-small-nl-0.22", 40_441_176,
        "039811c3b829de64e4f123a9f684a53784005b212a346ac0b899dc7efce2ed0a",
        mapOf(
            "wie is dit" to "who", "wie is daar" to "who", "wie is dat" to "who",
            "maak een foto" to "photo", "neem een foto" to "photo"
        )
    );

    // Serialize installation across activity recreation. Only the final rename publishes a model.
    @Synchronized
    fun prepare(root: File): File {
        val target = File(root, id)
        if (target.isDirectory) return target
        checkActive()
        val staging = File(root, "$id.partial")
        staging.deleteRecursively()
        check(staging.mkdirs())
        try {
            val archive = File(staging, "model.zip")
            val connection = URL("https://alphacephei.com/vosk/models/$id.zip")
                .openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                connection.instanceFollowRedirects = false
                check(connection.responseCode == 200)
                connection.inputStream.use { verifyDownload(it, archive) }
            } finally {
                connection.disconnect()
            }
            unpack(archive, staging)
            checkActive()
            check(File(staging, id).renameTo(target))
            return target
        } finally {
            staging.deleteRecursively()
        }
    }

    internal fun verifyDownload(input: InputStream, archive: File) {
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = DigestInputStream(input, digest)
        archive.outputStream().use { check(stream.copyChecked(it, bytes) == bytes) }
        check(digest.digest().contentEquals(sha256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
    }

    internal fun unpack(archive: File, staging: File) {
        val prefix = File(staging, id).canonicalPath + File.separator
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                checkActive()
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val file = File(staging, entry.name)
                check(file.canonicalPath.startsWith(prefix))
                file.parentFile!!.mkdirs()
                file.outputStream().use { zip.copyChecked(it) }
            }
        }
    }
}

internal fun checkActive() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
}

private fun InputStream.copyChecked(output: OutputStream, limit: Long = Long.MAX_VALUE): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        checkActive()
        val count = read(buffer)
        if (count < 0) return total
        total += count
        check(total <= limit)
        output.write(buffer, 0, count)
    }
}

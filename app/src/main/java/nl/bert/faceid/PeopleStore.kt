package nl.bert.faceid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.SecretKey

data class Person(val name: String, val vectors: List<FloatArray>)

/** Only random photo IDs appear on disk. The authenticated index is the commit point. */
class PeopleStore internal constructor(context: Context, testKey: SecretKey?) {
    constructor(context: Context) : this(context, null)

    private val app = context.applicationContext
    private val key by lazy { testKey ?: PeopleCrypto.deviceKey() }
    val root = File(app.noBackupFilesDir, "people-v1")
    private val index = File(root, "index")
    private var prepared = false

    /** Legacy images left untouched because they couldn't safely be migrated. */
    var migrationWarnings = 0
        private set

    private data class Photo(val id: String, val name: String, val source: String = "")

    private companion object {
        // Activity recreation can briefly leave two stores working on the same directory.
        val lock = Any()
        val photoFile = Regex("[0-9a-f-]{36}\\.(photo|vector)")
        val imageExtensions = setOf("jpg", "jpeg", "png", "webp")
    }

    fun sanitiseName(raw: String): String =
        raw.replace(Regex("[/\\\\:*?\"<>|\\p{Cc}\\p{Cf}\\p{Cs}\\p{Z}]+"), " ")
            .trimStart { it == '.' || it.isWhitespace() }
            .take(60)
            .trimEnd { it.isWhitespace() || it.isHighSurrogate() }

    private fun valid(name: String) = name.isNotEmpty() && name == sanitiseName(name)
    private fun photo(id: String) = File(root, "$id.photo")
    private fun cache(id: String) = File(root, "$id.vector")

    private fun read(file: File) = PeopleCrypto.open(key, file.name, file.readBytes())

    private fun write(file: File, bytes: ByteArray) {
        val temp = File(root, "pending")
        try {
            FileOutputStream(temp).use {
                it.write(PeopleCrypto.seal(key, file.name, bytes))
                it.fd.sync()
            }
            check(PeopleCrypto.open(key, file.name, temp.readBytes()).contentEquals(bytes))
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun readIndex(): List<Photo> {
        if (!index.exists()) return emptyList()
        val entries = JSONArray(String(read(index), Charsets.UTF_8))
        return List(entries.length()) { i ->
            val item = entries.getJSONObject(i)
            Photo(item.getString("id"), item.getString("name"), item.optString("source"))
        }
    }

    private fun commit(entries: List<Photo>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(JSONObject().put("id", entry.id).put("name", entry.name).put("source", entry.source))
        }
        write(index, array.toString().toByteArray())
    }

    private fun entries(): List<Photo> {
        if (prepared) return readIndex()
        check(root.isDirectory || root.mkdirs())
        Files.deleteIfExists(File(app.filesDir, "embeddings.json").toPath())
        val current = readIndex().toMutableList()
        val ids = current.mapTo(hashSetOf()) { it.id }
        // Recover after interruption between staging photos and committing the index.
        for (file in root.listFiles() ?: throw IOException("Cannot list photo storage")) {
            if (file.name == "pending" || (photoFile.matches(file.name) && file.nameWithoutExtension !in ids)) {
                Files.deleteIfExists(file.toPath())
            }
        }
        migrationWarnings = 0
        app.getExternalFilesDir(null)?.let { migrate(File(it, "People"), current) }
        prepared = true
        return current
    }

    private fun migrate(legacy: File, current: MutableList<Photo>) {
        if (!legacy.exists() || Files.isSymbolicLink(legacy.toPath())) return
        for (dir in legacy.listFiles() ?: throw IOException("Cannot list legacy people")) {
            if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) continue
            val name = sanitiseName(dir.name)
            for (file in dir.listFiles() ?: throw IOException("Cannot list legacy photos")) {
                if (!file.isFile || Files.isSymbolicLink(file.toPath()) || file.extension.lowercase() !in imageExtensions) continue
                if (name.isEmpty() || dir.name.startsWith('.') || file.length() !in 1L..PeopleCrypto.MAX_PHOTO_BYTES.toLong()) {
                    migrationWarnings++
                    continue
                }
                val bytes = file.readBytes()
                try {
                    decode(bytes).recycle()
                } catch (_: IOException) {
                    migrationWarnings++
                    continue
                }
                // Remember interrupted migrations without exposing legacy paths in filenames.
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update("${dir.name}/${file.name}\u0000".toByteArray())
                val source = java.util.Base64.getEncoder().encodeToString(digest.digest(bytes))
                val entry = current.find { it.source == source } ?: run {
                    val added = stage(name, bytes, source)
                    current.add(added)
                    commit(current)
                    added
                }
                check(readIndex().contains(entry) && read(photo(entry.id)).contentEquals(bytes))
                if (file.length() != bytes.size.toLong() || !file.readBytes().contentEquals(bytes) || !file.delete()) {
                    migrationWarnings++
                }
            }
            dir.delete() // Only succeeds for an empty directory.
        }
    }

    private fun stage(name: String, bytes: ByteArray, source: String = ""): Photo {
        val entry = Photo(UUID.randomUUID().toString(), name, source)
        write(photo(entry.id), bytes)
        return entry
    }

    private fun append(produce: ((String, ByteArray, FloatArray?) -> Unit) -> Unit): Int = synchronized(lock) {
        val current = entries()
        val added = mutableListOf<Photo>()
        try {
            produce { name, bytes, vector ->
                require(valid(name) && current.size + added.size < PeopleCrypto.MAX_PHOTOS)
                if (vector == null) decode(bytes).recycle()
                added.add(stage(name, bytes))
                if (vector != null) writeVector(added.last(), vector)
            }
            commit(current + added)
            added.size
        } catch (e: Exception) {
            prepared = false
            for (entry in added) {
                photo(entry.id).delete()
                cache(entry.id).delete()
            }
            throw e
        }
    }

    private fun jpeg(face: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        check(!face.isRecycled && face.compress(Bitmap.CompressFormat.JPEG, 92, out))
        return out.toByteArray()
    }

    fun savePerson(name: String, faces: List<Bitmap>): Int {
        val clean = sanitiseName(name)
        if (clean.isEmpty() || faces.isEmpty()) return 0
        return append { add ->
            for (face in faces) add(clean, jpeg(face), null)
        }
    }

    /** Enrolment: validate the exact JPEGs, then publish all photos and vectors together. */
    suspend fun savePerson(
        name: String,
        faces: List<Bitmap>,
        embedder: FaceEmbedder,
        finder: FaceFinder
    ): Int {
        val clean = sanitiseName(name)
        if (clean.isEmpty() || faces.isEmpty()) return 0
        val checked = faces.map { face ->
            val bytes = jpeg(face)
            val vector = embed(bytes, embedder, finder, enrolling = true) ?: return 0
            bytes to vector
        }
        return append { add ->
            for ((bytes, vector) in checked) add(clean, bytes, vector)
        }
    }

    fun photoCount(): Int = synchronized(lock) { entries().size }
    fun rescanLegacyPhotos() = synchronized(lock) {
        prepared = false
        entries()
        Unit
    }
    fun personNames(): List<String> = synchronized(lock) { entries().map { it.name }.distinct().sorted() }
    fun photoIds(name: String): List<String> = synchronized(lock) { entries().filter { it.name == name }.map { it.id } }

    fun readPhoto(name: String, id: String): Bitmap {
        val bytes = synchronized(lock) {
            require(entries().any { it.name == name && it.id == id })
            read(photo(id))
        }
        return decode(bytes)
    }

    fun renamePerson(name: String, newName: String): Boolean = synchronized(lock) {
        val all = entries()
        if (!valid(newName) || all.none { it.name == name } || all.any { it.name == newName }) return false
        commit(all.map { if (it.name == name) it.copy(name = newName) else it })
        true
    }

    fun deletePerson(name: String): Boolean = synchronized(lock) { deletePhotos(name, photoIds(name)) }
    fun deletePhoto(name: String, id: String): Boolean = deletePhotos(name, listOf(id))

    fun deletePhotos(name: String, ids: List<String>): Boolean = synchronized(lock) {
        val all = entries()
        val requested = ids.toSet()
        val (removed, kept) = all.partition { it.name == name && it.id in requested }
        if (removed.isEmpty() || removed.size != requested.size) return false
        commit(kept)
        prepared = false
        for (entry in removed) {
            Files.deleteIfExists(photo(entry.id).toPath())
            Files.deleteIfExists(cache(entry.id).toPath())
        }
        prepared = true
        true
    }

    /** The caller owns the stream and must clear the password after use. */
    fun exportBackup(output: OutputStream, password: CharArray) = synchronized(lock) {
        val all = entries()
        PeopleCrypto.export(output, password, all.size) { i ->
            val out = ByteArrayOutputStream()
            DataOutputStream(out).writeUTF(all[i].name)
            out.write(read(photo(all[i].id)))
            out.toByteArray()
        }
    }

    /** Merge by name, publishing only once all records have authenticated and decoded. */
    fun importBackup(input: InputStream, password: CharArray) {
        append { add ->
            PeopleCrypto.restore(input, password) { bytes ->
                val record = DataInputStream(bytes.inputStream())
                add(record.readUTF(), record.readBytes(), null)
            }
        }
    }

    suspend fun load(
        embedder: FaceEmbedder,
        finder: FaceFinder,
        onProgress: (String) -> Unit = {}
    ): List<Person> = withContext(Dispatchers.Default) {
        val snapshot = synchronized(lock) { entries() }
        val people = mutableListOf<Person>()
        for ((name, photos) in snapshot.groupBy { it.name }.toSortedMap()) {
            onProgress(name)
            val vectors = mutableListOf<FloatArray>()
            for (entry in photos) {
                val file = cache(entry.id)
                val cached = synchronized(lock) {
                    if (file.exists()) ByteBuffer.wrap(read(file)) else null
                }
                if (cached != null && cached.remaining() == embedder.dim * 4) {
                    vectors.add(FloatArray(embedder.dim) { cached.float })
                    continue
                }
                val bytes = synchronized(lock) { read(photo(entry.id)) }
                val vector = embed(bytes, embedder, finder, enrolling = false) ?: continue
                vectors.add(vector)
                synchronized(lock) {
                    if (photo(entry.id).exists()) writeVector(entry, vector)
                }
            }
            if (vectors.isNotEmpty()) people.add(Person(name, vectors))
        }
        check(snapshot == synchronized(lock) { entries() }) { "People changed during loading" }
        people
    }

    private fun writeVector(entry: Photo, vector: FloatArray) {
        val buffer = ByteBuffer.allocate(vector.size * 4)
        vector.forEach { buffer.putFloat(it) }
        write(cache(entry.id), buffer.array())
    }

    private suspend fun embed(
        bytes: ByteArray,
        embedder: FaceEmbedder,
        finder: FaceFinder,
        enrolling: Boolean
    ): FloatArray? {
        val bitmap = decode(bytes)
        try {
            val faces = finder.detect(bitmap, thorough = true)
            val face = FaceCrop.largest(faces) ?: return null
            if (enrolling && (faces.size != 1 || FaceCrop.quality(bitmap, face) != PhotoQuality.GOOD)) return null
            val crop = FaceCrop.aligned(bitmap, face) ?: return null
            try {
                val vector = embedder.embed(crop)
                check(vector.size == embedder.dim && vector.all { it.isFinite() } && vector.any { it != 0f })
                return vector
            } finally {
                if (crop !== bitmap) crop.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun decode(bytes: ByteArray): Bitmap {
        if (bytes.size !in 12..PeopleCrypto.MAX_PHOTO_BYTES) throw IOException("Invalid photo size")
        val header = ByteBuffer.wrap(bytes)
        val jpeg = header.getShort(0).toInt() == 0xffd8.toShort().toInt()
        val png = header.getLong(0) == 0x89504e470d0a1a0aUL.toLong()
        val webp = header.getInt(0) == 0x52494646 && header.getInt(8) == 0x57454250
        if (!jpeg && !png && !webp) throw IOException("Unsupported photo format")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Invalid photo")
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 1200) inSampleSize *= 2
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: throw IOException("Invalid photo")
        val exif = try {
            ExifInterface(bytes.inputStream())
        } catch (_: IOException) {
            return bitmap
        }
        if (!exif.isFlipped && exif.rotationDegrees == 0) return bitmap
        val matrix = Matrix().apply {
            if (exif.isFlipped) postScale(-1f, 1f)
            postRotate(exif.rotationDegrees.toFloat())
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }
}

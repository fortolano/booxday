package com.boox.day.sync

import android.content.Context
import android.net.Uri
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.diagnostics.Log
import androidx.core.net.toUri
import com.boox.day.data.ensureImagesFolder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@Serializable
data class BackupArchiveManifest(
    val archiveVersion: Int = BackupArchive.CURRENT_ARCHIVE_VERSION,
    val backupFile: String = BackupArchive.BACKUP_JSON_ENTRY,
    val media: List<ArchivedMediaEntry> = emptyList(),
    val warnings: List<String> = emptyList()
)

@Serializable
data class ArchivedMediaEntry(
    val entryPath: String,
    val relativeFileName: String,
    val kind: String = "image",
    val sizeBytes: Long = 0L
)

/**
 * Versioned ZIP backup archive helper (Phase 3E, Decision D2 / H9):
 * - Bundles `manifest.json`, `backup.json`, and app-owned memo images (`media/images/<name>`).
 * - Spools restore inputs once to a private temp file so validation, DB import, and media extraction
 *   always operate on the exact same immutable snapshot.
 * - Auto-detects ZIP archives vs legacy JSON-only backups by magic bytes.
 */
object BackupArchive {
    private const val TAG = "BackupArchive"
    const val CURRENT_ARCHIVE_VERSION = 1
    const val MANIFEST_ENTRY = "manifest.json"
    const val BACKUP_JSON_ENTRY = "backup.json"
    const val IMAGES_PREFIX = "media/images/"
    private const val MAX_MEDIA_FILE_BYTES = 50L * 1024 * 1024

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** True when [file] starts with a standard ZIP local-file or empty-archive header. */
    fun isZipFile(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { input ->
                val sig = ByteArray(4)
                if (input.read(sig) < 4) return false
                sig[0] == 0x50.toByte() && sig[1] == 0x4B.toByte() &&
                    ((sig[2] == 0x03.toByte() && sig[3] == 0x04.toByte()) ||
                        (sig[2] == 0x05.toByte() && sig[3] == 0x06.toByte()))
            }
        }.getOrDefault(false)
    }

    /**
     * Copies [source] once to a private temporary snapshot file in cacheDir so multi-pass
     * validation + import never re-opens a SAF URI or mutable external file.
     */
    fun spoolToTempFile(context: Context, source: () -> InputStream): File {
        val dir = File(context.applicationContext.cacheDir, "backup-spool").apply { mkdirs() }
        val temp = File(dir, "restore-${UUID.randomUUID()}.tmp")
        try {
            source().use { input ->
                FileOutputStream(temp).buffered().use { output ->
                    input.copyTo(output)
                }
            }
            return temp
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    /**
     * Resolves an image URI/path strictly inside BooxDay's app-owned `booxdaydb/images/` directory.
     * Returns null for external `content://` URIs, relative traversal paths, or files outside app storage.
     */
    fun resolveOwnedImageFile(context: Context, uriString: String?): File? {
        val raw = uriString?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val path = when {
            raw.startsWith("file://", ignoreCase = true) -> runCatching { Uri.parse(raw).path }.getOrNull()
            "://" in raw -> return null  // content://, http://, etc. — external URI
            else -> raw
        } ?: return null

        val imagesDir = ensureImagesFolder(context).canonicalFile
        val candidate = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        val parentPrefix = imagesDir.path + File.separator
        return if (candidate.path.startsWith(parentPrefix)) candidate else null
    }

    /**
     * Returns the safe relative path under `booxdaydb/images/` (supporting subfolders like `2026-11/img.png`
     * without flattening) if [ownedFile] lies inside the app-owned images folder.
     */
    fun relativeOwnedImagePath(context: Context, ownedFile: File): String? {
        val imagesDir = ensureImagesFolder(context).canonicalFile
        val canonical = runCatching { ownedFile.canonicalFile }.getOrNull() ?: return null
        val rel = runCatching { canonical.relativeTo(imagesDir).path.replace('\\', '/') }.getOrNull() ?: return null
        return rel.takeIf { isSafeRelativeImagePath(it) }
    }

    /**
     * Extracts the safe relative path under `booxdaydb/images/` (no `..`, leading `/`, or `\`) if
     * [uriString] points to an owned image path (including from another device's `.../booxdaydb/images/<rel>`).
     */
    fun extractOwnedImageFileName(uriString: String?): String? {
        val raw = uriString?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val path = when {
            raw.startsWith("file://", ignoreCase = true) -> runCatching { Uri.parse(raw).path }.getOrNull()
            "://" in raw -> return null
            else -> raw
        } ?: return null
        val normalized = path.replace('\\', '/')
        val marker = "/booxdaydb/images/"
        val idx = normalized.lastIndexOf(marker)
        if (idx < 0) return null
        val relativePath = normalized.substring(idx + marker.length)
        return relativePath.takeIf { isSafeRelativeImagePath(it) }
    }

    private fun isSafeSingleFileName(name: String): Boolean =
        name.isNotBlank() &&
            name != "." &&
            name != ".." &&
            '/' !in name &&
            '\\' !in name &&
            '\u0000' !in name

    private fun isSafeRelativeImagePath(path: String): Boolean {
        if (path.isBlank() || path.startsWith("/") || path.endsWith("/") || '\\' in path || '\u0000' in path) {
            return false
        }
        val segments = path.split('/')
        return segments.isNotEmpty() && segments.all { seg -> seg.isNotBlank() && seg != "." && seg != ".." }
    }

    /** Writes a versioned ZIP archive containing `manifest.json`, `backup.json`, and [ownedImages]. */
    fun writeZipArchive(
        jsonTempFile: File,
        targetZipPart: File,
        ownedImages: Map<String, File>,
        warnings: List<String>
    ) {
        val mediaEntries = ownedImages.entries
            .filter { (name, file) -> isSafeRelativeImagePath(name) && file.isFile && file.canRead() }
            .sortedBy { it.key }
            .map { (name, file) ->
                ArchivedMediaEntry(
                    entryPath = "$IMAGES_PREFIX$name",
                    relativeFileName = name,
                    kind = "image",
                    sizeBytes = file.length()
                )
            }
        val manifest = BackupArchiveManifest(
            archiveVersion = CURRENT_ARCHIVE_VERSION,
            backupFile = BACKUP_JSON_ENTRY,
            media = mediaEntries,
            warnings = warnings
        )

        ZipOutputStream(BufferedOutputStream(FileOutputStream(targetZipPart))).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
            zip.write(json.encodeToString(BackupArchiveManifest.serializer(), manifest).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            zip.putNextEntry(ZipEntry(BACKUP_JSON_ENTRY))
            jsonTempFile.inputStream().buffered().use { it.copyTo(zip) }
            zip.closeEntry()

            for (entry in mediaEntries) {
                val file = ownedImages[entry.relativeFileName] ?: continue
                zip.putNextEntry(ZipEntry(entry.entryPath))
                file.inputStream().buffered().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    /** Reads `manifest.json` from a ZIP archive, or returns null for legacy JSON backups. */
    fun readManifest(spooledFile: File): BackupArchiveManifest? {
        if (!isZipFile(spooledFile)) return null
        ZipFile(spooledFile).use { zip ->
            val entry = zip.getEntry(MANIFEST_ENTRY) ?: return null
            val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val manifest = json.decodeFromString(BackupArchiveManifest.serializer(), text)
            if (manifest.archiveVersion > CURRENT_ARCHIVE_VERSION) {
                throw IOException("Backup archive version ${manifest.archiveVersion} is newer than supported version $CURRENT_ARCHIVE_VERSION")
            }
            return manifest
        }
    }

    /** Opens the backup JSON stream from either a ZIP archive or a legacy raw JSON file. */
    fun openJsonStream(spooledFile: File): InputStream {
        if (!isZipFile(spooledFile)) return spooledFile.inputStream()
        val zip = ZipFile(spooledFile)
        try {
            val manifestEntry = zip.getEntry(MANIFEST_ENTRY)
            var jsonEntryName = BACKUP_JSON_ENTRY
            if (manifestEntry != null) {
                val text = zip.getInputStream(manifestEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                val manifest = json.decodeFromString(BackupArchiveManifest.serializer(), text)
                if (manifest.archiveVersion > CURRENT_ARCHIVE_VERSION) {
                    throw IOException("Backup archive version ${manifest.archiveVersion} is newer than supported version $CURRENT_ARCHIVE_VERSION")
                }
                if (isSafeSingleFileName(manifest.backupFile)) {
                    jsonEntryName = manifest.backupFile
                }
            }
            val jsonEntry = zip.getEntry(jsonEntryName)
                ?: throw IOException(uiText(R.string.message_backup_archive_is_missing, jsonEntryName))
            val entryStream = zip.getInputStream(jsonEntry)
            return object : FilterInputStream(entryStream) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        zip.close()
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { zip.close() }
            throw e
        }
    }

    /** Reads the raw backup JSON text from either a `.zip` archive or legacy `.json` file. */
    fun readBackupJsonText(file: File): String =
        openJsonStream(file).bufferedReader(Charsets.UTF_8).use { it.readText() }

    /**
     * Staged media extracted from a ZIP archive. The restore puts it in place with [publish] as the
     * last step INSIDE its database transaction (Dec 2026): a picture that can't be put in place
     * throws, the transaction rolls back, and [discard] removes what was put in place, so a failed
     * restore changes nothing. (Published after the commit, a failure reported "not restored"
     * although the planner had already been replaced.) [finish] clears up after the commit.
     *
     * A file already on the tablet is never moved or written over: the planner there may still
     * need it if the restore fails or the app is closed half-way. A picture that is already there
     * with the same bytes is left as it is; where another file has its name, the restored picture
     * gets a new name ([targetUriFor] gives the name the restored rows point at).
     */
    class ExtractedMedia(
        private val stagingDir: File,
        val fileNames: Set<String>
    ) {
        /** Pictures put in place by [publish]. */
        private val published = mutableListOf<File>()
        /** The name each staged picture gets in the images folder. */
        private val targetNames = HashMap<String, String>()
        /** Staged pictures the images folder already holds, byte for byte. */
        private val alreadyThere = HashSet<String>()

        fun targetUriFor(context: Context, fileName: String): String {
            val imagesDir = ensureImagesFolder(context)
            return File(imagesDir, targetName(imagesDir, fileName)).toUri().toString()
        }

        private fun targetName(imagesDir: File, name: String): String = targetNames.getOrPut(name) {
            val dst = File(imagesDir, name)
            when {
                !dst.exists() -> name
                dst.isFile && sameBytes(dst, File(stagingDir, name)) -> {
                    alreadyThere += name
                    name
                }
                else -> freshName(imagesDir, name)
            }
        }

        private fun freshName(imagesDir: File, name: String): String {
            val dot = name.lastIndexOf('.').takeIf { it > name.lastIndexOf('/') } ?: name.length
            while (true) {
                val candidate = name.substring(0, dot) + "-r" + UUID.randomUUID().toString().take(8) + name.substring(dot)
                if (!File(imagesDir, candidate).exists()) return candidate
            }
        }

        private fun sameBytes(a: File, b: File): Boolean {
            if (!b.isFile || a.length() != b.length()) return false
            a.inputStream().buffered().use { x ->
                b.inputStream().buffered().use { y ->
                    while (true) {
                        val byte = x.read()
                        if (byte != y.read()) return false
                        if (byte < 0) return true
                    }
                }
            }
        }

        /** Puts every staged picture in place, or throws having removed the ones it had put there. */
        fun publish(context: Context) {
            val imagesDir = ensureImagesFolder(context)
            try {
                for (name in fileNames.sorted()) {
                    val src = File(stagingDir, name)
                    if (!src.isFile) throw IOException("A picture of the backup is missing")
                    val dst = File(imagesDir, targetName(imagesDir, name))
                    if (name in alreadyThere) continue
                    if (dst.exists()) throw IOException("A picture's place was taken during the restore")
                    dst.parentFile?.mkdirs()
                    published += dst
                    if (!src.renameTo(dst)) src.copyTo(dst, overwrite = false)
                }
            } catch (e: Exception) {
                removePublished()
                throw e
            }
        }

        private fun removePublished() {
            published.forEach { runCatching { it.delete() } }
            published.clear()
        }

        /** The restore is committed: the staging folder goes. */
        fun finish() {
            published.clear()
            stagingDir.deleteRecursively()
        }

        /** [publish] and [finish] in one, for callers without a database transaction. */
        fun commit(context: Context) {
            try {
                publish(context)
            } finally {
                finish()
            }
        }

        /** The restore did not happen: the pictures it put in place are removed again. */
        fun discard() {
            removePublished()
            stagingDir.deleteRecursively()
        }
    }

    /**
     * Validates and extracts all bundled `media/images/<name>` entries from a ZIP archive into a
     * private staging directory. Rejects path-traversal entries. Returns null for legacy JSON files.
     */
    fun extractBundledImagesToStaging(context: Context, spooledFile: File): ExtractedMedia? {
        if (!isZipFile(spooledFile)) return null
        val imagesDir = ensureImagesFolder(context)
        val stagingDir = File(imagesDir, ".restore-stage-${UUID.randomUUID()}").apply { mkdirs() }
        val extracted = mutableSetOf<String>()
        val extractedSizes = mutableMapOf<String, Long>()
        try {
            ZipFile(spooledFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (".." in name || name.startsWith("/") || '\\' in name) {
                        throw IOException("Backup archive contains unsafe path entry")
                    }
                    if (!name.startsWith(IMAGES_PREFIX)) continue
                    val fileName = name.removePrefix(IMAGES_PREFIX)
                    if (!isSafeRelativeImagePath(fileName)) {
                        throw IOException("Backup archive contains invalid media filename")
                    }
                    val target = File(stagingDir, fileName)
                    target.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(target).buffered().use { output ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                total += read
                                if (total > MAX_MEDIA_FILE_BYTES) {
                                    throw IOException("Bundled image exceeds 50 MB safety limit")
                                }
                                output.write(buf, 0, read)
                            }
                        }
                    }
                    extracted += fileName
                    extractedSizes[fileName] = target.length()
                }
            }
            // Every picture the archive lists must be in it, whole (Dec 2026): a file with a picture
            // missing used to restore "successfully", leaving memo pictures that point at nothing.
            readManifest(spooledFile)?.media?.forEach { listed ->
                if (listed.kind != "image") return@forEach
                val size = extractedSizes[listed.relativeFileName]
                    ?: throw IOException(uiText(R.string.message_a_picture_the_backup_lists_is_missing_from))
                if (size != listed.sizeBytes) throw IOException("a picture in the backup is incomplete")
            }
            return ExtractedMedia(stagingDir, extracted)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract backup media: ${e.javaClass.simpleName}")
            stagingDir.deleteRecursively()
            throw e
        }
    }
}

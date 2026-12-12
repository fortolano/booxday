package com.boox.day.data

import android.content.Context
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.Kv
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.data.db.isUndecodable
import com.boox.day.editor.utils.Pen
import com.boox.day.utils.TaggedLog
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Date
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * One private file per failed page, independent of SQLite. A random name belongs to one
 * failure only. Neither page IDs nor handwriting go into preferences, filenames or logs.
 * The existing page gate serializes writes. No recovery file on an ordinary pen-up.
 */
@OptIn(ExperimentalSerializationApi::class)
internal class InkRecovery(private val app: Context, private val token: String = UUID.randomUUID().toString()) {
    private val file get() = File(directory(app), "$token.ink")
    private val receipt get() = RECEIPT_PREFIX + token

    @Serializable
    private data class Edit(
        val version: Int, val pageId: String, val removed: List<String>, val ink: List<Line>,
        val tickets: Map<String, String>
    )

    // A task can consume just some of a page's strokes. Identify each pending stroke
    // independently of its ID so an Undo reusing that ID cannot inherit its receipt.
    class Batch(val removed: List<String>, val ink: List<Stroke>, val tickets: Map<String, String>) {
        fun excluding(skipped: Set<String>): Batch {
            if (skipped.isEmpty()) return this
            val live = tickets.filterValues { it !in skipped }
            return Batch(removed.filter { it in live }, ink.filter { it.id in live }, live)
        }
    }

    // Keep the original points, including pen pressure and timing. In particular, don't
    // depend on the database's point encoder succeeding in order to keep a failed edit.
    @Serializable
    private data class Line(
        val id: String, val size: Float, val pen: String, val color: Int, val maxPressure: Int,
        val top: Float, val bottom: Float, val left: Float, val right: Float,
        val points: List<StrokePoint>, val created: Long, val updated: Long
    ) {
        fun stroke(pageId: String) = Stroke(
            id, size, Pen.valueOf(pen), color, maxPressure, top, bottom, left, right,
            points, pageId, Date(created), Date(updated)
        )
    }

    fun write(pageId: String, batch: Batch) {
        val edit = Edit(1, pageId, batch.removed, batch.ink.map {
            require(it.pageId == pageId && !it.isUndecodable)
            Line(it.id, it.size, it.pen.name, it.color, it.maxPressure, it.top, it.bottom,
                it.left, it.right, it.points, it.createdAt.time, it.updatedAt.time)
        }, batch.tickets)
        val target = file
        val dir = requireNotNull(target.parentFile)
        if (!dir.isDirectory) check(dir.mkdirs() || dir.isDirectory)
        val temp = File(dir, "$token.new")
        try {
            temp.outputStream().use { out ->
                GZIPOutputStream(out.buffered()).use { stream ->
                    Json.encodeToStream(edit, stream)
                    stream.finish()
                    stream.flush()
                    out.fd.sync()
                }
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    // Record consumption in the VERY SAME transaction as the retry or Clear. A crash
    // after commit but before unlink must never replay the edit (even with the same IDs).
    fun retire(db: AppDatabase) {
        db.kvDao().set(Kv(receipt, "1"))
    }

    fun retired(db: AppDatabase): Set<String> {
        val value = db.kvDao().get(receipt)?.value ?: return emptySet()
        return if (value == "1" || value == "held") emptySet() else Json.decodeFromString(value)
    }

    fun retire(db: AppDatabase, tickets: List<String>) {
        val value = db.kvDao().get(receipt)?.value
        if (value == "1" || value == "held") return
        val previous = value?.let { Json.decodeFromString<Set<String>>(it) }.orEmpty()
        db.kvDao().set(Kv(receipt, Json.encodeToString(previous + tickets)))
    }

    // An unidentifiable or ambiguous file must never become active on a later launch.
    // Keep its bytes for diagnosis/recovery, separately from automatically replayable files.
    private fun quarantine(db: AppDatabase) {
        try {
            Files.move(file.toPath(), File(directory(app), "$token.held").toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            try {
                db.kvDao().set(Kv(receipt, "held"))
            } catch (unavailable: Exception) {
                log.e("Could not isolate recovery file: ${unavailable.javaClass.simpleName}")
            }
        }
    }

    fun discard(db: AppDatabase?) {
        try {
            Files.deleteIfExists(file.toPath())
            db?.kvDao()?.delete(receipt)
        } catch (e: Exception) {
            // If unlink failed the receipt must stay in place.
            log.e("Recovery cleanup failed: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        const val RECEIPT_PREFIX = "ink-recovered/"
        private val log = TaggedLog("InkRecovery")
        private fun directory(app: Context) = File(app.noBackupFilesDir, "ink-recovery")

        fun load(app: Context, db: AppDatabase, accept: (InkRecovery, String, Batch) -> Unit): Boolean {
            val files = try {
                val dir = directory(app)
                dir.listFiles() ?: run {
                    if (!dir.exists()) return true
                    // If the directory itself is unreadable, isolate it as a unit.
                    // Its unknown contents cannot be replayed after subsequent edits.
                    Files.move(dir.toPath(), File(app.noBackupFilesDir, "ink-held-${UUID.randomUUID()}").toPath(),
                        StandardCopyOption.ATOMIC_MOVE)
                    return false
                }
            } catch (e: Exception) {
                log.e("Recovery directory unavailable: ${e.javaClass.simpleName}")
                return false
            }
            var complete = files.none { it.extension == "held" }
            val ready = mutableMapOf<String, Pair<InkRecovery, Batch>>()
            val duplicates = mutableSetOf<String>()
            for (file in files) {
                if (file.extension != "ink") continue
                val recovery = InkRecovery(app, file.nameWithoutExtension)
                try {
                    when (db.kvDao().get(recovery.receipt)?.value) {
                        "1" -> { recovery.discard(db); continue }
                        "held" -> { complete = false; continue }
                    }
                    val edit = GZIPInputStream(file.inputStream().buffered()).use { stream ->
                        Json.decodeFromStream<Edit>(stream).also { check(stream.read() == -1) }
                    }
                    require(edit.version == 1 && edit.pageId.isNotBlank())
                    require(edit.tickets.keys == edit.removed.toSet() + edit.ink.map { it.id })
                    val batch = Batch(edit.removed, edit.ink.map { it.stroke(edit.pageId) }, edit.tickets)
                        .excluding(recovery.retired(db))
                    if (batch.tickets.isEmpty()) {
                        recovery.discard(db)
                        continue
                    }
                    if (db.pageDao().getById(edit.pageId) == null) {
                        recovery.discard(db)
                        continue
                    }
                    val previous = ready.remove(edit.pageId)
                    if (previous != null || edit.pageId in duplicates) {
                        complete = false
                        duplicates.add(edit.pageId)
                        previous?.first?.quarantine(db)
                        recovery.quarantine(db)
                    } else ready[edit.pageId] = recovery to batch
                } catch (e: Exception) {
                    complete = false
                    log.e("Recovery read failed: ${e.javaClass.simpleName}")
                    recovery.quarantine(db)
                }
            }
            for ((pageId, entry) in ready) accept(entry.first, pageId, entry.second)
            return complete
        }
    }
}

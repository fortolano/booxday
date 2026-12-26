package com.boox.day.sleepscreen

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.os.Environment
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.diagnostics.Log
import com.boox.day.data.db.DayPageRepository
import com.boox.day.data.db.PageRepository
import com.boox.day.ocr.source.MemoBitmapSource
import com.boox.day.today.DayDigest
import com.boox.day.today.DayDigestLoader
import com.boox.day.data.datastore.AppSettings
import com.onyx.android.sdk.api.device.screensaver.ScreenResourceManager
import com.onyx.android.sdk.api.device.screensaver.ScreenUtils
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.LocalDate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Draws today's agenda and hands it to BOOX as the sleep screen (Oct 2026).
 *
 * BOOX takes the image through the Onyx SDK (ScreenResourceManager.setScreensaver): its system app
 * (com.onyx) is told the file's path and its sleep screen (OnyxDaydreamService) shows it. Tested on
 * the Go 10.3 (Android 15): full size, upright.
 *
 * The image goes straight into Pictures/ (owner, 10 Dec 2026). BOOX shows a sleep image from
 * Pictures/<name>: a file handed over from anywhere else it copies there, and that copy belongs to
 * BOOX, so without All Files Access BooxDay could never delete it (a copy stayed for every update,
 * and turning the setting off left the last agenda on the sleep screen). A file already in Pictures/
 * is shown as it is, with no copy: it stays BooxDay's own, which any app may delete, and once it is
 * deleted BOOX shows its own image again (Go 10.3, firmware 4.2). Builds up to 1.1.4 wrote to
 * Pictures/BooxDay ([oldFolder]); what they left is cleaned up where Android allows it.
 *
 * BOOX ignores a hand-off whose file name it already has: with one fixed name the sleep screen kept
 * the first image of the day (Go 10.3, 24 Oct 2026). So every image gets a new name, and the older
 * files are deleted, keeping the one before in case BOOX has not switched yet.
 *
 * Nothing is drawn or handed over when the day looks the same as last time ([fingerprint]).
 */
object SleepScreenPublisher {
    private const val TAG = "SleepScreenPublisher"
    private const val PREFS = "sleep_agenda"
    private const val KEY_FINGERPRINT = "fingerprint"
    private const val KEY_DATE = "date"
    private const val KEY_FILE = "file"
    private const val KEY_OWNED_FILES = "owned_files"
    /** When the newest image was handed to BOOX ("up to date" checks don't change it). */
    private const val KEY_SENT_MS = "sent_ms"
    private const val NAME_PREFIX = "booxday-today"
    /** The user's own image on its way back to BOOX ([handBack]). */
    private const val BACK_PREFIX = "booxday-back"
    /** The fixed name builds before 24 Oct 2026 used. */
    private const val OLD_FIXED_NAME = "booxday-today.png"
    private val TODAY_FILE_PATTERN = Regex("^booxday-today-\\d{13}\\.png$")
    private val BACK_FILE_PATTERN = Regex("^booxday-back-\\d{13}\\.jpg$")

    private val RECORDED_TODAY_PATTERN = Regex("^booxday-today-\\d{13}-v2\\.png$")

    private val mutex = Mutex()

    /** Pictures/: where BooxDay writes the image and BOOX shows it from. */
    fun folder(): File = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)

    /** Pictures/BooxDay: where builds up to 1.1.4 wrote the image (BOOX then made its own copy in Pictures/). */
    private fun oldFolder(): File = File(folder(), "BooxDay")

    /** The day the image on the sleep screen shows, or null when none was handed over. */
    fun shownDate(context: Context): String? = prefs(context).getString(KEY_DATE, null)

    /** When the sleep screen was last updated (or found up to date), or why the last try failed. */
    val lastWrite = com.boox.day.today.LastWrite(PREFS)

    /**
     * Draws the agenda for now and hands it over when it changed. [force]: hand over even if unchanged
     * (never bypasses a later off toggle or newer generation).
     */
    suspend fun publish(
        context: Context,
        force: Boolean = false,
        expectedGeneration: Long? = null
    ): Boolean = mutex.withLock {
        val app = context.applicationContext
        try {
            if (expectedGeneration != null && SleepAgenda.currentGeneration() != expectedGeneration) {
                Log.i(TAG, "Sleep screen publish skipped: superseded toggle generation")
                return@withLock true
            }
            if (!SleepAgenda.isEnabled(app)) {
                Log.i(TAG, "Sleep screen publish skipped: disabled before render")
                return@withLock true
            }
            val nowMs = System.currentTimeMillis()
            val today = LocalDate.now()
            val (width, height, ppi) = panel(app)
            val sizeClass = SleepSizeClass.of(minOf(width, height), ppi)
            val loader = DayDigestLoader(app)
            val digest = loader.load(today, nextDays = if (sizeClass == SleepSizeClass.LARGE) 3 else 0)
            val choice = settings(app).sleepScreenContent
            val memo = if (sizeClass != SleepSizeClass.COMPACT && choice.memo) memoBitmap(app, loader, today) else null
            val fingerprint = fingerprint(digest, nowMs, sizeClass, memo, choice)
            if (!force && fingerprint == prefs(app).getString(KEY_FINGERPRINT, null)) {
                memo?.recycle()
                lastWrite.succeeded(app)  // still up to date
                return@withLock true
            }

            val bitmap = SleepAgendaRenderer(SleepAgendaStyle.forClass(sizeClass, ppi)).render(
                SleepAgendaRenderer.Input(
                    digest = digest, widthPx = width, heightPx = height, nowMs = nowMs,
                    use24Hour = settings(app).timeFormat == AppSettings.TimeFormat.TwentyFourHour,
                    memo = memo,
                    firstDayOfWeek = settings(app).firstDayOfWeek.dayOfWeek,
                    choice = choice,
                )
            )
            memo?.recycle()
            // Re-check toggle generation right before handing to BOOX so a rapid off toggle never gets overwritten
            if ((expectedGeneration != null && SleepAgenda.currentGeneration() != expectedGeneration) ||
                !SleepAgenda.isEnabled(app)
            ) {
                bitmap.recycle()
                Log.i(TAG, "Sleep screen hand-off aborted: disabled while rendering")
                return@withLock true
            }
            val previous = prefs(app).getString(KEY_FILE, null) ?: OLD_FIXED_NAME
            val file = File(folder().apply { mkdirs() }, "$NAME_PREFIX-$nowMs-v2.png")
            val receipt = try {
                writeImage(file) { out ->
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw java.io.IOException("PNG encoding failed")
                }
            } finally {
                bitmap.recycle()
            }

            val accepted = ScreenResourceManager.setScreensaver(app, file.absolutePath, false)
            Log.i(TAG, "Sleep screen ${if (accepted) "set" else "refused"}: $today, ${sizeClass.name.lowercase()} ${width}x$height, ${file.name}")
            if (accepted) lastWrite.succeeded(app) else lastWrite.failed(app, uiText(R.string.planner_boox_didn_t_take_the_image))
            if (accepted) {
                val owned = ownedFiles(app) + receipt
                prefs(app).edit()
                    .putString(KEY_FINGERPRINT, fingerprint)
                    .putString(KEY_DATE, today.toString())
                    .putString(KEY_FILE, file.name)
                    .putLong(KEY_SENT_MS, nowMs)
                    .putStringSet(KEY_OWNED_FILES, owned)
                    .apply()
                deleteImages(app, keep = setOf(file.name, previous))
            } else {
                file.delete()
            }
            accepted
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c  // cut short, not failed
        } catch (t: Throwable) {
            Log.e(TAG, "Sleep screen not updated", t)
            lastWrite.failed(app, uiText(R.string.planner_the_image_couldn_t_be_made))
            false
        }
    }

    /**
     * What BooxDay knows about the sleep image. "Sent" is all it can know: the Onyx SDK's setScreensaver
     * only sends BOOX a broadcast and answers true whenever the file is a usable picture (read in
     * onyxsdk-device 1.3.6), BOOX's system app listens for it only while it runs, and since the image
     * goes straight into Pictures/ BOOX makes no copy that would prove it took it (until 1.1.4 that
     * copy was the proof).
     */
    enum class Shown { NOT_YET, SENT, FAILED }

    data class Status(val shown: Shown, val atMs: Long, val failReason: String?)

    /**
     * What is known, with when it happened: the picture was sent, the last try failed, or nothing yet.
     * Not "it is on the sleep screen now": the user can pick another sleep image in BOOX Settings,
     * which BooxDay can't read.
     */
    fun status(context: Context): Status {
        val record = lastWrite.read(context)
        val sentMs = prefs(context).getLong(KEY_SENT_MS, 0L).takeIf { it > 0L } ?: record.okMs
        return when {
            record.okMs == 0L && record.failMs == 0L -> Status(Shown.NOT_YET, 0L, null)
            record.failMs > record.okMs -> Status(Shown.FAILED, record.failMs, record.failReason)
            else -> Status(Shown.SENT, sentMs, null)
        }
    }

    /** The image BOOX was last given, for the card's picture. */
    fun currentImage(): File? = runCatching {
        folder().listFiles { f -> TODAY_FILE_PATTERN.matches(f.name) || RECORDED_TODAY_PATTERN.matches(f.name) }
            ?.maxByOrNull { it.name }
    }.getOrNull()

    /** The image as it would look now, for the Settings preview. Null when it can't be drawn. */
    suspend fun preview(context: Context): Bitmap? = try {
        val app = context.applicationContext
        val (width, height, ppi) = panel(app)
        val sizeClass = SleepSizeClass.of(minOf(width, height), ppi)
        val loader = DayDigestLoader(app)
        val today = LocalDate.now()
        val digest = loader.load(today, nextDays = if (sizeClass == SleepSizeClass.LARGE) 3 else 0)
        val choice = settings(app).sleepScreenContent
        val memo = if (sizeClass != SleepSizeClass.COMPACT && choice.memo) memoBitmap(app, loader, today) else null
        SleepAgendaRenderer(SleepAgendaStyle.forClass(sizeClass, ppi)).render(
            SleepAgendaRenderer.Input(
                digest = digest, widthPx = width, heightPx = height, nowMs = System.currentTimeMillis(),
                use24Hour = settings(app).timeFormat == AppSettings.TimeFormat.TwentyFourHour, memo = memo,
                firstDayOfWeek = settings(app).firstDayOfWeek.dayOfWeek,
                choice = choice,
            )
        ).also { memo?.recycle() }
    } catch (t: Throwable) {
        Log.e(TAG, "Preview not drawn", t)
        null
    }

    /**
     * The setting was turned off: serialized under [mutex] with [publish] and [handBack] so an
     * in-flight publish cannot land on top of withdrawal (M7(6)).
     */
    suspend fun withdraw(context: Context, expectedGeneration: Long? = null) = mutex.withLock {
        if (expectedGeneration != null && SleepAgenda.currentGeneration() != expectedGeneration) return@withLock
        withdrawLocked(context)
    }

    /** Synchronous withdrawal fallback for data-wipe/non-coroutine callers. */
    fun withdrawBlocking(context: Context) = kotlinx.coroutines.runBlocking { withdraw(context) }

    private fun withdrawLocked(context: Context) {
        val app = context.applicationContext
        val owned = ownedFiles(app)
        prefs(app).edit().clear().apply()
        deleteImages(app, keep = emptySet(), extraOwned = owned)
        runCatching { File(oldFolder(), "$NAME_PREFIX.tmp").delete() }  // left by a write that was cut short (up to 1.1.4)
    }

    /**
     * The setting went off and the user picked an image to go back to ([SleepBackImage]): BOOX gets it
     * under a new name (it ignores a name it already has). After a publish still running, so that
     * can't land on top. False when BOOX wouldn't take it.
     */
    suspend fun handBack(context: Context, expectedGeneration: Long? = null): Boolean = mutex.withLock {
        val app = context.applicationContext
        if (expectedGeneration != null && SleepAgenda.currentGeneration() != expectedGeneration) return@withLock false
        try {
            val target = File(folder().apply { mkdirs() }, "$BACK_PREFIX-${System.currentTimeMillis()}-v2.jpg")
            val receipt = writeImage(target) { out -> SleepBackImage.file(app).inputStream().use { it.copyTo(out) } }
            if (expectedGeneration != null && SleepAgenda.currentGeneration() != expectedGeneration) {
                target.delete()
                return@withLock false
            }
            val accepted = ScreenResourceManager.setScreensaver(app, target.absolutePath, false)
            Log.i(TAG, "Own image ${if (accepted) "handed back" else "refused"}")
            if (accepted) {
                val owned = ownedFiles(app) + receipt
                prefs(app).edit().putStringSet(KEY_OWNED_FILES, owned).apply()
                deleteImages(app, keep = setOf(target.name))
            } else {
                target.delete()
            }
            accepted
        } catch (t: Throwable) {
            Log.e(TAG, "Own image not handed back", t)
            false
        }
    }

    /**
     * Deletes BooxDay's sleep images except [keep]: in Pictures/, and what builds up to 1.1.4 left in
     * Pictures/BooxDay. BOOX's copies from those builds (in Pictures/, BOOX's own files) only go when
     * BooxDay has All Files Access. The old folder goes too once it is empty.
     */
    private fun deleteImages(context: Context, keep: Set<String>, extraOwned: Set<String> = emptySet()) {
        val owned = ownedFiles(context) + extraOwned
        val stillPresent = mutableSetOf<String>()
        val receipts = owned.filter { '|' in it }.associateBy { it.substringBefore('|') }
        listOf(folder(), oldFolder()).forEach { dir ->
            runCatching {
                dir.listFiles { f -> f.name !in keep && (isOurImage(f.name, owned) || f.name in receipts) && f.isFile }
                    ?.forEach image@{
                        val receipt = receipts[it.name]
                        if (receipt != null) {
                            if (dir != folder()) return@image
                            val matches = runCatching { matchesReceipt(it, receipt) }.getOrElse { _ ->
                                stillPresent += it.name // retry an unreadable file on the next cleanup
                                return@image
                            }
                            if (!matches) return@image
                        }
                        if (!it.delete()) {
                            stillPresent += it.name
                            Log.w(TAG, "Could not delete ${it.absolutePath}")
                        }
                    }
            }.onFailure { Log.w(TAG, "Old sleep images not cleaned up in $dir: ${it.message}") }
        }
        runCatching { oldFolder().delete() }  // only when nothing is left in it
        val remainingOwned = owned.filterTo(mutableSetOf()) {
            val name = it.substringBefore('|')
            name in keep || name in stillPresent
        }
        if (remainingOwned != owned || extraOwned.isNotEmpty()) {
            prefs(context).edit().putStringSet(KEY_OWNED_FILES, remainingOwned).apply()
        }
    }

    private fun ownedFiles(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_OWNED_FILES, emptySet())?.toSet() ?: emptySet()

    internal fun isOurImage(name: String, owned: Set<String> = emptySet()): Boolean =
        name in owned || name == OLD_FIXED_NAME || TODAY_FILE_PATTERN.matches(name) || BACK_FILE_PATTERN.matches(name)

    /** The panel's portrait size in pixels and its pixels per inch. */
    internal fun panel(context: Context): Triple<Int, Int, Int> {
        val size = runCatching { ScreenUtils.getScreenSize(context) }.getOrNull()
            ?: Resources.getSystem().displayMetrics.let { intArrayOf(it.widthPixels, it.heightPixels) }
        // Physical pixels per inch (BooxDay changes the app's density, not the panel's xdpi)
        val ppi = Resources.getSystem().displayMetrics.xdpi.toInt().takeIf { it in 150..500 } ?: 300
        return Triple(minOf(size[0], size[1]), maxOf(size[0], size[1]), ppi)
    }

    private suspend fun memoBitmap(context: Context, loader: DayDigestLoader, date: LocalDate): Bitmap? {
        val pageId = loader.memoPageId(date) ?: return null
        return MemoBitmapSource(context, DayPageRepository(context), PageRepository(context)).renderPage(date.toString(), pageId)
    }

    /**
     * What the image depends on: the day's content, which events are over or on (that changes
     * with the clock, not with the data), the size class, a sample of the memo page's pixels, and
     * what the user chose to show.
     */
    internal fun fingerprint(digest: DayDigest, nowMs: Long, sizeClass: SleepSizeClass, memo: Bitmap?, choice: SleepScreenContent): String {
        val timed = digest.events.filter { !it.allDay }
        val over = timed.count { (it.endMs ?: it.startMs) <= nowMs }
        val on = timed.filter { it.startMs <= nowMs && (it.endMs ?: it.startMs) > nowMs }.map { it.id }
        var memoHash = 0
        if (memo != null) {
            val stepX = maxOf(1, memo.width / 48)
            val stepY = maxOf(1, memo.height / 64)
            for (y in 0 until memo.height step stepY) for (x in 0 until memo.width step stepX) {
                memoHash = 31 * memoHash + memo.getPixel(x, y)
            }
        }
        return listOf(digest.hashCode(), over, on, sizeClass, memoHash, choice).joinToString("|")
    }

    /**
     * Saves the image under its own name from the first byte (10 Dec 2026). Without All Files Access
     * Android lets an app put only pictures in Pictures/: the "booxday-today.tmp" this wrote first was
     * refused (EPERM), so nobody without that access got a sleep screen ("the image couldn't be made").
     * No temp file is needed: every image has a new name, and BOOX hears of it only once it is whole.
     * Keep every name written to Pictures/ an image name (.png, .jpg).
     */
    internal fun writeImage(target: File, write: (OutputStream) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        // Fail without truncating or deleting a file already present under this name.
        val stream = Files.newOutputStream(target.toPath(), StandardOpenOption.CREATE_NEW)
        try {
            DigestOutputStream(stream, digest).use(write)
            return "${target.name}|${target.length()}|${digest.digest().toHex()}"
        } catch (t: Throwable) {
            runCatching { target.delete() }
            throw t
        }
    }

    // New names deliberately do not match the legacy patterns. A replacement under
    // the same name belongs to the user, even when its size and timestamp match.
    internal fun matchesReceipt(file: File, receipt: String): Boolean {
        if (!receipt.startsWith("${file.name}|${file.length()}|")) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex() == receipt.substringAfterLast('|')
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun settings(context: Context): AppSettings = SleepAgenda.settings(context)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

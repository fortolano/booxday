package com.boox.day.sleepscreen

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.os.Environment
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
import java.time.LocalDate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Draws today's agenda and hands it to BOOX as the sleep screen (Oct 2026).
 *
 * BOOX takes the image through the Onyx SDK (ScreenResourceManager.setScreensaver): its system app
 * (com.onyx) copies the file and its sleep screen (OnyxDaydreamService) shows the copy. Tested on the
 * Go 10.3 (Android 15): full size, upright. The copy lands in Pictures/ under the same file name.
 *
 * BOOX ignores a hand-off whose file name it already has: with one fixed name the sleep screen kept
 * the first image of the day (Go 10.3, 24 Oct 2026). So every image gets a new name, and the older
 * files are deleted here and in Pictures/, keeping the one before in case BOOX has not switched yet.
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
    /** The last image whose copy BOOX was seen to make: it is on the sleep screen. */
    private const val KEY_CONFIRMED_FILE = "confirmed_file"
    /** When the newest image was handed to BOOX ("up to date" checks don't change it). */
    private const val KEY_SENT_MS = "sent_ms"
    private const val NAME_PREFIX = "booxday-today"
    /** The user's own image on its way back to BOOX ([handBack]). */
    private const val BACK_PREFIX = "booxday-back"
    /** The fixed name builds before 24 Oct 2026 used. */
    private const val OLD_FIXED_NAME = "booxday-today.png"
    private val TODAY_FILE_PATTERN = Regex("^booxday-today-\\d{13}\\.png$")
    private val BACK_FILE_PATTERN = Regex("^booxday-back-\\d{13}\\.jpg$")

    private val mutex = Mutex()

    /** The folder BooxDay writes the image to; BOOX reads it from there. */
    fun folder(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "BooxDay")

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
    ): Boolean {
        var handed: String? = null
        val result = publishLocked(context, force, expectedGeneration) { handed = it }
        // Outside the lock: a refresh that replaces this one only cuts the wait short
        handed?.let { awaitBooxCopy(context.applicationContext, it) }
        return result
    }

    private suspend fun publishLocked(
        context: Context,
        force: Boolean,
        expectedGeneration: Long?,
        onHanded: (String) -> Unit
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
            val file = write(bitmap, "$NAME_PREFIX-$nowMs.png")
            bitmap.recycle()

            val accepted = ScreenResourceManager.setScreensaver(app, file.absolutePath, false)
            Log.i(TAG, "Sleep screen ${if (accepted) "set" else "refused"}: $today, ${sizeClass.name.lowercase()} ${width}x$height, ${file.name}")
            if (accepted) lastWrite.succeeded(app) else lastWrite.failed(app, "BOOX didn't take the image")
            if (accepted) {
                val owned = ownedFiles(app) + file.name
                prefs(app).edit()
                    .putString(KEY_FINGERPRINT, fingerprint)
                    .putString(KEY_DATE, today.toString())
                    .putString(KEY_FILE, file.name)
                    .putLong(KEY_SENT_MS, nowMs)
                    .putStringSet(KEY_OWNED_FILES, owned)
                    .apply()
                deleteImages(app, keep = setOf(file.name, previous))
                onHanded(file.name)
            } else {
                file.delete()
            }
            accepted
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c  // cut short, not failed
        } catch (t: Throwable) {
            Log.e(TAG, "Sleep screen not updated", t)
            lastWrite.failed(app, "the image couldn't be made")
            false
        }
    }

    /**
     * Whether BOOX took the last image (9 Dec 2026). The Onyx SDK's setScreensaver only sends BOOX a
     * broadcast and always answers true (read in onyxsdk-device 1.3.6), and BOOX's system app listens
     * for it only while it runs (a receiver it registers itself: Note Mini C, Android 16), so "accepted"
     * said nothing. BOOX copies an image it takes into Pictures/ under the same name, which is what its
     * sleep screen shows: that copy is the proof. Without All Files Access the copy can't be seen, so
     * not finding it means "not confirmed", never "failed".
     */
    enum class Shown { NOT_YET, ON_SLEEP_SCREEN, SENT_NOT_CONFIRMED, FAILED }

    data class Status(val shown: Shown, val atMs: Long, val failReason: String?)

    /**
     * What is known, with when it happened: BOOX's copy seen (and when the picture was sent), sent but
     * not seen, the last try failed, or nothing yet. Not "it is on the sleep screen now": the user can
     * pick another sleep image in BOOX Settings, which BooxDay can't read.
     */
    fun status(context: Context): Status {
        val record = lastWrite.read(context)
        val prefs = prefs(context)
        val file = prefs.getString(KEY_FILE, null)
        val sentMs = prefs.getLong(KEY_SENT_MS, 0L).takeIf { it > 0L } ?: record.okMs
        return when {
            record.okMs == 0L && record.failMs == 0L -> Status(Shown.NOT_YET, 0L, null)
            record.failMs > record.okMs -> Status(Shown.FAILED, record.failMs, record.failReason)
            file != null && isConfirmed(context, file) -> Status(Shown.ON_SLEEP_SCREEN, sentMs, null)
            else -> Status(Shown.SENT_NOT_CONFIRMED, sentMs, null)
        }
    }

    /** The image BOOX was last given (BooxDay's own copy), for the card's picture. */
    fun currentImage(): File? = runCatching {
        folder().listFiles { f -> TODAY_FILE_PATTERN.matches(f.name) }?.maxByOrNull { it.name }
    }.getOrNull()

    private fun booxCopy(name: String): File? = folder().parentFile?.let { File(it, name) }

    private fun isConfirmed(context: Context, name: String): Boolean {
        if (prefs(context).getString(KEY_CONFIRMED_FILE, null) == name) return true
        // BOOX may copy it after the hand-off's own wait: look again
        val seen = runCatching { booxCopy(name)?.exists() == true }.getOrDefault(false)
        if (seen) prefs(context).edit().putString(KEY_CONFIRMED_FILE, name).apply()
        return seen
    }

    /** Up to 6 s for BOOX's copy of [name] (it made it within a second on the Go 10.3). */
    private suspend fun awaitBooxCopy(context: Context, name: String) {
        repeat(12) {
            // Only while it is still the newest image: a later hand-off has its own wait
            if (prefs(context).getString(KEY_FILE, null) != name) return
            if (runCatching { booxCopy(name)?.exists() == true }.getOrDefault(false)) {
                prefs(context).edit().putString(KEY_CONFIRMED_FILE, name).apply()
                Log.i(TAG, "BOOX took the sleep image")
                return
            }
            kotlinx.coroutines.delay(500)
        }
        Log.i(TAG, "BOOX's copy of the sleep image not seen")
    }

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
        runCatching { File(folder(), "$NAME_PREFIX.tmp").delete() }  // left by a write that was cut short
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
            val target = File(folder().apply { mkdirs() }, "$BACK_PREFIX-${System.currentTimeMillis()}.jpg")
            SleepBackImage.file(app).copyTo(target)
            if (expectedGeneration != null && SleepAgenda.currentGeneration() != expectedGeneration) {
                target.delete()
                return@withLock false
            }
            val accepted = ScreenResourceManager.setScreensaver(app, target.absolutePath, false)
            Log.i(TAG, "Own image ${if (accepted) "handed back" else "refused"}")
            if (accepted) {
                val owned = ownedFiles(app) + target.name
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

    /** Deletes BooxDay's sleep images, in its folder and BOOX's copies in Pictures/, except [keep]. */
    private fun deleteImages(context: Context, keep: Set<String>, extraOwned: Set<String> = emptySet()) {
        val owned = ownedFiles(context) + extraOwned
        val stillPresent = mutableSetOf<String>()
        listOfNotNull(folder(), folder().parentFile).forEach { dir ->
            runCatching {
                dir.listFiles { f -> isOurImage(f.name, owned) && f.isFile && f.name !in keep }
                    ?.forEach {
                        if (!it.delete()) {
                            stillPresent += it.name
                            Log.w(TAG, "Could not delete ${it.absolutePath}")
                        }
                    }
            }.onFailure { Log.w(TAG, "Old sleep images not cleaned up in $dir: ${it.message}") }
        }
        if (extraOwned.isEmpty()) {
            val remainingOwned = owned.filterTo(mutableSetOf()) { it in keep || it in stillPresent }
            if (remainingOwned != owned) {
                prefs(context).edit().putStringSet(KEY_OWNED_FILES, remainingOwned).apply()
            }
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
     * Keep every name written here an image name (.png, .jpg).
     */
    private fun write(bitmap: Bitmap, name: String): File {
        val dir = folder().apply { mkdirs() }
        val target = File(dir, name)
        try {
            val ok = target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (!ok) throw java.io.IOException("Failed to encode PNG for $name")
        } catch (t: Throwable) {
            runCatching { target.delete() }
            throw t
        }
        return target
    }

    private fun settings(context: Context): AppSettings = SleepAgenda.settings(context)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

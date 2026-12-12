package com.boox.day.export

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.boox.day.today.DayDigest
import com.boox.day.today.DigestEvent
import com.boox.day.today.DigestMemoPage
import com.boox.day.today.DigestTask
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * The Markdown daily note (Oct 2026): what it says, and that writing it again replaces only Boox
 * Day's part of the file. Robolectric for the file written to Documents/BooxDay/Daily Notes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DailyNoteMarkdownTest {

    private val zone = ZoneId.of("America/Toronto")
    private val day = LocalDate.of(2026, 10, 24)

    @After
    fun tearDown() {
        File(DailyNoteWriter.defaultFolder(), "2026-10-24.md").delete()
    }

    private fun at(h: Int, m: Int) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()

    private val digest = DayDigest(
        date = day,
        events = listOf(
            DigestEvent("a", "Holiday", at(0, 0), null, allDay = true),
            DigestEvent("e", "Team\nmeeting", at(9, 0), at(10, 30), allDay = false, location = "Room 4",
                booxNoteTitles = listOf("Meeting notes")),
        ),
        tasks = listOf(
            DigestTask("t1", "Buy bread", completed = true),
            DigestTask("t2", "Call dentist", completed = false, priority = "A", fullText = "Call dentist\nask about Tuesday"),
            DigestTask("t3", "Book the 3 PM slot", completed = false, isSubtask = true),
            DigestTask("t4", null, completed = false),
        ),
        streakDays = 3,
        memoPages = listOf(
            DigestMemoPage("p1", "Ideas for the garden\nTomatoes", textBoxes = listOf("Typed note"), hasInk = true),
            DigestMemoPage("p2", null, hasInk = true),
            DigestMemoPage("p3", null, hasInk = false),
        ),
    )

    @Test
    fun noteListsTheDay() {
        val block = DailyNoteMarkdown.block(digest, use24Hour = false, zone = zone, locale = Locale.US)
        val expected = """
            <!-- booxday:start -->
            # Saturday, October 24, 2026

            ## Schedule
            - All day: Holiday
            - 9:00 AM–10:30 AM: Team meeting (Room 4)
              - BOOX Note: Meeting notes

            ## Tasks
            - [x] Buy bread
            - [ ] (A) Call dentist
              ask about Tuesday
              - [ ] Book the 3 PM slot
            - [ ] _Handwritten task (not read yet)_

            ## Memos

            ### Page 1

            Ideas for the garden
            Tomatoes

            > Typed note

            ### Page 2

            _Handwriting not read yet._

            <!-- booxday:end -->
        """.trimIndent()
        assertEquals(expected, block)
    }

    @Test
    fun unreadHandwritingSaysWhyItWaits() {
        val block = DailyNoteMarkdown.block(
            digest,
            use24Hour = false,
            zone = zone,
            locale = Locale.US,
            memoWaitReason = "no internet (Wi-Fi is off)"
        )
        assertTrue(block.contains("_Handwriting not read yet: no internet (Wi-Fi is off)._"))
        assertFalse(block.contains("_Handwriting not read yet._"))
    }

    @Test
    fun anEmptyDaySaysSo() {
        val block = DailyNoteMarkdown.block(DayDigest(day, emptyList(), emptyList(), 0), use24Hour = true, zone = zone, locale = Locale.US)
        assertTrue(block.contains("## Schedule\nNo events."))
        assertTrue(block.contains("## Tasks\nNo tasks."))
        assertFalse(block.contains("## Memos"))
    }

    @Test
    fun aPlaceOnSeveralLinesStaysInItsListItem() {
        val event = DigestEvent("p", "Activity", at(10, 0), at(12, 0), allDay = false,
            location = "6270 126 Street \r\nSURREY, BC V3X 1T9 \nCANADA\n")
        val block = DailyNoteMarkdown.block(DayDigest(day, listOf(event), emptyList(), 0), use24Hour = true, zone = zone, locale = Locale.US)
        assertTrue(block.contains("- 10:00–12:00: Activity (6270 126 Street SURREY, BC V3X 1T9 CANADA)\n\n## Tasks"))
    }

    @Test
    fun writingAgainKeepsTheUsersOwnText() {
        val first = DailyNoteMarkdown.merge(null, "<!-- booxday:start -->\nold\n<!-- booxday:end -->", "---\ndate: x\n---\n")
        assertTrue(first.startsWith("---\ndate: x\n---\n"))
        val edited = first + "\nMy own thoughts.\n"
        val second = DailyNoteMarkdown.merge(edited, "<!-- booxday:start -->\nnew\n<!-- booxday:end -->", "---\n")
        assertEquals(edited.replace("old", "new"), second)
    }

    @Test
    fun aFileWithoutBooxDaysPartGetsItAtTheEnd() {
        val merged = DailyNoteMarkdown.merge("# My day\nNotes", "<!-- booxday:start -->\nx\n<!-- booxday:end -->", "---\n")
        assertEquals("# My day\nNotes\n\n<!-- booxday:start -->\nx\n<!-- booxday:end -->\n", merged)
    }

    @Test
    fun theDefaultFolderGetsOneFilePerDay() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val block = DailyNoteMarkdown.block(digest, use24Hour = true, zone = zone, locale = Locale.US)
        DailyNoteWriter.write(context, "2026-10-24.md") { DailyNoteMarkdown.merge(it, block, DailyNoteMarkdown.frontMatter(digest)) }
        val file = File(DailyNoteWriter.defaultFolder(), "2026-10-24.md")
        file.appendText("\nAdded in Obsidian.\n")

        val changed = digest.copy(tasks = digest.tasks.map { if (it.id == "t2") it.copy(completed = true) else it })
        val block2 = DailyNoteMarkdown.block(changed, use24Hour = true, zone = zone, locale = Locale.US)
        DailyNoteWriter.write(context, "2026-10-24.md") { DailyNoteMarkdown.merge(it, block2, DailyNoteMarkdown.frontMatter(changed)) }

        val text = file.readText()
        assertTrue(text.startsWith("---\ndate: 2026-10-24\nsource: BooxDay\n---\n"))
        assertTrue(text.contains("- [x] (A) Call dentist"))
        assertTrue(text.trimEnd().endsWith("Added in Obsidian."))
        assertEquals(1, Regex("booxday:start").findAll(text).count())
        assertFalse(File(DailyNoteWriter.defaultFolder(), "2026-10-24.md.tmp").exists())
    }

    @Test
    fun failedReplacementPreservesOriginalNote() {
        val tempDir = File(ApplicationProvider.getApplicationContext<Application>().cacheDir, "daily-note-safe-replace").apply {
            deleteRecursively()
            mkdirs()
        }
        val target = File(tempDir, "2026-10-24.md").apply { writeText("User notes that must survive") }
        val tmp = File(tempDir, "2026-10-24.md.tmp").apply { writeText("Replacement content") }

        val result = runCatching {
            DailyNoteWriter.replaceFileSafely(tmp, target) { from, to ->
                if (from == tmp && to == target) false else from.renameTo(to)
            }
        }

        assertTrue(result.isFailure)
        assertEquals("User notes that must survive", target.readText())
        assertFalse(tmp.exists())
        tempDir.deleteRecursively()
    }

    @Test
    fun repeatedInterruptionsKeepTheLastCompleteNoteAndRespectExternalEdits() {
        val dir = File(ApplicationProvider.getApplicationContext<Application>().cacheDir, "note-recovery")
        val original = "Original\nMy own lines".toByteArray()
        var document = original
        fun attempt(write: (ByteArray) -> Unit) = runCatching {
            DailyNoteWriter.writeOverSafely(dir, "day", document,
                { "Updated\n" + it!!.substringAfter('\n') }, { document }, write)
        }
        // Simulate a provider returning success after a short write, then failing to restore.
        assertTrue(attempt { bytes -> document = bytes.copyOf(3) }.isFailure)
        assertTrue(attempt { bytes -> document = bytes.copyOf(2) }.isFailure)
        assertTrue(original.contentEquals(File(dir, "day.old").readBytes()))
        attempt { document = it }.getOrThrow()
        assertEquals("Updated\nMy own lines", document.decodeToString())
        assertTrue(dir.listFiles().isNullOrEmpty())

        assertTrue(attempt { document = "Edited elsewhere".toByteArray() }.isFailure)
        assertEquals("Edited elsewhere", document.decodeToString())
    }

    // Audit BD-14 (Dec 2026): a note in a picked folder is written over in place; a cut write lost the user's own lines
    @Test
    fun aCutWriteInAPickedFolderDoesNotLoseTheUsersOwnLines() {
        val keepDir = File(ApplicationProvider.getApplicationContext<Application>().cacheDir, "daily-note-kept").apply { deleteRecursively() }
        val original = "BLOCK v1\nMy private journal"
        var document = original.toByteArray()  // the file in the picked folder
        val update: (String?) -> String = { existing -> "BLOCK v2 with more words\n" + existing!!.substringAfter('\n') }

        // 1. The write fails after a few bytes, and the old text can't be written back either
        val failed = runCatching {
            DailyNoteWriter.writeOverSafely(keepDir, "note", document, update) { bytes ->
                document = bytes.copyOf(5)  // "wt" emptied the file, then the write stopped
                throw java.io.IOException("No space left on device")
            }
        }
        assertTrue(failed.isFailure)
        assertEquals("BLOCK", document.decodeToString())

        // 2. The next write finds the cut note and makes the new one from the text kept on the tablet
        DailyNoteWriter.writeOverSafely(keepDir, "note", document, update) { document = it }
        assertEquals("BLOCK v2 with more words\nMy private journal", document.decodeToString())
        assertTrue("nothing stays kept after a whole write", keepDir.listFiles().isNullOrEmpty())

        // 3. A failed write whose old text CAN be written back leaves the note as it was
        val before = document
        val failedAgain = runCatching {
            var first = true
            DailyNoteWriter.writeOverSafely(keepDir, "note", document, { "replacement" }) { bytes ->
                if (first) { first = false; document = ByteArray(0); throw java.io.IOException("cut") }
                document = bytes
            }
        }
        assertTrue(failedAgain.isFailure)
        assertEquals(before.decodeToString(), document.decodeToString())

        // 3b. The write fails, and writing the old text back is cut short too: still found next time
        var call = 0
        runCatching {
            DailyNoteWriter.writeOverSafely(keepDir, "note", document, { "replacement" }) { bytes ->
                call++
                document = if (call == 1) ByteArray(0) else bytes.copyOf(8)
                throw java.io.IOException("cut")
            }
        }
        assertEquals("BLOCK v2", document.decodeToString())
        DailyNoteWriter.writeOverSafely(keepDir, "note", document, { existing -> existing!! }) { document = it }
        assertEquals(before.decodeToString(), document.decodeToString())

        // 4. Kept text never replaces a note the user changed since
        runCatching {
            DailyNoteWriter.writeOverSafely(keepDir, "note", document, update) { throw java.io.IOException("can't open") }
        }
        document = "BLOCK v2 with more words\nRewritten by the user".toByteArray()
        DailyNoteWriter.writeOverSafely(keepDir, "note", document, { existing -> existing!! + "!" }) { document = it }
        assertEquals("BLOCK v2 with more words\nRewritten by the user!", document.decodeToString())
        keepDir.deleteRecursively()
    }
}

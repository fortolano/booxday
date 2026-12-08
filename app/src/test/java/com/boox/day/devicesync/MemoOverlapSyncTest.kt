package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.DayPage
import com.boox.day.data.db.Page
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.editor.MemoOverlap
import com.boox.day.editor.utils.Pen
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Two tablets add a note to the same blank spot of a memo page while apart (Dec 2026, cross-device
 * plan phase 4). After they sync, both know it and offer to move the other tablet's note below;
 * no stroke is changed by finding it; and the move, made on one, arrives on the other.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MemoOverlapSyncTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cloud = FakeSyncTransport()

    private fun stroke(id: String, x0: Float, y0: Float, x1: Float, y1: Float) = Stroke(
        id = id, size = 4f, pen = Pen.BALLPEN, top = minOf(y0, y1), bottom = maxOf(y0, y1), left = minOf(x0, x1), right = maxOf(x0, x1),
        points = listOf(StrokePoint(x0, y0), StrokePoint((x0 + x1) / 2, (y0 + y1) / 2), StrokePoint(x1, y1)), pageId = "p1"
    )

    private fun SyncSimDevice.write(vararg strokes: Stroke) {
        wallClock.addAndGet(5_000L)
        db.strokeDao().create(strokes.toList())
    }

    private fun SyncSimDevice.place(id: String) = db.strokeDao().getById(id)?.let { it.left to it.top }

    @Test fun `two notes written apart in the same spot are offered on both tablets, and the move arrives`() = runBlocking {
        val go103 = SyncSimDevice(context, "dev-go103", "BOOX Go 10.3", SimScreens.go103, cloud)
        val go6 = SyncSimDevice(context, "dev-go6", "BOOX Go 6", SimScreens.go6, cloud, initialWallMs = 1_765_000_050_000L)

        // A page both tablets have, with one old line on it
        go103.db.pageDao().create(Page(id = "p1"))
        go103.db.dayPageDao().insert(DayPage(date = "2026-12-08", pageIds = listOf("p1"), openPageId = "p1"))
        go103.write(stroke("old", 60f, 100f, 800f, 150f))
        go103.sync(); go6.sync(); go103.sync()
        assertNotNull(go6.place("old"))

        // Apart: each adds a note under the old line, in the same spot
        go103.write(stroke("a1", 60f, 300f, 700f, 350f), stroke("a2", 60f, 380f, 500f, 430f))
        go6.write(stroke("b1", 80f, 310f, 600f, 360f))

        go103.sync()                    // uploads first: nothing unusual for it
        assertNull(go103.overlapStore.offer("p1"))
        val before = go103.db.strokeDao().getAllForPage("p1").associate { it.id to it.points }

        go6.sync()                      // the Go 10.3 note arrives on the Go 6's unsent one
        val onGo6 = go6.overlapStore.offer("p1")
        assertNotNull("the Go 6 knows", onGo6)
        assertEquals(setOf("a1", "a2"), onGo6!!.moveIds.toSet())      // the whole other note, second line too
        assertEquals(listOf("b1"), onGo6.otherIds)
        assertTrue("told with the upload that just went", go6.overlapStore.notesToSend().isEmpty())

        go103.sync()                    // the Go 6 note arrives, with what the Go 6 found
        val onGo103 = go103.overlapStore.offer("p1")
        assertNotNull("the Go 10.3 knows too", onGo103)
        assertEquals(listOf("b1"), onGo103!!.moveIds)                 // from here, the other tablet's note is the Go 6's
        assertEquals(setOf("a1", "a2"), onGo103.otherIds.toSet())

        // Finding it changed no stroke anywhere
        assertEquals(60f to 300f, go6.place("a1"))
        assertEquals(80f to 310f, go103.place("b1"))
        before.forEach { (id, points) -> assertEquals(points, go103.db.strokeDao().getById(id)!!.points) }

        // "Move It Below" on the Go 10.3: the Go 6's note goes under everything, same id
        val b1 = go103.db.strokeDao().getById("b1")!!
        val dy = MemoOverlap.moveDownBy(noteTop = b1.top, contentBottom = 430f)
        go103.wallClock.addAndGet(5_000L)
        go103.db.strokeDao().deleteAll(listOf("b1"))
        go103.db.strokeDao().create(stroke("b1", 80f, 310f + dy, 600f, 360f + dy))
        go103.sync(); go6.sync()
        assertEquals(80f to 310f + dy, go6.place("b1"))
        assertEquals(60f to 300f, go6.place("a1"))
    }

    @Test fun `a note added next to the other tablet's is no overlap`() = runBlocking {
        val go103 = SyncSimDevice(context, "dev-go103", "BOOX Go 10.3", SimScreens.go103, cloud)
        val go6 = SyncSimDevice(context, "dev-go6", "BOOX Go 6", SimScreens.go6, cloud, initialWallMs = 1_765_000_050_000L)
        go103.db.pageDao().create(Page(id = "p1"))
        go103.db.dayPageDao().insert(DayPage(date = "2026-12-08", pageIds = listOf("p1"), openPageId = "p1"))
        go103.write(stroke("old", 60f, 100f, 800f, 150f))
        go103.sync(); go6.sync(); go103.sync()

        go103.write(stroke("a1", 60f, 300f, 700f, 350f))
        go6.write(stroke("b1", 60f, 500f, 600f, 550f))     // lower down: clear of it
        go103.sync(); go6.sync(); go103.sync()
        assertNull(go6.overlapStore.offer("p1"))
        assertNull(go103.overlapStore.offer("p1"))
        assertTrue(go6.overlapStore.notesToSend().isEmpty())
    }
}

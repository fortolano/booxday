package com.boox.day.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.editor.utils.Pen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Audit BD-04 (Dec 2026): a stroke whose save failed was only logged. It stayed on screen, looked
 * saved and was gone after a restart. Now it is kept and saved later, unless the user removed it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UnsavedStrokesTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val realSave = UnsavedStrokes.save
    private val realTell = UnsavedStrokes.tell

    @Before
    fun setUp() = UnsavedStrokes.resetForTest()

    @After
    fun tearDown() {
        UnsavedStrokes.resetForTest()
        UnsavedStrokes.save = realSave
        UnsavedStrokes.tell = realTell
    }

    @Test
    fun aStrokeThatFailedToSaveIsSavedLater_unlessItWasRemoved() {
        val saved = mutableListOf<String>()
        val told = mutableListOf<Boolean>()
        var storageFull = true
        UnsavedStrokes.save = { _, _, strokes ->
            if (storageFull) throw java.io.IOException("No space left on device")
            saved += strokes.map { it.id }
        }
        UnsavedStrokes.tell = { told += it }

        UnsavedStrokes.keep(context, listOf(stroke("a", "page-1"), stroke("b", "page-1"), stroke("c", "page-2")))
        assertEquals("the user is told once", listOf(false), told)

        UnsavedStrokes.retryOnce(context)
        assertEquals("still kept while saving fails", 3, UnsavedStrokes.pendingCount())

        // The user erases one of them: it must not come back with a later save
        UnsavedStrokes.drop(listOf("b"))
        storageFull = false
        UnsavedStrokes.retryOnce(context)

        assertEquals(listOf("a", "c"), saved.sorted())
        assertEquals(0, UnsavedStrokes.pendingCount())
    }

    private fun stroke(id: String, pageId: String) = Stroke(
        id = id, size = 3f, pen = Pen.BALLPEN, top = 0f, bottom = 4f, left = 0f, right = 4f,
        points = listOf(StrokePoint(x = 1f, y = 2f), StrokePoint(x = 3f, y = 4f)), pageId = pageId
    )
}

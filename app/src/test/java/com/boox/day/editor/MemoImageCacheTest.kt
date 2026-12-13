package com.boox.day.editor

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.PageDataManager
import com.boox.day.data.db.Image
import com.boox.day.data.db.Stroke
import com.boox.day.data.db.StrokePoint
import com.boox.day.editor.drawing.ImageTarget
import com.boox.day.editor.drawing.clearImageCache
import com.boox.day.editor.drawing.drawImage
import com.boox.day.editor.drawing.imageCacheBytes
import com.boox.day.editor.drawing.primeVisibleImages
import com.boox.day.editor.utils.Pen
import com.boox.day.io.decodeImageBounds
import java.io.File
import java.util.Date
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MemoImageCacheTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val file = File(context.cacheDir, "memo-image-test.png")
    private val uri = Uri.fromFile(file)
    private val image = Image(width = 32, height = 24, uri = uri.toString(), pageId = "memo")

    @After fun clear() = clearImageCache()

    @Test fun aFittedPictureNeverReplacesSourceDetailOrANewerRevision() = runBlocking {
        val source = Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.WHITE)
        source.setPixel(1, 1, Color.BLACK)
        fun save() = file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        save()
        // BitmapFactory returns null pixels on a successful bounds-only read.
        assertEquals(128 to 96, decodeImageBounds(context, uri))
        primeVisibleImages(context, listOf(image), Rect(0, 0, 32, 24), ImageTarget.PAGE_SIZE)
        assertEquals(32 * 24 * 4, imageCacheBytes())

        val output = Bitmap.createBitmap(128, 96, Bitmap.Config.ARGB_8888)
        val enlarged = Canvas(output).apply { scale(4f, 4f) }
        assertTrue(drawImage(context, enlarged, image, Offset.Zero, ImageTarget.EXPORT))
        assertTrue(source.sameAs(output))
        assertEquals(32 * 24 * 4, imageCacheBytes())

        // Zoom prepares the original for subsequent draws, even when a fitted copy exists.
        primeVisibleImages(context, listOf(image), Rect(0, 0, 32, 24), ImageTarget.ORIGINAL)
        assertEquals(32 * 24 * 4 + source.allocationByteCount, imageCacheBytes())
        file.writeBytes(byteArrayOf(1, 2, 3))
        output.eraseColor(Color.TRANSPARENT)
        assertTrue(drawImage(context, enlarged, image, Offset.Zero))
        assertTrue(source.sameAs(output))

        source.eraseColor(Color.BLUE)
        save()
        val changed = image.copy(updatedAt = Date(image.updatedAt.time + 1))
        val page = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        assertTrue(drawImage(context, Canvas(page), changed, Offset.Zero, ImageTarget.PAGE_SIZE))
        assertEquals(Color.BLUE, page.getPixel(12, 9))
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(decodeImageBounds(context, uri))
    }

    @Test fun measuringAnIncompletePageDoesNotDeclareItLoaded() {
        val id = "partial-memo"
        val point = StrokePoint(1f, 1f)
        val line = Stroke(size = 1f, pen = Pen.BALLPEN, pageId = id,
            top = 0f, left = 0f, right = 2f, bottom = 2f, points = List(32768) { point })
        val store = PageDataManager
        store.setStrokes(id, emptyList())
        store.setImages(id, emptyList())
        try {
            val before = store.getUsedMemory()
            store.appendStrokes(id, listOf(line, line))
            assertEquals(before + 1, store.getUsedMemory())
            assertFalse(store.validatePageDataLoaded(id))
            store.removeCachedStrokes(listOf(line.id), id)
            assertEquals(before, store.getUsedMemory())
        } finally {
            store.removePage(id)
        }
    }
}

package com.boox.day.widget

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.boox.day.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The pictures of My Day in the widget picker (9 Dec 2026). BOOX's picker shows a widget's
 * previewImage and ignores previewLayout, so My Day showed only the app icon there (Note Mini C,
 * Android 16) while other apps showed their widget. These are the preview layouts drawn to PNG.
 *
 * Always written to app/build/widget-previews/ for review. With BOOXDAY_WRITE_WIDGET_PREVIEWS=1 they
 * also replace the ones in res/drawable-nodpi (do that after changing a preview layout).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w800dp-h1200dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MyDayWidgetPreviewImagesTest {

    private class Look(val layout: Int, val file: String, val widthDp: Int, val heightDp: Int)

    private val looks = listOf(
        Look(R.layout.widget_my_day_compact_preview, "widget_my_day_compact_preview_image", 300, 150),
        Look(R.layout.widget_my_day_preview, "widget_my_day_tall_preview_image", 300, 330),
        Look(R.layout.widget_my_day_wide_preview, "widget_my_day_wide_preview_image", 560, 270),
    )

    @Test
    fun drawPreviews() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val density = context.resources.displayMetrics.density
        val write = System.getenv("BOOXDAY_WRITE_WIDGET_PREVIEWS") == "1"
        val review = File("build/widget-previews").apply { mkdirs() }
        for (look in looks) {
            val view = LayoutInflater.from(context).inflate(look.layout, null)
            val w = (look.widthDp * density).toInt()
            // As tall as its content needs, at least the look's own height: a fixed height cut the
            // Tall look's buttons and squeezed the Small look's second event
            view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val h = maxOf(view.measuredHeight, (look.heightDp * density).toInt())
            view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, w, h)
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            view.draw(canvas)
            // The picker frames each preview itself: no frame here, but nothing may spill off the edge
            val targets = listOf(File(review, "${look.file}.png")) +
                if (write) listOf(File("src/main/res/drawable-nodpi/${look.file}.png")) else emptyList()
            for (target in targets) {
                target.parentFile?.mkdirs()
                target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            assertTrue("${look.file} drew nothing", (0 until h step 4).any { y -> (0 until w step 4).any { x -> bitmap.getPixel(x, y) != Color.WHITE } })
        }
    }
}

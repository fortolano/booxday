package com.boox.day.ui.dialogs

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import com.boox.day.editor.drawing.drawScreenPattern
import com.boox.day.sleepscreen.SleepAgendaRenderer
import com.boox.day.sleepscreen.SleepAgendaStyle
import com.boox.day.sleepscreen.SleepScreenPictureAndStatus
import com.boox.day.sleepscreen.SleepScreenPublisher
import com.boox.day.sleepscreen.SleepSizeClass
import com.boox.day.today.DayDigest
import com.boox.day.ui.components.SettingCard
import com.boox.day.widget.MyDayHomeScreenContent
import com.boox.day.widget.WidgetLook
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate

/**
 * The 9 Dec 2026 screens (Page background, a memo in each pattern, the two My Day cards) drawn at
 * each tablet's real size and density, saved to app/build/feedback-previews/ for review. Each must fit
 * its screen with room to spare. One class per tablet: the screen size is read once per test process
 * (LayoutProfiles), so run them in separate Gradle runs.
 */
abstract class FeedbackScreensRenderBase(private val device: String) {

    private val out = File("build/feedback-previews").apply { mkdirs() }

    private fun render(name: String, content: @Composable () -> Unit) {
        val bounds = mutableMapOf<String, Rect>()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            Box(Modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Color.White), contentAlignment = Alignment.Center) {
                Box(Modifier.padding(16.dp).onGloballyPositioned { bounds["it"] = it.boundsInRoot() }) { content() }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val root = activity.findViewById<View>(android.R.id.content)
        val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(image))
        val r = bounds.getValue("it")
        val crop = Bitmap.createBitmap(image, r.left.toInt(), r.top.toInt(), r.width.toInt(), r.height.toInt())
        File(out, "$device-$name.png").outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val metrics = activity.resources.displayMetrics
        val heightDp = r.height / metrics.density
        val screenDp = metrics.heightPixels / metrics.density
        controller.pause().stop().destroy()
        assertTrue("$device $name is $heightDp dp on a $screenDp dp screen", heightDp < screenDp * 0.8f)
    }

    @Test
    fun pageBackgroundPicker() {
        render("background-lined-selected") {
            PageBackgroundCard("lined", applyToNew = true, newPageBackground = "lined", onPick = {}, onToggleNewPages = {}, onClose = {})
        }
        render("background-blank-new-pages-off") {
            PageBackgroundCard("blank", applyToNew = false, newPageBackground = "dotted", onPick = {}, onToggleNewPages = {}, onClose = {})
        }
    }

    /** A stretch of memo page as the canvas draws it, with handwriting-like ink on its lines. */
    @Test
    fun memoPages() {
        for (background in listOf("lined", "squared", "dotted")) {
            val page = Bitmap.createBitmap(900, 520, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(page)
            drawScreenPattern(canvas, background, Offset.Zero, 1f)
            val sample = swatchBitmap("blank", 300, 160)
            for (py in 0 until sample.height) for (px in 0 until sample.width) {
                if (sample.getPixel(px, py) == Color.WHITE) sample.setPixel(px, py, Color.TRANSPARENT)
            }
            // The swatch's ink sits 120 px down: put it on the page's lines at 160, 320 and 480
            for (row in 0 until 3) for (col in 0 until 3) {
                canvas.drawBitmap(sample, 40f + col * 280f - row * 60f, 40f + row * 160f, null)
            }
            File(out, "$device-memo-$background.png").outputStream().use { page.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test
    fun myDayCards() {
        render("myday-home-not-added") {
            SettingCard("My Day on your home screen", "Today's events and open tasks on your BOOX home screen. Tick a task right there.") {
                MyDayHomeScreenContent(WidgetLook.TALL, placed = 0, canAsk = false, asked = false, onAdd = {})
            }
        }
        render("myday-home-added") {
            SettingCard("My Day on your home screen", "Today's events and open tasks on your BOOX home screen. Tick a task right there.") {
                MyDayHomeScreenContent(WidgetLook.COMPACT, placed = 1, canAsk = false, asked = false, onAdd = {})
            }
        }
        val sleep = SleepAgendaRenderer(SleepAgendaStyle.forClass(SleepSizeClass.of(1072, 300), 300)).render(
            SleepAgendaRenderer.Input(
                digest = DayDigest(LocalDate.of(2026, 12, 9), emptyList(), emptyList(), streakDays = 0),
                widthPx = 1072, heightPx = 1448, nowMs = System.currentTimeMillis()
            )
        )
        val thumb = Bitmap.createScaledBitmap(sleep, 360, 486, true).asImageBitmap()
        val now = System.currentTimeMillis()
        for ((name, status) in listOf(
            "myday-sleep-confirmed" to SleepScreenPublisher.Status(SleepScreenPublisher.Shown.ON_SLEEP_SCREEN, now, null),
            "myday-sleep-sent" to SleepScreenPublisher.Status(SleepScreenPublisher.Shown.SENT_NOT_CONFIRMED, now, null),
        )) {
            render(name) {
                SettingCard("My Day on your sleep screen", "When you press the power button, the sleep screen shows today's events and tasks. Not when the tablet is turned off. Anyone who picks up the tablet can see it.") {
                    Column { SleepScreenPictureAndStatus(thumb, status, loadingLarge = false, use24Hour = false, onOpenLarge = {}) }
                }
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w439dp-h879dp-300dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FeedbackScreensRenderPalma3Test : FeedbackScreensRenderBase("palma3")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w572dp-h772dp-300dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FeedbackScreensRenderGo6Test : FeedbackScreensRenderBase("go6")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w773dp-h1031dp-385dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FeedbackScreensRenderGo103Test : FeedbackScreensRenderBase("go10.3")

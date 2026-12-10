package com.boox.day.ui.dialogs

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The startup window (StartupPermissionsCard) drawn at each tablet's real size and density, saved to
 * app/build/startup-previews/. It must fit its screen with room to spare. One class per tablet: the
 * screen size is read once per test process (LayoutProfiles), so run them in separate Gradle runs.
 */
abstract class StartupPermissionsRenderBase(private val device: String) {

    private fun render(name: String, allowed: Set<StartupPermission>) {
        var bounds: Rect? = null
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            Box(Modifier.fillMaxWidth().background(Color.White), contentAlignment = Alignment.Center) {
                Box(Modifier.padding(16.dp).onGloballyPositioned { bounds = it.boundsInRoot() }) {
                    StartupPermissionsCard(allowed, onToggle = {}, onNotNow = {}, onDone = {})
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val root = activity.findViewById<View>(android.R.id.content)
        val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(image))
        val r = bounds!!
        val crop = Bitmap.createBitmap(image, r.left.toInt(), r.top.toInt(), r.width.toInt(), r.height.toInt())
        val out = File("build/startup-previews").apply { mkdirs() }
        File(out, "$device-$name.png").outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val metrics = activity.resources.displayMetrics
        val heightDp = r.height / metrics.density
        val screenDp = metrics.heightPixels / metrics.density
        controller.pause().stop().destroy()
        assertTrue("$device $name is $heightDp dp on a $screenDp dp screen", heightDp < screenDp * 0.8f)
    }

    @Test
    fun startupWindow() {
        render("startup-first", emptySet())
        render("startup-files-on", setOf(StartupPermission.FILES))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w439dp-h879dp-300dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StartupPermissionsRenderPalma3Test : StartupPermissionsRenderBase("palma3")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w572dp-h772dp-300dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StartupPermissionsRenderGo6Test : StartupPermissionsRenderBase("go6")

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w773dp-h1031dp-385dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StartupPermissionsRenderGo103Test : StartupPermissionsRenderBase("go10.3")

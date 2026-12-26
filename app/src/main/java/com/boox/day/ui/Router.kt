package com.boox.day.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.boox.day.i18n.uiText
import com.boox.day.R
import com.boox.day.api.OpenRouterClient
import com.boox.day.data.AppRepository
import com.boox.day.data.PageDataManager
import com.boox.day.data.PagePersistenceGate
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.datastore.GlobalAppSettings
import com.boox.day.data.db.DayPageRepository
import com.boox.day.data.db.TaskRepository
import com.boox.day.editor.DrawCanvas
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.boox.day.ui.messages.splashTaglines
import com.boox.day.ui.views.BugReportScreen
import com.boox.day.ui.views.MainScreen
import com.boox.day.ui.views.WelcomeView
import com.boox.day.utils.TaggedLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull


private val logRouter = TaggedLog("Router")
private const val STARTUP_CANVAS_HANDOFF_TIMEOUT_MS = 1800L
/** The longest the splash waits for the canvas's first picture (Nov 2026). */
private const val STARTUP_CANVAS_DRAWN_TIMEOUT_MS = 1000L

/**
 * Main Router for BooxDay
 *
 * Navigation structure:
 * - "main" - Calendar + Drawing canvas (default start)
 * - "welcome" - First-time setup/permissions (if needed)
 * - "settings" - App settings
 * - "bugReport" - Bug reporting
 */
@ExperimentalAnimationApi
@ExperimentalFoundationApi
@ExperimentalComposeUiApi
@Composable
fun Router(preloadStartTab: Boolean) {
    val navController = rememberNavController()
    val context = LocalContext.current

    // Determine start destination based on first-run status only
    // NOTE: hasFilePermission check removed - MANAGE_EXTERNAL_STORAGE is now optional (Boox Notes only)
    // Database is in internal storage (context.filesDir) and doesn't need this permission
    val startDestination = remember {
        if (GlobalAppSettings.current.showWelcome) {
            "welcome"
        } else {
            "main"
        }
    }
    val shouldWaitForCanvasHandoff = remember(startDestination) {
        startDestination == "main"
    }

    // Splash screen state
    var showSplash by remember { mutableStateOf(true) }
    var showSplashBranding by remember { mutableStateOf(true) }
    var shouldComposeNavHost by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        DrawCanvas.prepareStartupSplash()
        // Let the splash paint once before composing the heavy navigation tree underneath it.
        withFrameNanos { }
        // Oct 2026: not before the saved settings are in (MainActivity). On defaults the main screen
        // showed a wrong setup badge and its writers could save defaults over the user's settings
        snapshotFlow { GlobalAppSettings.loaded }.first { it }
        shouldComposeNavHost = true
        com.boox.day.diagnostics.StartReport.mark("Router: settings in, main screen may be built")
    }

    // Select tagline ONCE at Router level (not inside AnimatedVisibility)
    // Shuffled-deck: every quote seen once before any repeats, then reshuffle
    val splashTagline = remember {
        val prefs = context.getSharedPreferences("splash_prefs", android.content.Context.MODE_PRIVATE)
        val key = "shuffled_order"

        // Load remaining shuffled indices, or create a fresh shuffle
        var remaining = prefs.getString(key, null)
            ?.split(",")
            ?.filter { it.isNotBlank() }
            ?.mapNotNull { it.toIntOrNull() }
            ?.filter { it in splashTaglines.indices }
            ?.toMutableList()

        if (remaining.isNullOrEmpty()) {
            remaining = splashTaglines.indices.shuffled().toMutableList()
        }

        val nextIndex = remaining.removeAt(0)
        val tagline = splashTaglines[nextIndex]

        // Save remaining indices (empty string triggers reshuffle next launch)
        prefs.edit().putString(key, remaining.joinToString(",")).apply()
        tagline
    }

    // Pre-load data during splash screen and dismiss as soon as settings + canvas are ready
    // (Decision D3 / L1: no artificial 3s minimum floor; preserves the 1.0.54 black-frame guard).
    LaunchedEffect(Unit) {
        val startTime = System.currentTimeMillis()
        logRouter.i("PERF: Splash pre-loading START")

        // Launch non-blocking preloads in the LaunchedEffect scope so withTimeoutOrNull actually caps
        // splash exit (inside coroutineScope{}, the scope still waited for pagesJob after timeout: M7(3))
        launch(Dispatchers.IO) {
            if (OpenRouterClient.hasApiKey()) {
                logRouter.i("PERF: AI key available at startup")
            } else {
                logRouter.i("PERF: Startup without AI key - using local key prompt flow")
            }
        }
        GlobalAppSettings.clearPreloadedPageIds()
        val pagesJob = launch(Dispatchers.IO) {
            try {
                val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
                val dayPageRepo = DayPageRepository(context)
                val taskRepo = TaskRepository(context)

                val memosPageId = dayPageRepo.getOrCreatePageForDate(today)
                logRouter.i("PERF: Memos page pre-created: $memosPageId")

                val (tasks, _) = taskRepo.getOrCreateTasksForPage(today, 0)
                val tasksPageId = tasks.firstOrNull()?.pageId
                logRouter.i("PERF: Tasks page pre-created: $tasksPageId")

                if (tasksPageId != null) {
                    GlobalAppSettings.setStartupMemo(today, memosPageId)
                    logRouter.i("PERF: Startup memo ready")

                    // Ordinary launches start on today. Let PageView join the same load instead
                    // of waiting until its first composition to read the preferred tab's content.
                    // Restored screens, shortcuts and onboarding must resolve their own target.
                    if (preloadStartTab && shouldWaitForCanvasHandoff && GlobalAppSettings.loaded) {
                        val pageId = when (GlobalAppSettings.current.startTab) {
                            AppSettings.StartTab.Memos -> memosPageId
                            AppSettings.StartTab.Tasks -> tasksPageId
                        }
                        if (!PagePersistenceGate.isDeleting(pageId) && !PageDataManager.isPageLoaded(pageId)) {
                            PageDataManager.requestPageLoad(AppRepository(context.applicationContext), pageId)
                        }
                    }
                }
            } catch (e: Exception) {
                logRouter.e("PERF: Page pre-creation failed: ${e.message}")
            }
        }

        // Wait for critical page preload with a real 2s cap
        withTimeoutOrNull(2000) {
            pagesJob.join()
        }
        // The main screen appears only after the settings load (see shouldComposeNavHost): keep
        // the splash up until then, never a blank screen
        snapshotFlow { GlobalAppSettings.loaded }.first { it }

        logRouter.i("PERF: Splash pre-loading COMPLETE (${System.currentTimeMillis() - startTime}ms)")
        if (com.boox.day.diagnostics.StartReport.on) com.boox.day.diagnostics.StartReport.mark("Router: splash wait over, start screen: $startDestination")
        if (shouldWaitForCanvasHandoff) {
            // A drawing surface shows black until its first picture: the splash stays until the
            // canvas has drawn once (the black Memos flash at launch, Nov 2026). The main screen's
            // first frames come first, behind the splash (on a cold start they take ~2 s), then at
            // most a second more
            withFrameNanos { }
            withFrameNanos { }
            val drawn = DrawCanvas.awaitStartupCanvasDrawn(STARTUP_CANVAS_DRAWN_TIMEOUT_MS)
            logRouter.i("STARTUP_FRAME: canvas drawn before the splash left: $drawn")
            if (com.boox.day.diagnostics.StartReport.on) com.boox.day.diagnostics.StartReport.mark("Router: canvas drawn before the splash left: $drawn")
            // Native drawing can freeze normal UI posting on some BOOX firmware.
            // Remove the cover and let the app submit its UI before permitting raw drawing;
            // otherwise a white cover can remain visible even while the pen works (#1).
            showSplashBranding = false
            showSplash = false
            withFrameNanos { }
            withFrameNanos { }
            logRouter.i("STARTUP_FRAME: splash removed before native drawing activation")
            com.boox.day.diagnostics.StartReport.mark("Router: two frames after the splash left")

            // Retain the existing raw-drawing settle delay and bounded readiness wait.
            DrawCanvas.notifySplashDismissed()
            val canvasReady = DrawCanvas.awaitStartupCanvasReady(STARTUP_CANVAS_HANDOFF_TIMEOUT_MS)
            if (com.boox.day.diagnostics.StartReport.on) com.boox.day.diagnostics.StartReport.mark("Router: pen layer ready: $canvasReady")
            if (!canvasReady) {
                logRouter.w("PERF: Startup canvas handoff timed out after ${STARTUP_CANVAS_HANDOFF_TIMEOUT_MS}ms")
            }
        } else {
            DrawCanvas.notifySplashDismissed()
        }
        DrawCanvas.finishStartupSplashHandoff()
        showSplash = false
        com.boox.day.diagnostics.StartReport.splashRemoved()
    }

    Box(Modifier.fillMaxSize()) {
        if (shouldComposeNavHost) {
            NavHost(
                navController = navController,
                startDestination = startDestination,
                enterTransition = { EnterTransition.None },
                exitTransition = { ExitTransition.None },
                popEnterTransition = { EnterTransition.None },
                popExitTransition = { ExitTransition.None },
            ) {
                // Main screen - Calendar + Drawing Canvas
                composable(route = "main") {
                    MainScreen(navController = navController)
                    androidx.compose.runtime.SideEffect { com.boox.day.diagnostics.StartReport.mainScreenComposed() }
                }

                // Welcome/Setup screen (shown on first run or if permissions needed)
                composable(route = "welcome") {
                    WelcomeView(navController = navController)
                }

                // Bug report screen
                composable(route = "bugReport") {
                    BugReportScreen(navController = navController)
                }
            }
        }

        // Custom splash overlay with icon and "BooxDay" text
        // E-INK FIX: Use instant transition instead of fadeOut() to prevent ghosting artifacts
        AnimatedVisibility(
            visible = showSplash,
            exit = ExitTransition.None
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White),
                contentAlignment = Alignment.Center
            ) {
                if (showSplashBranding) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.offset(y = (-80).dp)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.splash_icon),
                            contentDescription = uiText(R.string.label_booxday_logo),
                            modifier = Modifier.size(248.dp)
                        )
                        Spacer(modifier = Modifier.height(28.dp))
                        Text(
                            text = "BooxDay",
                            fontSize = 42.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.Black,
                            letterSpacing = 1.sp
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = splashTagline,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Normal,
                            color = Color.DarkGray,
                            letterSpacing = 0.5.sp,
                            textAlign = TextAlign.Center
                        )
                    }

                    // Disclaimer at bottom
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .offset(y = (-48).dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = uiText(R.string.planner_an_independent_app_for_boox_devices),
                            fontSize = 14.sp,
                            color = Color.Black,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = uiText(R.string.planner_made_for_boox_lovers_by_boox_lovers),
                            fontSize = 14.sp,
                            color = Color.Black,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}

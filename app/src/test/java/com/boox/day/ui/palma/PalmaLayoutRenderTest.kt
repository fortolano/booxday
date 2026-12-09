package com.boox.day.ui.palma

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Divider
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Gesture
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material.icons.filled.Undo
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boox.day.R
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.CalendarEvent
import com.boox.day.data.db.DueTasksData
import com.boox.day.data.db.Task
import com.boox.day.editor.drawing.TasksRuledLinesSpec
import com.boox.day.editor.drawing.drawTasksRuledLines
import com.boox.day.editor.ui.TaskCardActions
import com.boox.day.editor.ui.TaskCardContent
import com.boox.day.editor.ui.TaskCardData
import com.boox.day.editor.ui.TaskCardList
import com.boox.day.editor.ui.TaskCardScreen
import com.boox.day.editor.ui.TaskCardSubtask
import com.boox.day.editor.ui.TaskTypedTextOverlay
import com.boox.day.editor.ui.TasksControlColumn
import com.boox.day.editor.ui.TasksLinesOverlay
import com.boox.day.editor.ui.hasAnyTaskOverlayContent
import com.boox.day.editor.ui.tasksControlColumnWidth
import com.boox.day.editor.ui.toolbar.PalmaAllTopToolbar
import com.boox.day.ui.FullScreenDateLine
import com.boox.day.ui.FullScreenState
import com.boox.day.ui.calendar.CalendarBadges
import com.boox.day.ui.state.CalendarSourceFilter
import com.boox.day.ui.theme.EInkTheme
import com.boox.day.ui.theme.InkaTheme
import com.boox.day.ui.theme.LayoutProfiles
import com.boox.day.ui.views.EditorTab
import com.boox.day.week.WeekCell
import com.boox.day.week.WeekLayoutSpec
import com.boox.day.week.WeekLine
import com.boox.day.week.WeekMark
import com.boox.day.week.WeekPage
import com.boox.day.week.WeekPageData
import org.junit.Assert.assertEquals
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
import java.time.ZoneId

/**
 * Renders all six BOOX Palma 3 screens at the Palma 3 reference size (440 x 880 dp @ 300 dpi)
 * including an empty day, a crowded day, a six-week month, and a long task card with the keyboard
 * open. PNG outputs are written to app/build/palma-previews/ for visual inspection.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w440dp-h880dp-300dpi", application = Application::class)
class PalmaLayoutRenderTest {

    private val date = "2026-10-15"
    private val zone = ZoneId.systemDefault()

    private fun millis(hour: Int, minute: Int = 0): Long =
        LocalDate.of(2026, 10, 15).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private val sampleEvents = listOf(
        CalendarEvent(id = "e1", providerId = "OUTLOOK", accountId = "acc-o", calendarId = "cal-1", calendarName = "Work", title = "Morning standup", startTime = millis(9, 0), endTime = millis(9, 30), dayId = date, isAllDay = false, location = "Microsoft Teams", isReadOnly = true),
        CalendarEvent(id = "e2", providerId = "GOOGLE", accountId = "acc-g", calendarId = "cal-1", calendarName = "Work", title = "Design sync · Palma 3 layout", startTime = millis(10, 30), endTime = millis(11, 15), dayId = date, isAllDay = false, location = "https://zoom.us/j/12345"),
        CalendarEvent(id = "e3", providerId = "OUTLOOK", accountId = "acc-o", calendarId = "cal-1", calendarName = "Work", title = "Client review call", startTime = millis(13, 0), endTime = millis(14, 0), dayId = date, isAllDay = false, isReadOnly = true),
        CalendarEvent(id = "e4", providerId = "GOOGLE", accountId = "acc-g", calendarId = "cal-1", calendarName = "Personal", title = "Dentist appointment", startTime = millis(15, 30), endTime = millis(16, 15), dayId = date, isAllDay = false),
        CalendarEvent(id = "e5", providerId = "OUTLOOK", accountId = "acc-o", calendarId = "cal-1", calendarName = "Work", title = "Sprint retrospective", startTime = millis(16, 30), endTime = millis(17, 15), dayId = date, isAllDay = false, location = "Teams"),
        CalendarEvent(id = "e6", providerId = "GOOGLE", accountId = "acc-g", calendarId = "cal-1", calendarName = "Personal", title = "Family dinner prep", startTime = millis(18, 0), endTime = millis(19, 0), dayId = date, isAllDay = false)
    )

    private val sampleTasks: List<Task> = run {
        val parent = Task(
            id = "t3", dayDate = date, taskPageIndex = 0, rowIndex = 2, pageId = "p1",
            priority = "B", dueDay = "2026-10-13", typedText = "Send Palma layout notes"
        )
        listOf(
            Task(id = "t1", dayDate = date, taskPageIndex = 0, rowIndex = 0, pageId = "p1", priority = "A", isCompleted = true, typedText = "Review Q4 budget deck"),
            Task(id = "t2", dayDate = date, taskPageIndex = 0, rowIndex = 1, pageId = "p1", priority = "A", dueDay = date, typedText = "Call dentist before 3pm"),
            parent,
            Task(id = "t4", dayDate = date, taskPageIndex = 0, rowIndex = 3, pageId = "p1", parentTaskId = parent.id, typedText = "Check touch target sizes"),
            Task(id = "t5", dayDate = date, taskPageIndex = 0, rowIndex = 4, pageId = "p1", priority = "C", typedText = "Pick up oat milk + coffee"),
            Task(id = "t6", dayDate = date, taskPageIndex = 0, rowIndex = 5, pageId = "p1", typedText = "Prep Friday demo"),
            Task(id = "t7", dayDate = date, taskPageIndex = 0, rowIndex = 6, pageId = "p1"),
            Task(id = "t8", dayDate = date, taskPageIndex = 0, rowIndex = 7, pageId = "p1"),
            Task(id = "t9", dayDate = date, taskPageIndex = 0, rowIndex = 8, pageId = "p1"),
            Task(id = "t10", dayDate = date, taskPageIndex = 0, rowIndex = 9, pageId = "p1")
        )
    }

    private val sampleDue = DueTasksData(
        dueTodayTasks = listOf(sampleTasks[1]),
        overdueTasks = listOf(sampleTasks[2])
    )

    private val badges = CalendarBadges(
        datesWithEvents = setOf("2026-10-11", "2026-10-12", "2026-10-13", "2026-10-14", "2026-10-15", "2026-10-16", "2026-10-17", "2026-08-05", "2026-08-15", "2026-08-31"),
        datesWithBooxNotes = setOf("2026-10-13", "2026-10-15", "2026-08-15")
    )

    private fun renderScreen(name: String, content: @Composable () -> Unit) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            InkaTheme {
                Box(Modifier.fillMaxSize().background(Color.White)) {
                    content()
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val root = activity.findViewById<View>(android.R.id.content)
        assertTrue("Root rendered width > 0 for $name", root.width > 0)
        assertTrue("Root rendered height > 0 for $name", root.height > 0)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        val outDir = File("build/palma-previews").apply { mkdirs() }
        val file = File(outDir, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue("Preview file written: ${file.absolutePath}", file.exists() && file.length() > 1000L)
        controller.pause().stop().destroy()
    }

    @Composable
    private fun SampleToolbar(tab: EditorTab, pageNum: Int = 1, totalPages: Int = 2) {
        PalmaAllTopToolbar(
            currentTab = tab,
            memosPageCount = 2,
            tasksPageCount = totalPages,
            onSelectMemos = {},
            onSelectTasks = {},
            hasPageNav = true,
            pageNumber = pageNum,
            totalPages = totalPages,
            isPageLabelClickable = tab == EditorTab.Memos && totalPages > 1,
            onPreviousPage = {},
            onNextPage = {},
            onPageLabelClick = {},
            currentStrokeSizePx = 5f,
            penTool = { ToolIcon(Icons.Default.Create, "Pen", selected = true) },
            eraserTool = {
                Icon(
                    painter = painterResource(R.drawable.eraser),
                    contentDescription = "Eraser",
                    tint = EInkTheme.Colors.primary,
                    modifier = Modifier.size(22.dp)
                )
            },
            undoButton = { ToolIcon(Icons.Default.Undo, "Undo") },
            redoButton = { ToolIcon(Icons.Default.Redo, "Redo") },
            fifthTool = {
                if (tab == EditorTab.Memos) ToolIcon(Icons.Default.Gesture, "Lasso")
                else ToolIcon(Icons.Default.Add, "Quick add")
            },
            aiTool = { ToolIcon(Icons.Default.AutoAwesome, "AI") },
            notesTool = {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .background(EInkTheme.Colors.primary, androidx.compose.foundation.shape.CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text("B", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            },
            menuButton = { ToolIcon(Icons.Default.Menu, "Menu") }
        )
    }

    @Composable
    private fun ToolIcon(icon: ImageVector, desc: String, selected: Boolean = false) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(if (selected) EInkTheme.Colors.primary else Color.Transparent, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = desc,
                tint = if (selected) Color.White else EInkTheme.Colors.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }

    @Composable
    private fun TasksSheetPreview(tasks: List<Task>, isPalma: Boolean = true) {
        val railWidth = tasksControlColumnWidth(isPalma = isPalma, isNarrow = true)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val heightPx = with(LocalDensity.current) { maxHeight.roundToPx() }
            TasksControlColumn(
                tasks = tasks,
                taskHasContent = { !it.typedText.isNullOrBlank() || it.isCompleted || it.priority.isNotEmpty() || it.dueDay != null },
                onCheckboxToggle = {},
                onCheckboxLongPress = {},
                onPriorityChange = { _, _ -> },
                onDueDateTap = {},
                onChevronTap = {},
                onChevronLongPress = {},
                onLongPressRow = {},
                isPalma = isPalma
            )
            TasksLinesOverlay(
                rowCount = tasks.size,
                modifier = Modifier.fillMaxSize().padding(start = railWidth)
            )
            TaskTypedTextOverlay(
                tasks = tasks,
                rowCount = tasks.size,
                canvasHeightPx = heightPx,
                isPalma = isPalma,
                modifier = Modifier.padding(start = railWidth)
            )
        }
    }

    @Test
    fun renderAllSixPalmaScreens() {
        LayoutProfiles.palmaOverrideForTest = true
        try {
            renderAllSixPalmaScreensInternal()
        } finally {
            LayoutProfiles.palmaOverrideForTest = null
        }
    }

    private fun renderAllSixPalmaScreensInternal() {
        // 1a. Tasks — Split view (crowded day)
        renderScreen("01-palma-tasks-split-crowded") {
            Column(Modifier.fillMaxSize()) {
                PalmaTopBar(
                    year = 2026, month = 9, todayDayOfMonth = 15, attentionCount = 0,
                    onPreviousMonth = {}, onNextMonth = {}, onMonthTitleClick = {},
                    onWeekClick = {}, onTodayClick = {}, onAddEventClick = {}, onSettingsClick = {}
                )
                PalmaWeekStrip(
                    selectedDate = date, today = date, badges = badges,
                    firstDayOfWeek = AppSettings.FirstDayOfWeek.Sunday,
                    onDateSelected = {}, onDayLongPress = {}
                )
                PalmaSlimAgendaSummaryBar(
                    events = sampleEvents,
                    dueTasksData = sampleDue,
                    nowMillis = millis(10, 0),
                    onClick = {}
                )
                SampleToolbar(EditorTab.Tasks)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    TasksSheetPreview(sampleTasks, isPalma = true)
                }
            }
        }

        // 1b. Tasks — Split view (empty day crossing month boundary Oct -> Nov on Row 2)
        renderScreen("01b-palma-tasks-split-empty") {
            val crossDate = "2026-10-28"
            val emptyTasks = (0 until 10).map { r ->
                Task(id = "e$r", dayDate = crossDate, taskPageIndex = 0, rowIndex = r, pageId = "pe")
            }
            Column(Modifier.fillMaxSize()) {
                PalmaTopBar(
                    year = 2026, month = 9, todayDayOfMonth = 28, attentionCount = 2,
                    onPreviousMonth = {}, onNextMonth = {}, onMonthTitleClick = {},
                    onWeekClick = {}, onTodayClick = {}, onAddEventClick = {}, onSettingsClick = {}
                )
                PalmaTwoWeekStrip(
                    selectedDate = crossDate, today = crossDate, badges = CalendarBadges(),
                    firstDayOfWeek = AppSettings.FirstDayOfWeek.Sunday,
                    onDateSelected = {}, onDayLongPress = {}
                )
                PalmaSlimAgendaSummaryBar(
                    events = emptyList(),
                    dueTasksData = DueTasksData.EMPTY,
                    onClick = {}
                )
                SampleToolbar(EditorTab.Tasks, pageNum = 1, totalPages = 1)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    TasksSheetPreview(emptyTasks, isPalma = true)
                }
            }
        }

        // 2. Tasks — Full-screen writing (12 taller rows + Calendar return cue)
        FullScreenState.toggle()
        try {
            val fullTasks = sampleTasks + listOf(
                Task(id = "t11", dayDate = date, taskPageIndex = 0, rowIndex = 10, pageId = "p1", priority = "B", typedText = "Row 11 from Page 2"),
                Task(id = "t12", dayDate = date, taskPageIndex = 0, rowIndex = 11, pageId = "p1")
            )
            renderScreen("02-palma-tasks-fullscreen") {
                Column(Modifier.fillMaxSize()) {
                    FullScreenDateLine(selectedDate = date, isPalma = true)
                    SampleToolbar(EditorTab.Tasks, pageNum = 1, totalPages = 1)
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        TasksSheetPreview(fullTasks, isPalma = true)
                    }
                }
            }
        } finally {
            if (FullScreenState.isOn) FullScreenState.toggle()
        }

        // 3. Memos — Full-width hybrid canvas with Lasso tool and "more below" cue
        FullScreenState.memoHasMoreBelow = true
        try {
            renderScreen("03-palma-memos") {
                Column(Modifier.fillMaxSize()) {
                    PalmaTopBar(
                        year = 2026, month = 9, todayDayOfMonth = 15, attentionCount = 0,
                        onPreviousMonth = {}, onNextMonth = {}, onMonthTitleClick = {},
                        onWeekClick = {}, onTodayClick = {}, onAddEventClick = {}, onSettingsClick = {}
                    )
                    PalmaWeekStrip(
                        selectedDate = date, today = date, badges = badges,
                        firstDayOfWeek = AppSettings.FirstDayOfWeek.Sunday,
                        onDateSelected = {}, onDayLongPress = {}
                    )
                    PalmaSlimAgendaSummaryBar(
                        events = sampleEvents,
                        dueTasksData = sampleDue,
                        nowMillis = millis(10, 0),
                        onClick = {}
                    )
                    SampleToolbar(EditorTab.Memos)
                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .background(Color.White)
                            .padding(16.dp)
                    ) {
                        Text("Full-width Memos canvas (440 dp)", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                        Spacer(Modifier.height(10.dp))
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .border(1.dp, EInkTheme.Colors.lightGray, RoundedCornerShape(4.dp))
                                .padding(12.dp)
                        ) {
                            Text("Typed text box alongside real ink and sketches. No task rail.", fontSize = 14.5.sp, color = Color.Black)
                        }
                    }
                }
            }
        } finally {
            FullScreenState.memoHasMoreBelow = false
        }

        // 4. Month + Agenda (6-week month + longest month header check: September 2026)
        renderScreen("04-palma-month-agenda") {
            PalmaMonthAgendaContent(
                year = 2026,
                month = 8, // September 2026 (longest month label in 52 dp header)
                selectedDate = "2026-09-15",
                today = "2026-09-12",
                badges = badges,
                firstDayOfWeek = AppSettings.FirstDayOfWeek.Sunday,
                sortedEvents = sampleEvents,
                dueTasksData = sampleDue,
                selectedEventsTab = "events",
                onTabSelected = {},
                sourceFilter = CalendarSourceFilter(),
                onToggleSource = { true },
                hasGoogleAccount = true,
                hasOutlookAccount = true,
                hasCalDavAccount = false,
                onPreviousMonth = {},
                onNextMonth = {},
                onDateSelected = {},
                onDayLongPress = {},
                onTodayClick = {},
                onAddEventClick = {},
                onOpenWeek = {},
                onEventClick = {},
                onDueTaskClick = {},
                onWriteMemos = {},
                onWriteTasks = {},
                onClose = {}
            )
        }

        // 5. Task Card — long content with simulated 300 dp keyboard open (Close / Delete / Move reachable!)
        renderScreen("05-palma-task-card-keyboard") {
            val longCard = TaskCardData(
                task = sampleTasks[2].copy(reminderMinuteOfDay = 14 * 60 + 30),
                template = null,
                repeatBlockedReason = null,
                subtasks = listOf(
                    TaskCardSubtask("Measure left rail button width", true),
                    TaskCardSubtask("Test InkSense Plus writing on blank row", false),
                    TaskCardSubtask("Confirm full-screen expand and collapse", false)
                ),
                parentWords = null,
                list = TaskCardList(listOf("l1" to "Work", "l2" to "Personal"), currentId = "l1")
            )
            val actions = TaskCardActions(
                onEditText = {}, onConvertToText = null, onPriorityChange = {}, onSaveDue = {},
                onClearDue = {}, onShowDay = {}, onReminderChange = {}, onSaveRepeat = {},
                onPauseRepeat = null, onStopRepeat = null, onBreakDown = {}, onDelete = {},
                onMove = {}, onDismiss = {}, onListChange = {}
            )
            Column(Modifier.fillMaxSize()) {
                BoxWithConstraints(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    TaskCardContent(
                        data = longCard,
                        titleText = "Send Palma 3 layout notes and verify full-screen handwriting round-trip",
                        recognizedText = null,
                        defaultReminderMinuteOfDay = 9 * 60,
                        screen = TaskCardScreen.Main,
                        onScreen = {},
                        actions = actions,
                        today = LocalDate.of(2026, 10, 15),
                        maxHeight = (maxHeight - 8.dp).coerceAtLeast(220.dp),
                        isPalma = true
                    )
                }
                // Simulated 300 dp soft keyboard band at bottom
                Divider(color = Color.Black, thickness = 1.dp)
                Box(
                    modifier = Modifier.fillMaxWidth().height(300.dp).background(EInkTheme.Colors.offWhite),
                    contentAlignment = Alignment.Center
                ) {
                    Text("[ On-screen keyboard (300 dp) ]", fontSize = 14.sp, color = EInkTheme.Colors.darkGray)
                }
            }
        }

        // 6. Week — Single-column 7-band vertical stack with Overdue pill & overflow
        renderScreen("06-palma-week-single-col") {
            val spec = WeekLayoutSpec.of(440, 880)
            assertTrue(spec.singleColumn)
            val page = WeekPageData(
                rangeLong = "October 12 – 18, 2026",
                rangeShort = "Oct 12 – 18",
                isThisWeek = true,
                cells = listOf(
                    WeekCell("Mon 12", listOf(WeekLine("Sprint kickoff", minute = 570), WeekLine("Tax receipts")), doneCount = 4),
                    WeekCell("Tue 13", listOf(WeekLine("Product review", minute = 660), WeekLine("Notes linked", mark = WeekMark.REPEATS)), doneCount = 3),
                    WeekCell("Wed 14", listOf(WeekLine("1:1 sync", minute = 840), WeekLine("Draft summary")), doneCount = 2),
                    WeekCell(
                        "Thu 15",
                        listOf(
                            WeekLine("Morning standup", minute = 540),
                            WeekLine("Design sync · Palma 3", minute = 630),
                            WeekLine("Call dentist before 3pm", mark = WeekMark.DUE),
                            WeekLine("Client review call", minute = 780),
                            WeekLine("Sprint retrospective", minute = 990)
                        ),
                        isToday = true,
                        isSelected = true,
                        doneCount = 1
                    ),
                    WeekCell("Fri 16", listOf(WeekLine("Demo rehearsal", minute = 600), WeekLine("Ship debug build"))),
                    WeekCell("Sat 17", listOf(WeekLine("Farmers market", allDay = true))),
                    WeekCell("Sun 18", listOf(WeekLine("Plan next week"))),
                    WeekCell("Overdue", listOf(WeekLine("Send Palma notes"), WeekLine("Renew passport")), count = 2)
                )
            )
            WeekPage(page = page, spec = spec)
        }
    }

    /** Owner, 7 Dec 2026: on the Palma 3 every task row shows the priority and card button, an empty row too. */
    @Test
    fun everyTaskRowShowsTheCardButton_alsoAnEmptyRow() {
        val tasks = (0 until 10).map { row ->
            Task(dayDate = date, taskPageIndex = 0, rowIndex = row, pageId = "page", typedText = if (row == 0) "Call the bank" else null)
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            InkaTheme { Box(Modifier.fillMaxSize().background(Color.White)) { TasksSheetPreview(tasks) } }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val root = activity.findViewById<View>(android.R.id.content)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        controller.pause().stop().destroy()

        val pxPerDp = 300f / 160f
        val rowHeight = (bitmap.height - pxPerDp) / tasks.size
        // The button's part of the rail (after the 42 dp checkbox), the middle half of the row (clear of the row lines)
        fun inkWhereTheButtonIs(row: Int): Int {
            var dark = 0
            for (x in (46 * pxPerDp).toInt() until (84 * pxPerDp).toInt()) {
                for (y in (pxPerDp + rowHeight * (row + 0.25f)).toInt() until (pxPerDp + rowHeight * (row + 0.75f)).toInt()) {
                    if (android.graphics.Color.red(bitmap.getPixel(x, y)) < 128) dark++
                }
            }
            return dark
        }
        assertTrue("the row with a task shows the button", inkWhereTheButtonIs(0) > 40)
        for (row in 1 until tasks.size) {
            assertTrue("empty row ${row + 1} shows the button", inkWhereTheButtonIs(row) > 40)
        }
    }

    @Test
    fun tasksSurfaceRuledLinesOverlaySkipAndTwoWeekAnchor() {
        // 1. Ruled lines render inside the canvas bitmap starting at leftInsetPx (leaving left rail white)
        val bmp = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(android.graphics.Color.WHITE)
        val spec = TasksRuledLinesSpec(
            rowCount = 4,
            rowsHeightPx = 200f,
            topOffsetPx = 0f,
            leftInsetPx = 80f,
            lineColorArgb = 0xFF555555.toInt(),
            strokeWidthPx = 2f
        )
        drawTasksRuledLines(canvas, spec)
        assertEquals(android.graphics.Color.WHITE, bmp.getPixel(40, 50))
        assertEquals(0xFF555555.toInt(), bmp.getPixel(200, 50))
        assertEquals(0xFF555555.toInt(), bmp.getPixel(200, 100))
        // The canvas draws the whole pixel rows TaskRuleLines gives, the rows the control column draws
        // too, so a line runs straight from the column into the writing area (owner, 8 Dec 2026)
        assertEquals(listOf(49, 99, 149, 198), com.boox.day.editor.drawing.TaskRuleLines.tops(spec, 200f).toList())
        assertEquals(android.graphics.Color.WHITE, bmp.getPixel(200, 48))
        assertEquals(0xFF555555.toInt(), bmp.getPixel(200, 49))
        assertEquals(android.graphics.Color.WHITE, bmp.getPixel(200, 51))

        // 2. Pure handwritten/blank task pages skip Compose overlay over SurfaceView completely
        val handwrittenOnly = (0 until 10).map { r ->
            Task(id = "h$r", dayDate = date, taskPageIndex = 0, rowIndex = r, pageId = "p1")
        }
        assertTrue(!hasAnyTaskOverlayContent(handwrittenOnly))
        assertTrue(hasAnyTaskOverlayContent(handwrittenOnly.mapIndexed { i, t -> if (i == 2) t.copy(typedText = "Typed") else t }))
        assertTrue(hasAnyTaskOverlayContent(handwrittenOnly.mapIndexed { i, t -> if (i == 0) t.copy(isCompleted = true) else t }))

        // 3. Two-week anchor aligns to user's firstDayOfWeek setting
        val thu = LocalDate.of(2026, 10, 15) // Thursday
        assertEquals(LocalDate.of(2026, 10, 11), palmaWeekStartFor(thu, AppSettings.FirstDayOfWeek.Sunday))
        assertEquals(LocalDate.of(2026, 10, 12), palmaWeekStartFor(thu, AppSettings.FirstDayOfWeek.Monday))
        assertEquals(LocalDate.of(2026, 10, 10), palmaWeekStartFor(thu, AppSettings.FirstDayOfWeek.Saturday))

        // 4. Palma Speed-mode contrast tokens are active on Palma profile
        LayoutProfiles.palmaOverrideForTest = true
        try {
            assertEquals(Color(0xFF1A1A1A), EInkTheme.Colors.darkGray)
            assertEquals(Color(0xFF3D3D3D), EInkTheme.Colors.gray)
            assertEquals(1.dp, EInkTheme.TasksTab.rowDividerThickness)
        } finally {
            LayoutProfiles.palmaOverrideForTest = null
        }
    }
}

/**
 * Closest layout regression check: BOOX Go 6 (572 x 772 dp @ 300 dpi) keeps its existing 116 dp
 * compact rail and 2-column Week layout, untouched by Palma changes.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w572dp-h772dp-300dpi", application = Application::class)
class Go6LayoutRegressionTest {

    @Test
    fun go6KeepsExistingCompactRailAndTwoColumnWeek() {
        LayoutProfiles.palmaOverrideForTest = false
        try {
            assertEquals(116.dp, tasksControlColumnWidth(isPalma = false, isNarrow = true))
            // Go 6 keeps its existing palette & divider thickness (Palma Speed-mode tokens do not leak)
            assertEquals(Color(0xFF3A3A3A), EInkTheme.Colors.darkGray)
            assertEquals(Color(0xFF6A6A6A), EInkTheme.Colors.gray)
            assertEquals(0.5.dp, EInkTheme.TasksTab.rowDividerThickness)
            val spec = WeekLayoutSpec.of(572, 772)
            assertTrue(!spec.singleColumn)
            assertTrue(spec.compact)
            assertTrue(spec.linesPerDay >= 5)

            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
            val activity = controller.get()
            activity.setContent {
                InkaTheme {
                    val page = WeekPageData(
                        rangeLong = "October 12 – 18, 2026",
                        rangeShort = "Oct 12 – 18",
                        isThisWeek = true,
                        cells = (12..18).map { d -> WeekCell("Oct $d", listOf(WeekLine("Event $d", minute = 600))) } +
                            listOf(WeekCell("Overdue", listOf(WeekLine("Overdue item")), count = 1))
                    )
                    WeekPage(page = page, spec = spec)
                }
            }
            shadowOf(Looper.getMainLooper()).idle()
            val root = activity.findViewById<View>(android.R.id.content)
            val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bitmap))
            val outDir = File("build/palma-previews").apply { mkdirs() }
            val file = File(outDir, "07-go6-regression-week.png")
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            assertTrue(file.exists() && file.length() > 1000L)
            controller.pause().stop().destroy()
        } finally {
            LayoutProfiles.palmaOverrideForTest = null
        }
    }
}

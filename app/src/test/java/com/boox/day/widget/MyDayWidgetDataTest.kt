package com.boox.day.widget

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.datastore.AppSettings
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.LocalEvent
import com.boox.day.data.db.Page
import com.boox.day.data.db.Task
import com.boox.day.notifications.NotificationNavigation
import com.boox.day.today.DigestEvent
import com.boox.day.today.DigestTask
import com.boox.day.ui.MainScreenRequest
import com.boox.day.ui.MainScreenRequests
import com.boox.day.ui.TaskFocusRequests
import com.boox.day.week.WeekUi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Focused tests for BooxDay's Interactive Daily Planner home-screen widget:
 * - empty day editorial header & fallback state
 * - all-day event pill (never buried in "+more"), multi-event timeline phases (PAST / NOW / UPCOMING), and B note badge
 * - inverted priority badges, numbered unread handwritten tasks, and 4-row cap
 * - Room load ignoring blank placeholder rows + live task check-off via MyDayWidget.completeTask
 * - quick-action routing (+ Event, Memos, Tasks, task focus, Open Today after midnight)
 * - binding Compact, Tall (half-screen), and Wide two-column RemoteViews
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MyDayWidgetDataTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var db: AppDatabase
    private val zone = ZoneId.of("America/Denver")
    private val day = LocalDate.of(2026, 12, 4)

    @Before
    fun setUp() {
        db = AppDatabase.getDatabase(context)
        WeekUi.close()
        TaskFocusRequests.consume()
    }

    @After
    fun tearDown() {
        WeekUi.close()
        TaskFocusRequests.consume()
        AppDatabase.closeDatabase()
    }

    private fun strings() = MyDayWidgetStrings.from(context)

    private fun ms(hour: Int, minute: Int = 0): Long =
        day.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun emptyDayShowsEditorialDateAndNothingPlanned() {
        val snap = MyDayWidgetData.buildSnapshot(
            date = day,
            events = emptyList(),
            tasks = emptyList(),
            nowMs = ms(10, 0),
            timeFormat = AppSettings.TimeFormat.TwelveHour,
            dateFormat = AppSettings.DateFormat.MDY,
            zone = zone,
            locale = Locale.US,
            strings = strings(),
        )
        assertTrue(snap.isEmptyDay)
        assertEquals("4", snap.dayNumber)
        assertEquals("Friday", snap.weekdayLabel)
        assertEquals("December 2026", snap.monthYearLabel)
        assertEquals("Fri, Dec 4", snap.shortDateLabel)
        assertEquals("Nothing planned today", snap.scheduleEmptyLabel)
        assertNull(snap.allDayPillLabel)
        assertTrue(snap.events.isEmpty())
        assertEquals("No tasks", snap.taskCountBadge)
        assertTrue(snap.tasks.isEmpty())
        assertNull(snap.nextTransitionAtMs)

        assertNotNull(MyDayWidget.bindCompact(context, snap))
        assertNotNull(MyDayWidget.bindTall(context, snap))
        assertNotNull(MyDayWidget.bindWide(context, snap))
    }

    @Test
    fun buildsAllDayPillTimelinePhasesNoteBadgeAndNumberedHandwrittenTasks() {
        val events = listOf(
            DigestEvent("a", "Conference prep", ms(0), null, allDay = true),
            DigestEvent("past", "Morning standup", ms(9, 0), ms(9, 30), allDay = false),
            DigestEvent("now", "Weekly planning", ms(13, 30), ms(14, 30), allDay = false, booxNoteTitles = listOf("Planning notes")),
            DigestEvent("next", "Dentist", ms(15, 30), ms(16, 30), allDay = false),
        )
        val tasks = listOf(
            DigestTask("t1", "Prepare Sunday lesson", completed = false, priority = "A"),
            DigestTask("t2", null, completed = false),
            DigestTask("t3", null, completed = false),
            DigestTask("t4", "Call dentist", completed = false),
            DigestTask("t5", "Book flight", completed = false),
            DigestTask("t6", "Done task", completed = true),
            DigestTask("t7", "Subtask ignored", completed = false, isSubtask = true),
        )
        val snap = MyDayWidgetData.buildSnapshot(
            date = day,
            events = events,
            tasks = tasks,
            nowMs = ms(14, 0),
            timeFormat = AppSettings.TimeFormat.TwentyFourHour,
            dateFormat = AppSettings.DateFormat.DMY,
            zone = zone,
            locale = Locale.US,
            strings = strings(),
        )
        assertFalse(snap.isEmptyDay)
        assertEquals("Fri, 4 Dec", snap.shortDateLabel)
        assertEquals("All day · Conference prep", snap.allDayPillLabel)
        assertEquals("4 events", snap.eventsSummaryLabel)
        assertEquals(3, snap.events.size)

        assertEquals(WidgetEventPhase.PAST, snap.events[0].phase)
        assertEquals("09:00", snap.events[0].timeLabel)
        assertEquals(WidgetEventPhase.NOW, snap.events[1].phase)
        assertEquals("13:30", snap.events[1].timeLabel)
        assertTrue(snap.events[1].hasLinkedNote)
        assertEquals(WidgetEventPhase.UPCOMING, snap.events[2].phase)
        assertEquals("15:30", snap.events[2].timeLabel)
        assertEquals(ms(14, 30), snap.nextTransitionAtMs)

        assertEquals(5, snap.unfinishedTaskCount)
        assertEquals(6, snap.totalTaskCount)
        assertEquals("5 tasks left", snap.taskCountBadge)
        assertEquals(4, snap.tasks.size)
        assertEquals("A", snap.tasks[0].priority)
        assertEquals("Prepare Sunday lesson", snap.tasks[0].title)
        assertEquals("Handwritten task (line 1)", snap.tasks[1].title)
        assertTrue(snap.tasks[1].isHandwritten)
        assertEquals("Handwritten task (line 2)", snap.tasks[2].title)
        assertEquals("+1 more task", snap.tasksFooterLabel)

        assertNotNull(MyDayWidget.bindCompact(context, snap))
        assertNotNull(MyDayWidget.bindTall(context, snap))
        assertNotNull(MyDayWidget.bindWide(context, snap))
    }

    @Test
    fun roomLoadIgnoresBlankSlotsAndCompleteTaskChecksOffDirectly() = runBlocking {
        val dayStr = day.toString()
        val page = Page().also { db.pageDao().create(it) }
        val pageId = page.id
        for (i in 0 until 10) {
            db.taskDao().insert(
                Task(
                    id = "slot-$i",
                    dayDate = dayStr,
                    pageId = pageId,
                    taskPageIndex = 0,
                    rowIndex = i,
                    typedText = when (i) {
                        0 -> "Review agenda"
                        1 -> "Already finished"
                        else -> null
                    },
                    isCompleted = (i == 1),
                )
            )
        }
        db.localEventDao().insert(
            LocalEvent(
                id = "ev1",
                title = "Afternoon check-in",
                dayId = dayStr,
                endDayId = dayStr,
                startTime = ms(15, 0),
                endTime = ms(16, 0),
            )
        )

        val before = MyDayWidgetData.load(
            context = context,
            today = day,
            nowMs = ms(12, 0),
            zone = zone,
            locale = Locale.US,
        )
        assertEquals(1, before.unfinishedTaskCount)
        assertEquals(2, before.totalTaskCount)
        assertEquals("slot-0", before.tasks.first().id)
        assertEquals("Afternoon check-in", before.events.first().title)

        // Direct home-screen checkbox completion marks slot-0 done in Room
        val completed = MyDayWidget.setTaskDone(context, "slot-0", true, before.tasks.first().revision!!)
        assertTrue(completed)
        assertTrue(db.taskDao().getById("slot-0")!!.isCompleted)

        val after = MyDayWidgetData.load(
            context = context,
            today = day,
            nowMs = ms(12, 0),
            zone = zone,
            locale = Locale.US,
        )
        assertEquals(0, after.unfinishedTaskCount)
        assertEquals("All done", after.taskCountBadge)
        assertEquals("All tasks done for today", after.tasksFooterLabel)

        // 9 Dec 2026: the ticked task stays on the widget, struck through, and a second tap unticks it
        assertTrue(after.tasks.single { it.id == "slot-0" }.done)
        assertTrue(MyDayWidget.setTaskDone(context, "slot-0", false))
        assertFalse(db.taskDao().getById("slot-0")!!.isCompleted)

        // A stale widget still shows the first task in this same row.
        val oldRevision = before.tasks.first().revision!!
        db.taskDao().setTypedText("slot-0", "Different task", java.util.Date(ms(17, 0)))
        assertFalse(MyDayWidget.setTaskDone(context, "slot-0", true, oldRevision))
        assertFalse(db.taskDao().getById("slot-0")!!.isCompleted)
    }

    @Test
    fun widgetActionIntentsRouteToAddEventMemosTasksAndFocusTask() = runBlocking {
        val nextDay = LocalDate.of(2026, 12, 5)
        WeekUi.open("2026-12-03")

        // + Event opens Today + NewEvent dialog
        assertTrue(NotificationNavigation.handleIntent(Intent(MyDayWidget.ACTION_NEW_EVENT)) { nextDay })
        assertFalse(WeekUi.isOpen)
        assertEquals(MainScreenRequest.ShowDay("2026-12-05"), MainScreenRequests.next())
        assertEquals(MainScreenRequest.NewEvent("2026-12-05"), MainScreenRequests.next())

        // Memos opens Today on Memos tab
        assertTrue(NotificationNavigation.handleIntent(Intent(MyDayWidget.ACTION_OPEN_MEMOS)) { nextDay })
        assertEquals(
            MainScreenRequest.ShowDay("2026-12-05", AppSettings.StartTab.Memos),
            MainScreenRequests.next(),
        )

        // Tasks opens Today on Tasks tab
        assertTrue(NotificationNavigation.handleIntent(Intent(MyDayWidget.ACTION_OPEN_TASKS)) { nextDay })
        assertEquals(
            MainScreenRequest.ShowDay("2026-12-05", AppSettings.StartTab.Tasks),
            MainScreenRequests.next(),
        )

        // Tapping a specific task title focuses that task on Today's Tasks tab
        val focusIntent = Intent(MyDayWidget.ACTION_OPEN_TASKS).putExtra(MyDayWidget.EXTRA_TASK_ID, "slot-0")
        assertTrue(NotificationNavigation.handleIntent(focusIntent) { nextDay })
        val focusReq = TaskFocusRequests.pending.value
        assertNotNull(focusReq)
        assertEquals("slot-0", focusReq?.taskId)
        assertEquals("2026-12-05", focusReq?.dayDate)
    }

    /** Owner's choice (7 Dec 2026): each tablet offers only the widgets that fit its screen. */
    @Test
    fun widgetPickerOffersOnlyWhatFitsTheScreen() {
        assertEquals(setOf(WidgetLook.COMPACT), MyDayWidget.offeredLooks(6.13)) // Palma 3, Go 6
        assertEquals(setOf(WidgetLook.COMPACT), MyDayWidget.offeredLooks(7.0)) // Go 7
        assertEquals(setOf(WidgetLook.COMPACT, WidgetLook.TALL), MyDayWidget.offeredLooks(8.2)) // Note Mini C
        assertEquals(WidgetLook.entries.toSet(), MyDayWidget.offeredLooks(10.3)) // Go 10.3, Note Air 6C
    }
}

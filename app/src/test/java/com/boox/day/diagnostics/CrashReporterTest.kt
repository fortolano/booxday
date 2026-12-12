package com.boox.day.diagnostics

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The crash report kept for the next start (diagnostics/, Oct 2026): written by the uncaught
 * exception handler, handed on to the previous handler, read back once and cleared; and the
 * GitHub issue built from it stays short enough for a link.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CrashReporterTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val handlerBefore = Thread.getDefaultUncaughtExceptionHandler()

    @Before
    fun setUp() {
        CrashReporter.clear(context)
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(handlerBefore)
        CrashReporter.clear(context)
    }

    @Test
    fun aCrashIsSavedAndHandedOnToThePreviousHandler() {
        var handedOn: Throwable? = null
        Thread.setDefaultUncaughtExceptionHandler { _, e -> handedOn = e }
        CrashReporter.install(context)

        val error = IllegalStateException("page missing")
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), error)

        assertSame(error, handedOn)
        val report = CrashReporter.pending(context)
        assertNotNull(report)
        assertTrue(report!!.text, report.text.startsWith("BooxDay stopped unexpectedly."))
        assertTrue(report.text.contains("Exception: java.lang.IllegalStateException"))
        assertFalse(report.text.contains("page missing"))
        assertTrue(report.text.contains("Stack trace:"))
        assertTrue(report.text.contains("Pen: not started")) // no canvas in this test
        assertTrue(report.crashedAtMs > 0)

        CrashReporter.clear(context)
        assertNull(CrashReporter.pending(context))
    }

    @Test
    fun reportNamesFirmwareAndPenNearTheTopAndMasksEmails() {
        val text = CrashReporter.buildReport(
            "main",
            IllegalStateException("no calendar for jane.doe@example.com"),
            listOf("10-26 10:13:10.807 I GoogleCalendarProvider: Google sign-in successful: jane.doe@example.com"),
            0L,
            penBackend = "Android pen / EPD"
        )

        assertTrue(text.contains("\nFirmware: "))
        assertTrue(text.contains("\nPen: Android pen / EPD\n"))
        assertTrue(text.indexOf("Pen: ") < text.indexOf("Stack trace:"))
        assertFalse(text.contains("jane.doe@example.com"))
        assertFalse(text.contains("example.com"))
        assertTrue(text.contains("I GoogleCalendarProvider"))
        // The shortened GitHub issue keeps the pen line
        assertTrue(CrashReportGate.issueBody(text + "x".repeat(20_000)).contains("Pen: Android pen / EPD"))
    }

    @Test
    fun oldReportsAndStartupWarningsLoseAddressesAndPaths() {
        val other = "com.boox.day.editor.PageView@5f3a2b, 10 @ 3pm, user@host"
        assertEquals(other, CrashReporter.redactIdentifiers(other))
        assertEquals("[email] and [email]", CrashReporter.redactIdentifiers("a…@b.co and x.y+z@mail.example.org"))
        assertEquals("Open [address]", CrashReporter.redactIdentifiers("Open content://example.test/Clients/Case7.zip"))
        assertEquals("Open [address]", CrashReporter.redactIdentifiers("Open /storage/emulated/0/Clients/Case7.zip"))
    }

    @Test
    fun reportAndIssueKeepCallSitesAndLogTagsButNoAccountOrDocumentData() {
        val uri = "content://example.test/Clients/Case7.zip"
        val email = "alex@example.test"
        val encoded = java.net.URLEncoder.encode("https://example.test/?account=$email", "UTF-8")
        val text = CrashReporter.buildReport(
            "main", RuntimeException(uri, IllegalArgumentException(encoded)),
            listOf("12-11 09:05:21.244  357  501 W Backup: $email", encoded), 0L
        )
        assertTrue(text.contains("Thread: main"))
        assertTrue(text.indexOf("Stack trace:") < text.indexOf("Recent app log (2 lines):"))
        assertTrue(text.contains("Caused by: java.lang.IllegalArgumentException"))
        assertTrue(text.contains("CrashReporterTest"))
        assertTrue(text.trimEnd().endsWith("W Backup"))
        val body = CrashReportGate.issueBody(text)
        val decoded = java.net.URLDecoder.decode(java.net.URLEncoder.encode(body, "UTF-8"), "UTF-8")
        for (value in listOf("example.test", "Clients", "Case7", "alex", "%3A", "account=")) {
            assertFalse(text.contains(value))
            assertFalse(decoded.contains(value))
        }
    }

    @Test
    fun githubIssueNamesTheExceptionAndCutsALongReport() {
        val short = CrashReporter.buildReport("main", IllegalArgumentException("bad row"), emptyList(), 0L)
        assertEquals("Crash: IllegalArgumentException", CrashReportGate.issueTitle(short))
        assertTrue(CrashReportGate.issueBody(short).contains("IllegalArgumentException"))

        val long = short + "x".repeat(20_000)
        val body = CrashReportGate.issueBody(long)
        assertTrue(body.length < 4_500)
        assertTrue(body.contains("full report is on your clipboard"))
    }
}

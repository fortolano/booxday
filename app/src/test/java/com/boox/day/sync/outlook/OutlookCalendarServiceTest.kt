package com.boox.day.sync.outlook

import android.content.ContextWrapper
import com.boox.day.sync.NewEventData
import com.boox.day.sync.UpdateEventData
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutlookCalendarServiceTest {

    @Test
    fun `outlook create includes attendees when provided`() {
        val service = newService()
        val data = NewEventData(
            calendarId = "cal-1",
            title = "Test",
            date = "2024-01-10",
            startTimeHour = 10,
            startTimeMinute = 0,
            endTimeHour = 11,
            endTimeMinute = 0,
            attendees = "a@b.com, c@d.com"
        )

        val json = invokePrivate(service, "buildEventJson", data)
        val obj = JsonParser.parseString(json).asJsonObject
        assertTrue(obj.has("attendees"))
        val attendees = obj.getAsJsonArray("attendees")
        assertEquals(2, attendees.size())
        assertEquals(
            "a@b.com",
            attendees[0].asJsonObject.getAsJsonObject("emailAddress").get("address").asString
        )
    }

    @Test
    fun `outlook update includes attendees when provided`() {
        val service = newService()
        val data = UpdateEventData(
            eventId = "evt-1",
            calendarId = "cal-1",
            title = "Test",
            date = "2024-01-10",
            startTimeHour = 10,
            startTimeMinute = 0,
            endTimeHour = 11,
            endTimeMinute = 0,
            attendees = "a@b.com, c@d.com"
        )

        val json = invokePrivate(service, "buildUpdateEventJson", data)
        val obj = JsonParser.parseString(json).asJsonObject
        assertTrue(obj.has("attendees"))
        val attendees = obj.getAsJsonArray("attendees")
        assertEquals(2, attendees.size())
        assertEquals(
            "c@d.com",
            attendees[1].asJsonObject.getAsJsonObject("emailAddress").get("address").asString
        )
    }

    // Audit BD-13 (Dec 2026): an all-day event went out as midnight to 1:00 with the all-day mark
    @Test
    fun `outlook all-day event runs from midnight to the next midnight`() {
        val service = newService()
        val create = NewEventData(
            calendarId = "cal-1", title = "Holiday", date = "2026-03-08",
            startTimeHour = 0, startTimeMinute = 0, isAllDay = true, clientId = "local-1"
        )
        val update = UpdateEventData(
            eventId = "evt-1", calendarId = "cal-1", title = "Holiday", date = "2026-03-08",
            startTimeHour = 9, startTimeMinute = 30, endTimeHour = 10, endTimeMinute = 0, isAllDay = true
        )

        for (json in listOf(invokePrivate(service, "buildEventJson", create), invokePrivate(service, "buildUpdateEventJson", update))) {
            val obj = JsonParser.parseString(json).asJsonObject
            assertTrue(obj.get("isAllDay").asBoolean)
            assertEquals("2026-03-08T00:00:00", obj.getAsJsonObject("start").get("dateTime").asString)
            assertEquals("2026-03-09T00:00:00", obj.getAsJsonObject("end").get("dateTime").asString)
            assertEquals(obj.getAsJsonObject("start").get("timeZone").asString, obj.getAsJsonObject("end").get("timeZone").asString)
        }
        // A title edit of an all-day event over three days keeps its three days
        val threeDays = JsonParser.parseString(
            invokePrivate(service, "buildUpdateEventJson", update.copy(endDate = "2026-03-10"))
        ).asJsonObject
        assertEquals("2026-03-11T00:00:00", threeDays.getAsJsonObject("end").get("dateTime").asString)
        // Audit BD-10: every try of one create carries the same id, so Outlook makes it once
        val created = JsonParser.parseString(invokePrivate(service, "buildEventJson", create)).asJsonObject
        assertEquals("local-1", created.get("transactionId").asString)
    }

    @Test
    fun `parseGraphDateTime returns null instead of now on invalid timestamp or unknown zone`() {
        val service = newService()
        assertEquals(null, service.parseGraphDateTime("not-a-timestamp", "UTC"))
        assertEquals(null, service.parseGraphDateTime("2026-11-24T10:00:00", "Mars/Olympus_Mons"))
        val ok = service.parseGraphDateTime("2026-11-24T10:00:00.0000000", "UTC")
        assertTrue("valid UTC timestamp parses cleanly", ok != null && ok > 0L)
    }

    private fun invokePrivate(service: OutlookCalendarService, methodName: String, arg: Any): String {
        val method = OutlookCalendarService::class.java.getDeclaredMethod(methodName, arg::class.java)
        method.isAccessible = true
        return method.invoke(service, arg) as String
    }

    private fun newService(): OutlookCalendarService {
        return OutlookCalendarService(OutlookAuthManager(ContextWrapper(null)))
    }
}

package com.boox.day.sync

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.boox.day.data.db.AppDatabase
import com.boox.day.data.db.CalendarEventRepository
import com.boox.day.data.db.ConnectedAccountEntity
import com.boox.day.data.model.AccountType
import com.boox.day.data.model.ProviderId
import com.boox.day.sync.outlook.OutlookAuthManager
import com.boox.day.sync.outlook.OutlookCalendarService
import com.boox.day.sync.provider.GoogleCalendarProvider
import com.boox.day.sync.provider.OutlookCalendarProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OutlookWorkerInitTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun syncAccountInitializesMsalBeforeValidityCheck() = runBlocking {
        var initialized = false
        var initCalls = 0
        val accountId = "outlook-acc-1"

        context.getSharedPreferences("outlook_accounts", Context.MODE_PRIVATE)
            .edit()
            .putString("msal_id_$accountId", "msal-1")
            .commit()

        db.connectedAccountDao().upsert(
            ConnectedAccountEntity(
                id = accountId,
                providerId = ProviderId.OUTLOOK.key,
                accountType = AccountType.OUTLOOK_PERSONAL.key,
                email = "me@outlook.com",
                displayName = "Me",
                isActive = true,
                lastSyncAt = null,
                createdAt = 1L
            )
        )

        val outlookAuth = OutlookAuthManager(context)
        val outlookProvider = OutlookCalendarProvider(
            context = context,
            authManager = outlookAuth,
            calendarService = OutlookCalendarService(outlookAuth),
            accountDao = db.connectedAccountDao(),
            isAuthReady = { initialized },
            initializeAuth = {
                initCalls++
                initialized = true
                Result.success(Unit)
            },
            fetchToken = { Result.success("fake-token") }
        )
        val eventRepo = CalendarEventRepository(context)
        val googleAuth = GoogleAuthManager(context)
        val googleProvider = GoogleCalendarProvider(
            context,
            googleAuth,
            CalendarSyncManager(context, googleAuth, eventRepo),
            db.connectedAccountDao(),
            eventRepo
        )
        val manager = MultiAccountSyncManager(
            context = context,
            googleProvider = googleProvider,
            outlookProvider = outlookProvider,
            accountDao = db.connectedAccountDao(),
            selectionDao = db.calendarSelectionDao(),
            eventRepository = eventRepo
        )

        assertFalse("Before sync, fresh OutlookAuthManager is not initialized", outlookProvider.isAccountValid(accountId))

        val result = manager.syncAccount(accountId, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31))

        assertEquals("prepareForSync must initialize MSAL once", 1, initCalls)
        assertTrue("After prepareForSync, account must be valid", outlookProvider.isAccountValid(accountId))
        assertTrue("Expected non-NotSignedIn result after MSAL init, got $result", result !is SyncResult.NotSignedIn)
    }
}

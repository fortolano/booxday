package com.boox.day.sync

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.http.LowLevelHttpResponse
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GoogleDriveCredentialTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun addingSecondCalendarAccountPreservesDriveBackupBinding() {
        val prefs = context.getSharedPreferences("drive_cred_test_1", Context.MODE_PRIVATE)
        prefs.edit().clear()
            .putString("selected_account", "primary@gmail.com")
            .also { BackupPrefs.putDestination(it, BackupCloud.GOOGLE_DRIVE) }
            .commit()

        // User adds a second Google Calendar account; GoogleSignIn.signOut() clears lastSignedInAccount
        GoogleAuthManager.recordSelectedAccount(prefs, "work@company.com")

        assertEquals("primary@gmail.com", prefs.getString(GoogleAuthManager.KEY_DRIVE_BACKUP_ACCOUNT, null))
        assertEquals(
            "primary@gmail.com",
            GoogleAuthManager.resolveDriveBackupEmail(prefs, lastSignedInEmail = "work@company.com")
        )
        assertEquals(
            "primary@gmail.com",
            GoogleAuthManager.resolveDriveBackupEmail(prefs, lastSignedInEmail = null)
        )
    }

    @Test
    fun driveCredentialForAccountTargetsExactEmailWithDriveFileScope() {
        val auth = GoogleAuthManager(context)
        val credential = auth.getDriveCredentialForAccount("backup-owner@gmail.com")

        assertEquals("backup-owner@gmail.com", credential.selectedAccount?.name)
        assertEquals("com.google", credential.selectedAccount?.type)
        assertTrue(credential.scope.contains(DriveScopes.DRIVE_FILE))
    }

    @Test
    fun listAllFilesFollowsNextPageTokenAcrossMultiplePages() {
        val seenUrls = mutableListOf<String>()
        val drive = Drive.Builder(
            object : MockHttpTransport() {
                override fun buildRequest(method: String, url: String): LowLevelHttpRequest =
                    object : MockLowLevelHttpRequest(url) {
                        override fun execute(): LowLevelHttpResponse {
                            seenUrls += url
                            val body = if ("pageToken=tok-2" in url) {
                                """{"files":[{"id":"f3","name":"b3.zip"}]}"""
                            } else {
                                """{"nextPageToken":"tok-2","files":[{"id":"f1","name":"b1.zip"},{"id":"f2","name":"b2.zip"}]}"""
                            }
                            return MockLowLevelHttpResponse()
                                .setStatusCode(200)
                                .setContentType("application/json; charset=UTF-8")
                                .setContent(body)
                        }
                    }
            },
            GsonFactory.getDefaultInstance(),
            null
        ).setApplicationName("BooxDay test").build()

        val files = DriveBackupService.listAllFiles(drive, "'folder' in parents", "files(id, name)", pageSize = 2)

        assertEquals(listOf("f1", "f2", "f3"), files.map { it.id })
        assertEquals(2, seenUrls.size)
        assertTrue(seenUrls.first().contains("nextPageToken"))
    }
}

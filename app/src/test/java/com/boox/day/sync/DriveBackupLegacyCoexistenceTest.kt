package com.boox.day.sync

import com.boox.day.devicesync.transport.DriveFolderRoles
import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.http.LowLevelHttpResponse
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.api.services.drive.Drive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

/**
 * Verifies Owner Decision D1 backward compatibility on Google Drive:
 * - New backups go into `My Drive/BooxDay/Backup/` (`appProperties.booxdayRole = "backup"`).
 * - Listing backups dual-reads BOTH `BooxDay/Backup/` AND legacy `"BooxDay Backups"`, sorted newest first,
 *   while completely ignoring `BooxDay/Sync/`.
 */
class DriveBackupLegacyCoexistenceTest {

    @Test
    fun listBackups_dualReadsNewBooxDayBackupAndLegacyBooxDayBackups_ignoringSync() {
        val drive = Drive.Builder(
            object : MockHttpTransport() {
                override fun buildRequest(method: String, url: String): LowLevelHttpRequest =
                    object : MockLowLevelHttpRequest(url) {
                        override fun execute(): LowLevelHttpResponse {
                            val q = url.substringAfter("q=", "").substringBefore("&")
                                .let { URLDecoder.decode(it, "UTF-8") }
                            val body = when {
                                q.contains("value='backup'") ->
                                    """{"files":[{"id":"new-backup-folder","name":"Backup","createdTime":"2026-12-05T08:00:00.000Z"}]}"""
                                q.contains("name='BooxDay Backups'") ->
                                    """{"files":[{"id":"legacy-backup-folder","name":"BooxDay Backups"}]}"""
                                q.contains("'new-backup-folder' in parents") ->
                                    """{"files":[{"id":"b-new","name":"booxday_2026-12-05.zip","createdTime":"2026-12-05T12:00:00.000Z","size":"4096"}]}"""
                                q.contains("'legacy-backup-folder' in parents") ->
                                    """{"files":[{"id":"b-old","name":"booxday_2026-10-15.json","createdTime":"2026-10-15T09:00:00.000Z","size":"2048"}]}"""
                                else -> """{"files":[]}"""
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
        ).setApplicationName("BooxDayTest").build()

        var savedId: String? = null
        val result = DriveBackupService.listBackupsFromDrive(drive, storedFolderId = null) { savedId = it }

        assertTrue(result is DriveBackupService.ListResult.Success)
        val backups = (result as DriveBackupService.ListResult.Success).backups
        assertEquals(listOf("b-new", "b-old"), backups.map { it.fileId })
        assertEquals(listOf("booxday_2026-12-05.zip", "booxday_2026-10-15.json"), backups.map { it.fileName })
        assertEquals("new-backup-folder", savedId)
    }

    @Test
    fun legacyStoredFolderId_upgradesNewWritesToBooxDayBackup_withoutDeletingLegacyFolder() {
        val created = mutableListOf<String>()
        val drive = Drive.Builder(
            object : MockHttpTransport() {
                override fun buildRequest(method: String, url: String): LowLevelHttpRequest =
                    object : MockLowLevelHttpRequest(url) {
                        override fun execute(): LowLevelHttpResponse {
                            val path = url.substringAfter("/drive/v3/files").substringBefore('?')
                            return when {
                                method == "GET" && path == "/legacy-folder-id" ->
                                    MockLowLevelHttpResponse().setStatusCode(200)
                                        .setContentType("application/json")
                                        .setContent("""{"id":"legacy-folder-id","name":"${DriveFolderRoles.LEGACY_BACKUP_NAME}","trashed":false}""")
                                method == "GET" && path.isEmpty() ->
                                    MockLowLevelHttpResponse().setStatusCode(200)
                                        .setContentType("application/json")
                                        .setContent("""{"files":[]}""")
                                method == "POST" -> {
                                    val body = contentAsString
                                    created += body
                                    val id = if (body.contains("\"root\"")) "root-id" else "new-backup-id"
                                    MockLowLevelHttpResponse().setStatusCode(200)
                                        .setContentType("application/json")
                                        .setContent("""{"id":"$id"}""")
                                }
                                else -> MockLowLevelHttpResponse().setStatusCode(400)
                            }
                        }
                    }
            },
            GsonFactory.getDefaultInstance(),
            null
        ).setApplicationName("BooxDayTest").build()

        var saved: String? = "legacy-folder-id"
        val res = DriveBackupService.findOrCreateBackupFolder(drive, storedFolderId = saved) { saved = it }

        assertEquals(DriveBackupService.FolderResult.Success("new-backup-id", wasCreated = true), res)
        assertEquals("new-backup-id", saved)
        assertEquals(2, created.size)
        assertTrue(created[0].contains("\"name\":\"BooxDay\""))
        assertTrue(created[1].contains("\"name\":\"Backup\""))
    }
}

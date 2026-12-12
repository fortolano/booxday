package com.boox.day.devicesync.transport

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.boox.day.devicesync.SyncBatchCodec
import com.boox.day.devicesync.SyncManifest
import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.http.LowLevelHttpResponse
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.api.services.drive.Drive
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies [GoogleDriveSyncTransport]:
 * - Visible `BooxDay/{Backup,Sync}` folder hierarchy with `appProperties` tagging
 * - Survives user renaming `BooxDay/Sync` in Drive UI
 * - Duplicate-folder deterministic election + file draining + duplicate deletion
 * - Trashed / deleted `BooxDay/Sync` pause detection (AC-9)
 * - Full `nextPageToken` pagination on `listOpFiles`
 * - Exponential backoff retry on HTTP 429 / 503 and auth expiry mapping on 401
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GoogleDriveSyncTransportTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private data class StoredDriveFile(
        val id: String,
        var name: String,
        var mimeType: String,
        var parents: MutableList<String> = mutableListOf(),
        var trashed: Boolean = false,
        val createdTimeIso: String = "2026-12-05T10:00:00.000Z",
        var appProperties: MutableMap<String, String> = mutableMapOf(),
        var content: ByteArray = ByteArray(0),
        var version: Long = 1L
    )

    private class StatefulMockDrive(
        var listPageLimit: Int = 50
    ) {
        val files = LinkedHashMap<String, StoredDriveFile>()
        private val idSeq = AtomicInteger(1)
        val injectedFailures = ArrayDeque<Pair<Int, String>>()
        private val jsonParser = Json { ignoreUnknownKeys = true }

        val drive: Drive = Drive.Builder(
            object : MockHttpTransport() {
                override fun buildRequest(method: String, url: String): LowLevelHttpRequest =
                    object : MockLowLevelHttpRequest(url) {
                        override fun execute(): LowLevelHttpResponse = handle(method, url, this)
                    }
            },
            GsonFactory.getDefaultInstance(),
            null
        ).setApplicationName("BooxDayTest").build()

        fun seed(file: StoredDriveFile): StoredDriveFile {
            files[file.id] = file
            return file
        }

        private fun handle(method: String, url: String, req: MockLowLevelHttpRequest): LowLevelHttpResponse {
            if (injectedFailures.isNotEmpty()) {
                val (code, reason) = injectedFailures.removeAt(0)
                return jsonResp(
                    code,
                    """{"error":{"code":$code,"message":"Injected $reason","errors":[{"reason":"$reason"}]}}"""
                )
            }

            val queryPart = url.substringAfter('?', "")
            val params = parseQuery(queryPart)
            val cleanPath = url.substringBefore('?')
            val afterFiles = cleanPath.substringAfter("/drive/v3/files", "")
            val fileId = afterFiles.removePrefix("/").takeIf { it.isNotEmpty() }

            // Media download (`alt=media`)
            if (method == "GET" && fileId != null && params["alt"] == "media") {
                val f = files[fileId] ?: return jsonResp(404, """{"error":{"code":404,"message":"not found"}}""")
                return MockLowLevelHttpResponse()
                    .setStatusCode(200)
                    .setContentType("application/octet-stream")
                    .setContent(f.content)
            }

            // List files (`GET /drive/v3/files`)
            if (method == "GET" && fileId == null) {
                val q = params["q"].orEmpty()
                val offset = params["pageToken"]?.toIntOrNull() ?: 0
                val matching = files.values.filter { matchesQuery(it, q) }
                val slice = matching.drop(offset).take(listPageLimit)
                val nextToken = if (offset + listPageLimit < matching.size) (offset + listPageLimit).toString() else null
                val itemsJson = slice.joinToString(",") { toJson(it) }
                val tokenJson = nextToken?.let { """"nextPageToken":"$it",""" } ?: ""
                return jsonResp(200, """{$tokenJson"files":[$itemsJson]}""")
            }

            // Get file metadata (`GET /drive/v3/files/{id}`)
            if (method == "GET" && fileId != null) {
                val f = files[fileId] ?: return jsonResp(404, """{"error":{"code":404,"message":"not found"}}""")
                return jsonResp(200, toJson(f))
            }

            // Create file (`POST`) — metadata-only or multipart upload
            if (method == "POST") {
                val rawBytes = readRequestBytes(req)
                val (metaJson, mediaBytes) = extractMultipartOrJson(req.contentType, rawBytes)
                val obj = jsonParser.parseToJsonElement(metaJson).jsonObject
                val id = "f-${idSeq.getAndIncrement()}"
                val name = obj["name"]?.jsonPrimitive?.content ?: "unnamed"
                val mime = obj["mimeType"]?.jsonPrimitive?.content ?: "application/octet-stream"
                val parents = obj["parents"]?.jsonArray?.map { it.jsonPrimitive.content }?.toMutableList() ?: mutableListOf()
                val props = obj["appProperties"]?.jsonObject?.entries
                    ?.associate { it.key to it.value.jsonPrimitive.content }?.toMutableMap() ?: mutableMapOf()
                val created = StoredDriveFile(
                    id = id,
                    name = name,
                    mimeType = mime,
                    parents = parents,
                    appProperties = props,
                    content = mediaBytes
                )
                files[id] = created
                return jsonResp(200, toJson(created))
            }

            // Update file (`PATCH` or `PUT`)
            if ((method == "PATCH" || method == "PUT") && fileId != null) {
                val existing = files[fileId] ?: return jsonResp(404, """{"error":{"code":404,"message":"not found"}}""")
                params["addParents"]?.split(",")?.filter { it.isNotBlank() }?.forEach { p ->
                    if (p !in existing.parents) existing.parents.add(p)
                }
                params["removeParents"]?.split(",")?.filter { it.isNotBlank() }?.forEach { p ->
                    existing.parents.remove(p)
                }
                val rawBytes = readRequestBytes(req)
                if (rawBytes.isNotEmpty()) {
                    val (_, mediaBytes) = extractMultipartOrJson(req.contentType, rawBytes)
                    if (mediaBytes.isNotEmpty()) existing.content = mediaBytes
                }
                existing.version++
                return jsonResp(200, toJson(existing))
            }

            // Delete file (`DELETE`)
            if (method == "DELETE" && fileId != null) {
                if (files.remove(fileId) == null) {
                    return jsonResp(404, """{"error":{"code":404,"message":"not found"}}""")
                }
                return MockLowLevelHttpResponse().setStatusCode(204)
            }

            return jsonResp(400, """{"error":{"code":400,"message":"unsupported $method $url"}}""")
        }

        private fun readRequestBytes(req: MockLowLevelHttpRequest): ByteArray {
            val sc = req.streamingContent ?: return ByteArray(0)
            val baos = ByteArrayOutputStream()
            sc.writeTo(baos)
            val raw = baos.toByteArray()
            return if (req.contentEncoding.equals("gzip", ignoreCase = true)) {
                java.util.zip.GZIPInputStream(raw.inputStream()).use { it.readBytes() }
            } else {
                raw
            }
        }

        private fun extractMultipartOrJson(contentType: String?, rawBytes: ByteArray): Pair<String, ByteArray> {
            if (contentType != null && contentType.contains("multipart/related")) {
                val boundary = contentType.substringAfter("boundary=").trim('"', ' ')
                val delimiter = "--$boundary".toByteArray(Charsets.ISO_8859_1)
                val parts = splitByteArray(rawBytes, delimiter).filter { it.size > 4 && !it.startsWith("--".toByteArray()) }
                val metaPart = parts.getOrNull(0)?.let { stripHeaders(it).toString(Charsets.UTF_8).trim() } ?: "{}"
                val mediaPart = parts.getOrNull(1)?.let { stripHeaders(it) } ?: ByteArray(0)
                return metaPart to mediaPart
            }
            val text = rawBytes.toString(Charsets.UTF_8).trim()
            return if (text.startsWith("{")) text to ByteArray(0) else "{}" to rawBytes
        }

        private fun stripHeaders(part: ByteArray): ByteArray {
            val sep = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            val idx = indexOfBytes(part, sep)
            if (idx < 0) return part
            var end = part.size
            if (end >= 2 && part[end - 2] == '\r'.code.toByte() && part[end - 1] == '\n'.code.toByte()) end -= 2
            return part.copyOfRange(idx + sep.size, end)
        }

        private fun splitByteArray(data: ByteArray, delimiter: ByteArray): List<ByteArray> {
            val res = mutableListOf<ByteArray>()
            var pos = 0
            while (pos < data.size) {
                val found = indexOfBytes(data, delimiter, pos)
                if (found < 0) {
                    res += data.copyOfRange(pos, data.size)
                    break
                }
                if (found > pos) res += data.copyOfRange(pos, found)
                pos = found + delimiter.size
            }
            return res
        }

        private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int = 0): Int {
            outer@ for (i in from..(haystack.size - needle.size)) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return i
            }
            return -1
        }

        private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
            size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

        private fun matchesQuery(file: StoredDriveFile, q: String): Boolean {
            if (q.contains("trashed=false") && file.trashed) return false
            val mimeMatch = Regex("mimeType='([^']+)'").find(q)
            if (mimeMatch != null && file.mimeType != mimeMatch.groupValues[1]) return false
            val parentMatch = Regex("'([^']+)' in parents").find(q)
            if (parentMatch != null && parentMatch.groupValues[1] !in file.parents) return false
            val nameMatch = Regex("name='([^']+)'").find(q)
            if (nameMatch != null && file.name != nameMatch.groupValues[1]) return false
            val propMatches = Regex("""appProperties has \{ key='([^']+)' and value='([^']+)' \}""").findAll(q)
            for (pm in propMatches) {
                if (file.appProperties[pm.groupValues[1]] != pm.groupValues[2]) return false
            }
            return true
        }

        private fun parseQuery(q: String): Map<String, String> {
            if (q.isBlank()) return emptyMap()
            return q.split("&").mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) null else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }.toMap()
        }

        private fun toJson(f: StoredDriveFile): String {
            val propsJson = f.appProperties.entries.joinToString(",") { (k, v) -> """"$k":"$v"""" }
            val parentsJson = f.parents.joinToString(",") { """"$it"""" }
            return """{"id":"${f.id}","name":"${f.name}","mimeType":"${f.mimeType}","trashed":${f.trashed},"createdTime":"${f.createdTimeIso}","size":"${f.content.size}","version":"${f.version}","parents":[$parentsJson],"appProperties":{$propsJson}}"""
        }

        private fun jsonResp(code: Int, body: String) = MockLowLevelHttpResponse()
            .setStatusCode(code)
            .setContentType("application/json; charset=UTF-8")
            .setContent(body)
    }

    @Test
    fun createsBooxDayTree_survivesUserRename_and_roundTripsManifestOpsAndBlobs() = runBlocking {
        val mock = StatefulMockDrive()
        var savedRootId: String? = null
        val transport = GoogleDriveSyncTransport(
            context = context,
            accountEmail = "user@gmail.com",
            cachedSyncRootId = { savedRootId },
            saveSyncRootId = { savedRootId = it },
            driveOverride = mock.drive,
            delayFn = {}
        )

        val state1 = transport.ensureSyncRoot(expectedSpaceId = null)
        assertTrue("Expected FreshEmpty, got $state1", state1 is SyncRootState.FreshEmpty)
        assertNotNull(savedRootId)

        // Verify BooxDay -> Backup + Sync hierarchy created with appProperties
        val allNames = mock.files.values.map { it.name }.toSet()
        assertTrue("BooxDay" in allNames)
        assertTrue("Backup" in allNames)
        assertTrue("Sync" in allNames)
        assertTrue("devices" in allNames)
        assertTrue("ops" in allNames)
        assertTrue("blobs" in allNames)
        assertTrue("snapshots" in allNames)

        // Write manifest
        val manifest = SyncManifest(syncSpaceId = "space-123", createdAt = 1_765_000_000_000L, createdByDeviceId = "dev-a")
        assertTrue(transport.writeManifestIfAbsent(manifest) is RemoteWriteResult.Written)
        assertTrue(transport.writeManifestIfAbsent(manifest) is RemoteWriteResult.AlreadyExists)

        // User renames "Sync" folder in Google Drive web UI -> appProperties discovery MUST still find it!
        mock.files[savedRootId]!!.name = "My Renamed Sync Folder"
        val state2 = transport.ensureSyncRoot(expectedSpaceId = "space-123")
        assertTrue("Renamed Sync folder must still resolve Ready, got $state2", state2 is SyncRootState.Ready)
        assertEquals("space-123", (state2 as SyncRootState.Ready).syncSpaceId)

        // Device descriptor, op upload/download, and blob round-trip
        val descBytes = """{"deviceId":"dev-a","displayName":"Go 10.3"}""".toByteArray()
        transport.writeDeviceDescriptor("dev-a", descBytes)
        val listedDevs = transport.listDeviceDescriptors()
        assertEquals(1, listedDevs.size)
        assertArrayEquals(descBytes, listedDevs[0].jsonBytes)

        val tmpOp = File(context.cacheDir, "test-op.json.gz").apply { writeBytes("fake-gzip-op".toByteArray()) }
        val uploaded = transport.uploadOpFile("dev-a", "00000001_batch1.json.gz", tmpOp)
        val opId = uploaded.remoteIdOrPath
        assertFalse(uploaded.alreadyExists)
        assertEquals(uploaded.copy(alreadyExists = true), transport.uploadOpFile("dev-a", "00000001_batch1.json.gz", tmpOp))
        val ops = transport.listOpFiles("dev-a", afterSeq = 0L)
        assertEquals(1, ops.size)
        assertEquals(opId, ops[0].remoteIdOrPath)
        val dlOp = File(context.cacheDir, "dl-op.json.gz")
        transport.downloadFile(opId, dlOp)
        assertArrayEquals("fake-gzip-op".toByteArray(), dlOp.readBytes())

        val blobFile = File(context.cacheDir, "blob.bin").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        assertFalse(transport.blobExists("abcd1234"))
        transport.uploadBlob("abcd1234", blobFile)
        assertTrue(transport.blobExists("abcd1234"))
        val dlBlob = File(context.cacheDir, "dl-blob.bin")
        transport.downloadBlob("abcd1234", dlBlob)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), dlBlob.readBytes())
    }

    @Test
    fun duplicateFolderRace_drainsFilesIntoOldestCanonicalFolderAndDeletesDuplicate() = runBlocking {
        val mock = StatefulMockDrive()
        val root = mock.seed(
            StoredDriveFile("root-1", "BooxDay", DriveFolderRoles.FOLDER_MIME_TYPE, appProperties = mutableMapOf("booxdayRole" to "root"))
        )
        val syncOlder = mock.seed(
            StoredDriveFile(
                "sync-old", "Sync", DriveFolderRoles.FOLDER_MIME_TYPE,
                parents = mutableListOf(root.id), createdTimeIso = "2026-12-01T08:00:00.000Z",
                appProperties = mutableMapOf("booxdayRole" to "syncRoot")
            )
        )
        val syncDup = mock.seed(
            StoredDriveFile(
                "sync-dup", "Sync", DriveFolderRoles.FOLDER_MIME_TYPE,
                parents = mutableListOf(root.id), createdTimeIso = "2026-12-02T08:00:00.000Z",
                appProperties = mutableMapOf("booxdayRole" to "syncRoot")
            )
        )
        val strayManifest = mock.seed(
            StoredDriveFile(
                "manifest-in-dup", "manifest.json", "application/json",
                parents = mutableListOf(syncDup.id),
                content = """{"syncSpaceId":"space-drained","protocolVersion":1,"encryption":"none","createdAt":100,"createdByDeviceId":"dev-a"}""".toByteArray()
            )
        )

        val transport = GoogleDriveSyncTransport(
            context = context,
            accountEmail = "user@gmail.com",
            driveOverride = mock.drive,
            delayFn = {}
        )

        val state = transport.ensureSyncRoot(expectedSpaceId = null)
        assertTrue(state is SyncRootState.Ready)
        state as SyncRootState.Ready
        assertEquals(syncOlder.id, state.rootId)
        assertEquals("space-drained", state.syncSpaceId)
        assertTrue("Manifest should have been moved into canonical older folder", syncOlder.id in strayManifest.parents)
        assertFalse("Empty duplicate folder should be deleted", mock.files.containsKey(syncDup.id))
    }

    @Test
    fun ac9_trashedSyncRoot_pausesWithTrashedOrMissing_andCreatesNothing() = runBlocking {
        val mock = StatefulMockDrive()
        val trashedSync = mock.seed(
            StoredDriveFile(
                "sync-trashed", "Sync", DriveFolderRoles.FOLDER_MIME_TYPE,
                trashed = true,
                appProperties = mutableMapOf("booxdayRole" to "syncRoot")
            )
        )
        val transport = GoogleDriveSyncTransport(
            context = context,
            accountEmail = "user@gmail.com",
            cachedSyncRootId = { trashedSync.id },
            driveOverride = mock.drive,
            delayFn = {}
        )

        val state = transport.ensureSyncRoot(expectedSpaceId = "space-existing")
        assertTrue("Expected TrashedOrMissing, got $state", state is SyncRootState.TrashedOrMissing)
        assertEquals("Must NOT recreate any folders when trashed", 1, mock.files.size)
    }

    @Test
    fun listOpFiles_paginatesAcrossMultiplePages_andRetries429And503() = runBlocking {
        val mock = StatefulMockDrive(listPageLimit = 2) // Force pagination every 2 items!
        val transport = GoogleDriveSyncTransport(
            context = context,
            accountEmail = "user@gmail.com",
            driveOverride = mock.drive,
            delayFn = {}
        )
        assertTrue(transport.ensureSyncRoot(null) is SyncRootState.FreshEmpty)

        // Upload 5 op files
        val tmp = File(context.cacheDir, "op-paginated.json.gz").apply { writeBytes("data".toByteArray()) }
        for (seq in 1L..5L) {
            transport.uploadOpFile("dev-p", String.format("%08d_b%d.json.gz", seq, seq), tmp)
        }

        // Inject 429 rate-limit + 503 transient failure before listing -> retry must recover cleanly!
        mock.injectedFailures.addLast(429 to "rateLimitExceeded")
        mock.injectedFailures.addLast(503 to "backendError")

        val listed = transport.listOpFiles("dev-p", afterSeq = 1L)
        assertEquals(listOf(2L, 3L, 4L, 5L), listed.map { it.seq })

        // Verify 401 maps to AuthRequired
        mock.injectedFailures.addLast(401 to "authError")
        val authState = transport.ensureSyncRoot(expectedSpaceId = null)
        assertTrue("Expected AuthRequired on 401, got $authState", authState is SyncRootState.AuthRequired)
    }

    @Test
    fun duplicateManifests_autoCleanedToOldestCanonical_and_lightweightPeekDetectsPeerChange() = runBlocking {
        val mock = StatefulMockDrive()
        val transport = GoogleDriveSyncTransport(
            context = context,
            accountEmail = "user@gmail.com",
            driveOverride = mock.drive,
            delayFn = {}
        )
        val fresh = transport.ensureSyncRoot(null) as SyncRootState.FreshEmpty

        // Seed 3 duplicate manifest.json files (simulating concurrent setup race)
        val oldestBytes = SyncBatchCodec.encodeManifest(
            SyncManifest(syncSpaceId = "space-oldest", createdAt = 1000L, createdByDeviceId = "dev-a")
        )
        val dupBytes1 = SyncBatchCodec.encodeManifest(
            SyncManifest(syncSpaceId = "space-dup1", createdAt = 1001L, createdByDeviceId = "dev-a")
        )
        val dupBytes2 = SyncBatchCodec.encodeManifest(
            SyncManifest(syncSpaceId = "space-dup2", createdAt = 1002L, createdByDeviceId = "dev-a")
        )
        mock.seed(
            StoredDriveFile(
                id = "m-oldest", name = "manifest.json", mimeType = "application/json",
                parents = mutableListOf(fresh.rootId), createdTimeIso = "2026-12-05T11:44:00.000Z", content = oldestBytes
            )
        )
        mock.seed(
            StoredDriveFile(
                id = "m-dup1", name = "manifest.json", mimeType = "application/json",
                parents = mutableListOf(fresh.rootId), createdTimeIso = "2026-12-05T11:44:01.000Z", content = dupBytes1
            )
        )
        mock.seed(
            StoredDriveFile(
                id = "m-dup2", name = "manifest.json", mimeType = "application/json",
                parents = mutableListOf(fresh.rootId), createdTimeIso = "2026-12-05T11:44:02.000Z", content = dupBytes2
            )
        )

        val read = transport.readManifest()
        assertNotNull(read)
        assertEquals("space-oldest", read!!.content.syncSpaceId)
        assertEquals(
            "Duplicate manifest.json files must be automatically deleted",
            1,
            mock.files.values.count { it.name == "manifest.json" && !it.trashed }
        )

        // Lightweight peek ignores self descriptor and changes only when peer descriptor changes
        val fpEmpty = transport.peekPeerActivityFingerprint("dev-a")
        assertNotNull(fpEmpty)
        transport.writeDeviceDescriptor("dev-a", """{"deviceId":"dev-a","lastSeq":1}""".toByteArray())
        assertEquals("Self descriptor write must not alter peer fingerprint", fpEmpty, transport.peekPeerActivityFingerprint("dev-a"))

        transport.writeDeviceDescriptor("dev-b", """{"deviceId":"dev-b","lastSeq":1}""".toByteArray())
        val fpPeer1 = transport.peekPeerActivityFingerprint("dev-a")
        assertTrue("Peer descriptor must change fingerprint", fpPeer1 != fpEmpty)

        transport.writeDeviceDescriptor("dev-b", """{"deviceId":"dev-b","lastSeq":2,"extra":"x"}""".toByteArray())
        val fpPeer2 = transport.peekPeerActivityFingerprint("dev-a")
        assertTrue("Updated peer descriptor must change fingerprint", fpPeer2 != fpPeer1)
    }
}

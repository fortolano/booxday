package com.boox.day.devicesync.transport

import com.boox.day.devicesync.SyncManifest
import com.boox.day.sync.microsoft.MicrosoftGraph
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Verifies [OneDriveSyncTransport] (`Files.ReadWrite.AppFolder`, `Apps/BooxDay/Sync/`, §6.3):
 * - Work/School `approot` 403/404 -> `SyncRootState.UnsupportedAccount`
 * - Fresh setup creates `Backup/`, `Sync/`, `devices/`, `ops/`, `blobs/`, `snapshots/`
 * - Trashed/missing `Sync/` on previously synced device -> `SyncRootState.TrashedOrMissing` (AC-9)
 * - Simple `PUT` for `< 4 MiB` payloads + resumable upload session for large blobs
 * - Full `@odata.nextLink` pagination across pages on `listOpFiles`
 */
class OneDriveSyncTransportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.shutdown()

    private fun transport(
        pieceSize: Int = 4,
        simplePutLimitBytes: Long = 1024L,
        tokenFn: suspend (Boolean) -> String = { "test-token" }
    ): OneDriveSyncTransport = OneDriveSyncTransport(
        graphProvider = {
            MicrosoftGraph(
                token = tokenFn,
                baseUrl = server.url("/v1.0").toString().trimEnd('/'),
                client = OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(5, TimeUnit.SECONDS).build()
            )
        },
        delayFn = {},
        pieceSize = pieceSize,
        simplePutLimitBytes = simplePutLimitBytes
    )

    @Test
    fun workOrSchoolAccount_403OnAppRoot_returnsUnsupportedAccountWithGuidance() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":{"code":"accessDenied"}}"""))

        val state = transport().ensureSyncRoot(expectedSpaceId = null)

        assertTrue("Expected UnsupportedAccount, got $state", state is SyncRootState.UnsupportedAccount)
        assertTrue((state as SyncRootState.UnsupportedAccount).message.contains("personal Microsoft account", ignoreCase = true))
    }

    @Test
    fun previouslySynced_missingSyncFolder_returnsTrashedOrMissingWithoutRecreating() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"approot-id"}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"itemNotFound"}}"""))

        val state = transport().ensureSyncRoot(expectedSpaceId = "space-123")

        assertTrue("Expected TrashedOrMissing, got $state", state is SyncRootState.TrashedOrMissing)
        assertEquals("Should only probe approot + Sync folder without creating anything", 2, server.requestCount)
    }

    @Test
    fun fullRoundTrip_simplePut_resumableUpload_and_nextLinkPagination() = runBlocking {
        val stored = LinkedHashMap<String, ByteArray>()
        val createdFolders = mutableListOf<String>()
        val resumableBuffer = LinkedHashMap<String, ByteArray>()
        var resumableTarget: String? = null

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val method = request.method.orEmpty()

                if (method == "GET" && path == "/v1.0/me/drive/special/approot") {
                    return MockResponse().setResponseCode(200).setBody("""{"id":"approot-1"}""")
                }
                if (method == "POST" && path.endsWith("/children")) {
                    createdFolders += request.body.readUtf8()
                    return MockResponse().setResponseCode(201).setBody("""{"id":"dir-${createdFolders.size}"}""")
                }
                if (method == "POST" && path.contains(":/createUploadSession")) {
                    resumableTarget = path.substringAfter("/approot:/").substringBefore(":/createUploadSession")
                    resumableBuffer[resumableTarget!!] = ByteArray(0)
                    return MockResponse().setResponseCode(200)
                        .setBody("""{"uploadUrl":"${server.url("/upload/session1")}"}""")
                }
                if (method == "PUT" && path == "/upload/session1") {
                    val chunk = request.body.readByteArray()
                    val target = resumableTarget!!
                    resumableBuffer[target] = resumableBuffer.getValue(target) + chunk
                    val range = request.getHeader("Content-Range").orEmpty()
                    val total = range.substringAfter("/").toLong()
                    val current = resumableBuffer.getValue(target)
                    return if (current.size.toLong() >= total) {
                        stored[target] = current
                        MockResponse().setResponseCode(201).setBody("""{"id":"blob-done","size":${current.size}}""")
                    } else {
                        MockResponse().setResponseCode(202).setBody("""{"nextExpectedRanges":["${current.size}-"]}""")
                    }
                }
                if (method == "PUT" && path.contains(":/content")) {
                    val rel = path.substringAfter("/approot:/").substringBefore(":/content")
                    if (request.getHeader("If-None-Match") == "*" && rel in stored) {
                        return MockResponse().setResponseCode(412).setBody("""{"error":{"code":"nameAlreadyExists"}}""")
                    }
                    stored[rel] = request.body.readByteArray()
                    return MockResponse().setResponseCode(201).setBody("""{"id":"item-$rel","eTag":"\"etag-1\""}""")
                }
                if (method == "GET" && path.contains(":/content")) {
                    val rel = path.substringAfter("/approot:/").substringBefore(":/content")
                    val data = stored[rel] ?: return MockResponse().setResponseCode(404)
                    return MockResponse().setResponseCode(200).setBody(okio.Buffer().write(data))
                }
                if (method == "GET" && path.contains("/children") && path.contains("Sync/ops/dev-1")) {
                    // Two-page @odata.nextLink response
                    return if (!path.contains("page=2")) {
                        val nextLink = server.url("/v1.0/me/drive/special/approot:/Sync/ops/dev-1:/children?page=2")
                        MockResponse().setResponseCode(200).setBody(
                            """{"value":[
                                {"id":"op1","name":"00000001_a.json.gz","size":10,"file":{}},
                                {"id":"op2","name":"00000002_b.json.gz","size":12,"file":{}}
                            ],"@odata.nextLink":"$nextLink"}"""
                        )
                    } else {
                        MockResponse().setResponseCode(200).setBody(
                            """{"value":[
                                {"id":"op3","name":"00000003_c.json.gz","size":14,"file":{}}
                            ]}"""
                        )
                    }
                }
                if (method == "GET" && path.contains("/approot:/")) {
                    val rel = path.substringAfter("/approot:/").substringBefore("?")
                    val data = stored[rel] ?: return MockResponse().setResponseCode(404)
                    return MockResponse().setResponseCode(200)
                        .setBody("""{"id":"item-$rel","size":${data.size},"eTag":"\"etag-1\""}""")
                }
                if (method == "DELETE" && path.contains("/approot:/")) {
                    val rel = path.substringAfter("/approot:/")
                    stored.remove(rel)
                    return MockResponse().setResponseCode(204)
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val t = transport(pieceSize = 4, simplePutLimitBytes = 8L)

        // 1. Setup creates Backup + Sync tree
        val state = t.ensureSyncRoot(expectedSpaceId = null)
        assertTrue("Expected FreshEmpty, got $state", state is SyncRootState.FreshEmpty)
        assertTrue(createdFolders.any { it.contains("\"Backup\"") })
        assertTrue(createdFolders.any { it.contains("\"Sync\"") })

        // 2. Write manifest (simple PUT) & duplicate guard
        val manifest = SyncManifest(syncSpaceId = "od-space-1", createdAt = 1_765_000_000_000L, createdByDeviceId = "dev-1")
        assertTrue(t.writeManifestIfAbsent(manifest) is RemoteWriteResult.Written)
        assertTrue(t.writeManifestIfAbsent(manifest) is RemoteWriteResult.AlreadyExists)
        assertEquals("od-space-1", t.readManifest()!!.content.syncSpaceId)

        // 3. Small op file uses simple PUT (< 8 bytes limit in test)
        val smallOp = tmp.newFile("00000001_a.json.gz").apply { writeBytes("12345".toByteArray()) }
        val uploaded = t.uploadOpFile("dev-1", "00000001_a.json.gz", smallOp)
        assertFalse(uploaded.alreadyExists)
        assertEquals(uploaded.copy(alreadyExists = true), t.uploadOpFile("dev-1", "00000001_a.json.gz", smallOp))
        val dlOp = File(tmp.root, "dl-op.json.gz")
        t.downloadFile("Sync/ops/dev-1/00000001_a.json.gz", dlOp)
        assertArrayEquals("12345".toByteArray(), dlOp.readBytes())

        // 4. Large blob (>= 8 bytes limit in test) uses resumable upload session in 4-byte pieces
        val largeData = ByteArray(10) { (it + 1).toByte() }
        val bigBlob = tmp.newFile("big.bin").apply { writeBytes(largeData) }
        assertFalse(t.blobExists("deadbeef"))
        t.uploadBlob("deadbeef", bigBlob)
        assertTrue(t.blobExists("deadbeef"))
        val dlBlob = File(tmp.root, "dl-big.bin")
        t.downloadBlob("deadbeef", dlBlob)
        assertArrayEquals(largeData, dlBlob.readBytes())

        // 5. Paginated @odata.nextLink listing returns all ops afterSeq = 1
        val listed = t.listOpFiles("dev-1", afterSeq = 1L)
        assertEquals(listOf(2L, 3L), listed.map { it.seq })
    }
}

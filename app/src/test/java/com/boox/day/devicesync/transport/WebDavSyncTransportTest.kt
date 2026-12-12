package com.boox.day.devicesync.transport

import android.app.Application
import com.boox.day.devicesync.SyncManifest
import com.boox.day.sync.caldav.CalDavConnection
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress

/**
 * Verifies [WebDavSyncTransport] (`dav4jvm:2.2.1` + OkHttp + HTTPS-only + self-signed cert pinning, §6.4):
 * - Rejects plain `http://` URLs with [WebDavNotHttpsException]
 * - Fails on untrusted self-signed TLS cert with [WebDavUntrustedCertificateException] carrying SHA-256 fingerprint
 * - Succeeds once the exact SHA-256 fingerprint is pinned ("Trust This Server")
 * - `MKCOL` tree creation (`405` = already exists), `PROPFIND Depth: 1` (never `infinity`), `PUT`/`GET`/`HEAD`/`DELETE`
 * - HTTP `413` maps to [SyncTransportException.PayloadTooLarge]; `429`/`503` retries with backoff
 * - Nextcloud URL preset helper builds `https://<host>/remote.php/dav/files/<user>/`
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebDavSyncTransportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var serverCert: HeldCertificate
    private lateinit var server: MockWebServer
    private lateinit var fingerprint: String

    @Before
    fun setUp() {
        val localhost = InetAddress.getByName("127.0.0.1").canonicalHostName
        serverCert = HeldCertificate.Builder()
            .commonName("booxday-webdav.local")
            .addSubjectAlternativeName("localhost")
            .addSubjectAlternativeName("127.0.0.1")
            .addSubjectAlternativeName(localhost)
            .build()
        fingerprint = CalDavConnection.sha256(serverCert.certificate)
        val serverTls = HandshakeCertificates.Builder()
            .heldCertificate(serverCert)
            .build()
        server = MockWebServer()
        server.useHttps(serverTls.sslSocketFactory(), false)
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun rejectsPlainHttpUrl() {
        try {
            WebDavSyncTransport("http://nextcloud.local/remote.php/dav/files/alex/", "alex", "secret")
            fail("Expected WebDavNotHttpsException")
        } catch (_: WebDavNotHttpsException) {
            // Expected
        }
    }

    @Test
    fun buildNextcloudUrl_formatsStandardFilesEndpoint() {
        assertEquals(
            "https://cloud.example.com/remote.php/dav/files/alex/",
            WebDavSyncTransport.buildNextcloudUrl("cloud.example.com", "alex")
        )
        assertEquals(
            "https://cloud.example.com:8443/remote.php/dav/files/alex%20smith/",
            WebDavSyncTransport.buildNextcloudUrl("https://cloud.example.com:8443/", "alex smith")
        )
    }

    @Test
    fun selfSignedCert_surfacesFingerprintFirst_thenSucceedsWhenPinned() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        val unpinned = WebDavSyncTransport(
            rawBaseUrl = server.url("/dav/").toString(),
            username = "alex",
            password = "app-password",
            pinnedCertSha256 = null,
            delayFn = {}
        )
        try {
            unpinned.ensureSyncRoot(expectedSpaceId = "space-1")
            fail("Expected WebDavUntrustedCertificateException")
        } catch (e: WebDavUntrustedCertificateException) {
            assertEquals(fingerprint, e.sha256)
        }

        // Now pin the exact fingerprint -> TLS handshake succeeds!
        server.enqueue(MockResponse().setResponseCode(404))
        val pinned = WebDavSyncTransport(
            rawBaseUrl = server.url("/dav/").toString(),
            username = "alex",
            password = "app-password",
            pinnedCertSha256 = fingerprint,
            delayFn = {}
        )
        val state = pinned.ensureSyncRoot(expectedSpaceId = "space-1")
        assertTrue("Previously synced missing manifest must return TrashedOrMissing, got $state", state is SyncRootState.TrashedOrMissing)
    }

    @Test
    fun fullWebDavRoundTrip_mkcol_propfindDepth1_putGetHeadDelete_and413() = runBlocking {
        val collections = HashSet<String>()
        val files = LinkedHashMap<String, ByteArray>()
        val observedDepthHeaders = mutableListOf<String?>()
        var rejectNextWith413 = false
        var failNextWith503 = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val method = request.method.orEmpty()

                if (failNextWith503) {
                    failNextWith503 = false
                    return MockResponse().setResponseCode(503)
                }
                if (rejectNextWith413 && method == "PUT") {
                    rejectNextWith413 = false
                    return MockResponse().setResponseCode(413)
                }

                return when (method) {
                    "MKCOL" -> {
                        val norm = path.trimEnd('/')
                        if (collections.add(norm)) MockResponse().setResponseCode(201)
                        else MockResponse().setResponseCode(405)
                    }
                    "PUT" -> {
                        if (request.getHeader("If-None-Match") == "*" && path in files) {
                            return MockResponse().setResponseCode(412)
                        }
                        files[path] = request.body.readByteArray()
                        MockResponse().setResponseCode(201).setHeader("ETag", "\"v1\"")
                    }
                    "GET" -> {
                        val data = files[path] ?: return MockResponse().setResponseCode(404)
                        MockResponse().setResponseCode(200).setHeader("ETag", "\"v1\"").setBody(okio.Buffer().write(data))
                    }
                    "HEAD" -> {
                        if (path in files) MockResponse().setResponseCode(200)
                        else MockResponse().setResponseCode(404)
                    }
                    "DELETE" -> {
                        files.remove(path)
                        MockResponse().setResponseCode(204)
                    }
                    "PROPFIND" -> {
                        observedDepthHeaders += request.getHeader("Depth")
                        val prefix = if (path.endsWith("/")) path else "$path/"
                        val children = files.entries.filter { (k, _) ->
                            k.startsWith(prefix) && !k.removePrefix(prefix).contains('/')
                        }
                        val responsesXml = buildString {
                            append(
                                """<d:response><d:href>$prefix</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
                            )
                            for ((childPath, bytes) in children) {
                                append(
                                    """<d:response><d:href>$childPath</d:href><d:propstat><d:prop><d:resourcetype/><d:getetag>"v1"</d:getetag><d:getcontentlength>${bytes.size}</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
                                )
                            }
                        }
                        val xml = """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">$responsesXml</d:multistatus>"""
                        MockResponse().setResponseCode(207).setHeader("Content-Type", "application/xml; charset=utf-8").setBody(xml)
                    }
                    else -> MockResponse().setResponseCode(405)
                }
            }
        }

        val transport = WebDavSyncTransport(
            rawBaseUrl = server.url("/remote.php/dav/files/alex/").toString(),
            username = "alex",
            password = "app-password",
            pinnedCertSha256 = fingerprint,
            delayFn = {}
        )

        // 1. Setup creates full BooxDay/{Backup,Sync/{devices,ops,blobs,snapshots}} tree
        val state = transport.ensureSyncRoot(expectedSpaceId = null)
        assertTrue("Expected FreshEmpty, got $state", state is SyncRootState.FreshEmpty)
        assertTrue("/remote.php/dav/files/alex/BooxDay/Backup" in collections)
        assertTrue("/remote.php/dav/files/alex/BooxDay/Sync/ops" in collections)

        // 2. Calling ensureSyncRoot again handles 405 Method Not Allowed on existing collections cleanly
        assertTrue(transport.ensureSyncRoot(expectedSpaceId = null) is SyncRootState.FreshEmpty)

        // 3. Manifest write + duplicate check
        val manifest = SyncManifest(syncSpaceId = "dav-space-1", createdAt = 1_765_000_000_000L, createdByDeviceId = "dev-a")
        assertTrue(transport.writeManifestIfAbsent(manifest) is RemoteWriteResult.Written)
        assertTrue(transport.writeManifestIfAbsent(manifest) is RemoteWriteResult.AlreadyExists)
        assertEquals("dav-space-1", transport.readManifest()!!.content.syncSpaceId)

        // 4. Upload op files, retry 503 transparently, list with PROPFIND Depth: 1
        val opFile = tmp.newFile("00000001_b1.json.gz").apply { writeBytes("op-data".toByteArray()) }
        failNextWith503 = true
        val uploaded = transport.uploadOpFile("dev-a", "00000001_b1.json.gz", opFile)
        val uploadedPath = uploaded.remoteIdOrPath
        assertFalse(uploaded.alreadyExists)
        assertEquals(uploaded.copy(alreadyExists = true), transport.uploadOpFile("dev-a", "00000001_b1.json.gz", opFile))
        val ops = transport.listOpFiles("dev-a", afterSeq = 0L)
        assertEquals(1, ops.size)
        assertEquals(1L, ops[0].seq)
        assertTrue("PROPFIND must strictly use Depth: 1, never infinity", observedDepthHeaders.all { it == "1" })

        val dlFile = File(tmp.root, "dl-op.json.gz")
        transport.downloadFile(uploadedPath, dlFile)
        assertArrayEquals("op-data".toByteArray(), dlFile.readBytes())

        // 5. Blob HEAD/PUT/GET + DELETE
        val blobFile = tmp.newFile("b.bin").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        assertFalse(transport.blobExists("beef00"))
        transport.uploadBlob("beef00", blobFile)
        assertTrue(transport.blobExists("beef00"))
        transport.deleteFile(uploadedPath)
        assertTrue(transport.listOpFiles("dev-a", afterSeq = 0L).isEmpty())

        // 6. HTTP 413 maps clearly to PayloadTooLarge
        rejectNextWith413 = true
        try {
            transport.uploadBlob("hugeblob", blobFile)
            fail("Expected SyncTransportException.PayloadTooLarge on HTTP 413")
        } catch (_: SyncTransportException.PayloadTooLarge) {
            // Expected
        }
    }
}

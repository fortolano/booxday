package com.boox.day.devicesync.transport

import at.bitfire.dav4jvm.BasicDigestAuthHandler
import at.bitfire.dav4jvm.DavResource
import at.bitfire.dav4jvm.Response
import at.bitfire.dav4jvm.exception.HttpException
import at.bitfire.dav4jvm.property.GetContentLength
import at.bitfire.dav4jvm.property.GetETag
import at.bitfire.dav4jvm.property.ResourceType
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.devicesync.SyncBatchCodec
import com.boox.day.devicesync.SyncManifest
import com.boox.day.devicesync.SyncProviderId
import com.boox.day.sync.caldav.CalDavConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.math.min

/** Thrown when a self-signed or private-CA WebDAV server certificate needs user approval ("Trust This Server"). */
class WebDavUntrustedCertificateException(
    val sha256: String,
    val subject: String
) : SyncTransportException("The server's TLS certificate isn't trusted (SHA-256: $sha256)")

/** Thrown when a plain `http://` WebDAV URL is supplied (BooxDay strictly enforces HTTPS-only). */
class WebDavNotHttpsException : SyncTransportException("WebDAV requires an https:// address")

/**
 * WebDAV / Nextcloud Multi-Device Sync transport (`dav4jvm:2.2.1` + `OkHttp`, `<base>/BooxDay/Sync/`, §6.4).
 *
 * - Strictly enforces HTTPS-only URLs (rejects `http://`).
 * - Supports Basic/Digest auth via `BasicDigestAuthHandler` and self-signed server certificate pinning
 *   ("Trust This Server" SHA-256 fingerprint, reusing `CalDavConnection.sha256`).
 * - Uses `MKCOL` tree creation (`405` = exists), `PROPFIND Depth: 1` (never `Depth: infinity`),
 *   `PUT` / `GET` / `HEAD` / `DELETE`, `Semaphore(2)` bounded concurrency, backoff on `429`/`503`,
 *   and clear `PayloadTooLarge` reporting on HTTP `413`.
 */
class WebDavSyncTransport(
    rawBaseUrl: String,
    private val username: String,
    password: String,
    private val pinnedCertSha256: String? = null,
    baseClient: OkHttpClient = OkHttpClient(),
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val maxRetries: Int = 3
) : SyncTransport {

    override val providerId: SyncProviderId = SyncProviderId.WEBDAV

    private val baseUrl: HttpUrl = parseHttpsBaseUrl(rawBaseUrl)
    private val concurrencyGate = Semaphore(MAX_CONCURRENT_REQUESTS)

    @Volatile
    private var rejectedCert: X509Certificate? = null

    private val client: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .apply {
            val auth = BasicDigestAuthHandler(domain = null, username = username, password = password)
            addNetworkInterceptor(auth)
            authenticator(auth)
        }
        .apply {
            val trust = WebDavPinningTrustManager(systemTrustManager(), pinnedCertSha256) { rejectedCert = it }
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            sslSocketFactory(tls.socketFactory, trust)
            val defaultVerifier = okhttp3.internal.tls.OkHostnameVerifier
            hostnameVerifier { host, session ->
                val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
                val ok = defaultVerifier.verify(host, session) || (
                    host.equals(baseUrl.host, ignoreCase = true) &&
                        pinnedCertSha256 != null &&
                        leaf != null &&
                        CalDavConnection.sha256(leaf).equals(pinnedCertSha256, ignoreCase = true)
                    )
                if (!ok && leaf != null) rejectedCert = leaf
                ok
            }
        }
        .build()

    override suspend fun ensureSyncRoot(expectedSpaceId: String?): SyncRootState = withContext(Dispatchers.IO) {
        try {
            if (expectedSpaceId != null) {
                // Previously synced device: verify BooxDay/Sync/manifest.json exists before any MKCOL (AC-9)
                val manifest = readManifest()
                    ?: return@withContext SyncRootState.TrashedOrMissing(
                        uiText(R.string.message_booxday_sync_folder_or_manifest_json_was_removed)
                    )
                ensureSyncSubfolders()
                return@withContext SyncRootState.Ready(manifest.content.syncSpaceId, syncUrl().toString())
            }

            // Initial setup: create BooxDay/, BooxDay/Backup/, BooxDay/Sync/, and sync subfolders
            mkcolIfMissing(urlFor("BooxDay/"))
            mkcolIfMissing(urlFor("BooxDay/Backup/"))
            mkcolIfMissing(syncUrl())
            ensureSyncSubfolders()

            val existing = readManifest()
            if (existing != null) {
                SyncRootState.Ready(existing.content.syncSpaceId, syncUrl().toString())
            } else {
                SyncRootState.FreshEmpty(syncUrl().toString())
            }
        } catch (e: SyncTransportException.AuthExpired) {
            SyncRootState.AuthRequired(e.message ?: uiText(R.string.message_webdav_credentials_rejected))
        }
    }

    private suspend fun ensureSyncSubfolders() {
        mkcolIfMissing(urlFor("BooxDay/Sync/devices/"))
        mkcolIfMissing(urlFor("BooxDay/Sync/ops/"))
        mkcolIfMissing(urlFor("BooxDay/Sync/blobs/"))
        mkcolIfMissing(urlFor("BooxDay/Sync/snapshots/"))
    }

    override suspend fun readManifest(): RemoteFile<SyncManifest>? = withContext(Dispatchers.IO) {
        val url = urlFor("BooxDay/Sync/manifest.json")
        val (bytes, etag) = getBytesOrNull(url) ?: return@withContext null
        val manifest = SyncBatchCodec.decodeManifest(bytes)
        RemoteFile("BooxDay/Sync/manifest.json", manifest, etag)
    }

    override suspend fun writeManifestIfAbsent(manifest: SyncManifest): RemoteWriteResult = withContext(Dispatchers.IO) {
        val url = urlFor("BooxDay/Sync/manifest.json")
        val bytes = SyncBatchCodec.encodeManifest(manifest)
        val status = putBytesWithStatus(url, bytes, "application/json", ifNoneMatch = "*")
        when {
            status.first in 200..299 -> RemoteWriteResult.Written("BooxDay/Sync/manifest.json", status.second)
            status.first == 412 || status.first == 409 -> RemoteWriteResult.AlreadyExists
            else -> throw SyncTransportException.ServerError(status.first, uiText(R.string.message_webdav_manifest_write_failed, status.first))
        }
    }

    override suspend fun updateManifest(manifest: SyncManifest, expectedTag: String?): RemoteWriteResult =
        withContext(Dispatchers.IO) {
            val url = urlFor("BooxDay/Sync/manifest.json")
            val bytes = SyncBatchCodec.encodeManifest(manifest)
            val status = putBytesWithStatus(url, bytes, "application/json", ifMatch = expectedTag)
            when {
                status.first in 200..299 -> RemoteWriteResult.Written("BooxDay/Sync/manifest.json", status.second)
                status.first == 412 -> RemoteWriteResult.PreconditionFailed
                else -> throw SyncTransportException.ServerError(status.first, uiText(R.string.message_webdav_manifest_update_failed, status.first))
            }
        }

    override suspend fun peekPeerActivityFingerprint(localDeviceId: String): String? = withContext(Dispatchers.IO) {
        val entries = propfindDepthOne(urlFor("BooxDay/Sync/devices/"))
        val selfName = "$localDeviceId.json"
        entries.asSequence()
            .filter { !it.isCollection && it.name.endsWith(".json") && it.name != selfName }
            .sortedBy { it.name }
            .joinToString(";") { e -> "${e.name}:${e.etag.orEmpty()}:${e.sizeBytes}" }
    }

    override suspend fun listDeviceDescriptors(): List<RemoteDeviceFile> = withContext(Dispatchers.IO) {
        val entries = propfindDepthOne(urlFor("BooxDay/Sync/devices/"))
        entries.filter { !it.isCollection && it.name.endsWith(".json") }.mapNotNull { entry ->
            val relPath = "BooxDay/Sync/devices/${entry.name}"
            val (bytes, _) = getBytesOrNull(urlFor(relPath)) ?: return@mapNotNull null
            RemoteDeviceFile(
                deviceId = entry.name.removeSuffix(".json"),
                remoteIdOrPath = relPath,
                fileName = entry.name,
                jsonBytes = bytes
            )
        }
    }

    override suspend fun writeDeviceDescriptor(deviceId: String, jsonBytes: ByteArray) = withContext(Dispatchers.IO) {
        val relPath = "BooxDay/Sync/devices/$deviceId.json"
        val (code, _) = putBytesWithStatus(urlFor(relPath), jsonBytes, "application/json")
        if (code !in 200..299) {
            throw SyncTransportException.ServerError(code, "WebDAV descriptor write failed ($code)")
        }
    }

    override suspend fun listOpFiles(deviceId: String, afterSeq: Long): List<RemoteOpFile> = withContext(Dispatchers.IO) {
        val entries = propfindDepthOne(urlFor("BooxDay/Sync/ops/$deviceId/"))
        entries.filter { !it.isCollection }.mapNotNull { entry ->
            val seq = SyncBatchCodec.parseOpFileSeq(entry.name) ?: return@mapNotNull null
            if (seq <= afterSeq) return@mapNotNull null
            RemoteOpFile(
                deviceId = deviceId,
                seq = seq,
                fileName = entry.name,
                remoteIdOrPath = "BooxDay/Sync/ops/$deviceId/${entry.name}",
                sizeBytes = entry.sizeBytes
            )
        }.sortedBy { it.seq }
    }

    override suspend fun downloadFile(remoteIdOrPath: String, destFile: File) = withContext(Dispatchers.IO) {
        val url = urlFor(remoteIdOrPath)
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.part")
        try {
            withDavCall {
                val req = Request.Builder().url(url).get().build()
                client.newCall(req).execute().use { resp ->
                    handleHttpStatus(resp.code, 0L)
                    FileOutputStream(tmp).buffered().use { out ->
                        resp.body?.byteStream()?.use { it.copyTo(out) }
                    }
                }
            }
            if (destFile.exists()) destFile.delete()
            if (!tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    override suspend fun uploadOpFile(deviceId: String, fileName: String, localFile: File): OpUpload =
        withContext(Dispatchers.IO) {
            mkcolIfMissing(urlFor("BooxDay/Sync/ops/$deviceId/"))
            val relPath = "BooxDay/Sync/ops/$deviceId/$fileName"
            val code = putFileWithStatus(urlFor(relPath), localFile, "application/gzip", ifNoneMatch = "*")
            if (code in 200..299 || code == 412 || code == 409) {
                OpUpload(relPath, alreadyExists = code == 412 || code == 409)
            } else {
                throw SyncTransportException.ServerError(code, "WebDAV op upload failed ($code)")
            }
        }

    override suspend fun deleteFile(remoteIdOrPath: String) = withContext(Dispatchers.IO) {
        val url = urlFor(remoteIdOrPath)
        withDavCall {
            val req = Request.Builder().url(url).delete().build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 404 || resp.code == 410) return@withDavCall
                handleHttpStatus(resp.code, 0L)
            }
        }
    }

    override suspend fun blobExists(sha256: String): Boolean = withContext(Dispatchers.IO) {
        val url = urlFor("BooxDay/Sync/blobs/$sha256.bin")
        withDavCall {
            val req = Request.Builder().url(url).head().build()
            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    in 200..299 -> true
                    404 -> false
                    else -> {
                        handleHttpStatus(resp.code, 0L)
                        false
                    }
                }
            }
        }
    }

    override suspend fun uploadBlob(sha256: String, localFile: File) = withContext(Dispatchers.IO) {
        val relPath = "BooxDay/Sync/blobs/$sha256.bin"
        val code = putFileWithStatus(urlFor(relPath), localFile, "application/octet-stream", ifNoneMatch = "*")
        if (code !in 200..299 && code != 412 && code != 409) {
            throw SyncTransportException.ServerError(code, "WebDAV blob upload failed ($code)")
        }
    }

    override suspend fun downloadBlob(sha256: String, destFile: File) = withContext(Dispatchers.IO) {
        downloadFile("BooxDay/Sync/blobs/$sha256.bin", destFile)
    }

    override suspend fun listSnapshots(): List<RemoteSnapshotFile> = withContext(Dispatchers.IO) {
        val entries = propfindDepthOne(urlFor("BooxDay/Sync/snapshots/"))
        entries.filter { !it.isCollection }.mapNotNull { entry ->
            val parsed = SyncBatchCodec.parseSnapshotFile(entry.name) ?: return@mapNotNull null
            RemoteSnapshotFile(
                epoch = parsed.first,
                deviceId = parsed.second,
                fileName = entry.name,
                remoteIdOrPath = "BooxDay/Sync/snapshots/${entry.name}",
                sizeBytes = entry.sizeBytes
            )
        }.sortedBy { it.epoch }
    }

    override suspend fun uploadSnapshot(fileName: String, localFile: File): String = withContext(Dispatchers.IO) {
        val relPath = "BooxDay/Sync/snapshots/$fileName"
        val code = putFileWithStatus(urlFor(relPath), localFile, "application/gzip", ifNoneMatch = "*")
        if (code in 200..299 || code == 412 || code == 409) {
            relPath
        } else {
            throw SyncTransportException.ServerError(code, "WebDAV snapshot upload failed ($code)")
        }
    }

    // ── DAV & HTTP Primitives ───────────────────────────────────────────────────────────────

    private data class DavEntry(
        val name: String,
        val isCollection: Boolean,
        val sizeBytes: Long,
        val etag: String?
    )

    private suspend fun mkcolIfMissing(url: HttpUrl) {
        withDavCall {
            val req = Request.Builder().url(url).method("MKCOL", null).build()
            client.newCall(req).execute().use { resp ->
                // 201 Created, 405 Method Not Allowed (already exists), 301/200 OK
                if (resp.code in listOf(200, 201, 204, 301, 405)) return@withDavCall
                handleHttpStatus(resp.code, 0L)
            }
        }
    }

    /** Strictly uses `Depth: 1` (never `Depth: infinity`, which Nextcloud rejects). */
    private suspend fun propfindDepthOne(dirUrl: HttpUrl): List<DavEntry> = withDavCall {
        val found = mutableListOf<DavEntry>()
        try {
            DavResource(client, dirUrl).propfind(
                depth = 1,
                ResourceType.NAME,
                GetETag.NAME,
                GetContentLength.NAME
            ) { response, relation ->
                if (relation == Response.HrefRelation.SELF) return@propfind
                if (!response.isSuccess()) return@propfind
                val pathSegments = response.href.pathSegments.filter { it.isNotEmpty() }
                val name = pathSegments.lastOrNull()?.takeIf { it.isNotBlank() } ?: return@propfind
                val isCollection = response[ResourceType::class.java]?.types.orEmpty()
                    .any { it == ResourceType.COLLECTION }
                val size = response[GetContentLength::class.java]?.contentLength ?: 0L
                val etag = response[GetETag::class.java]?.eTag
                found += DavEntry(name = name, isCollection = isCollection, sizeBytes = size, etag = etag)
            }
        } catch (e: HttpException) {
            if (e.code == 404) return@withDavCall emptyList()
            throw e
        }
        found
    }

    private suspend fun getBytesOrNull(url: HttpUrl): Pair<ByteArray, String?>? = withDavCall {
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 404) return@withDavCall null
            handleHttpStatus(resp.code, 0L)
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            val etag = resp.header("ETag")
            bytes to etag
        }
    }

    private suspend fun putBytesWithStatus(
        url: HttpUrl,
        bytes: ByteArray,
        contentType: String,
        ifNoneMatch: String? = null,
        ifMatch: String? = null
    ): Pair<Int, String?> = withDavCall {
        val req = Request.Builder().url(url)
            .apply {
                if (ifNoneMatch != null) header("If-None-Match", ifNoneMatch)
                if (ifMatch != null) header("If-Match", ifMatch)
            }
            .put(bytes.toRequestBody(contentType.toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 412 || resp.code == 409) return@withDavCall resp.code to null
            handleHttpStatus(resp.code, bytes.size.toLong())
            resp.code to resp.header("ETag")
        }
    }

    private suspend fun putFileWithStatus(
        url: HttpUrl,
        file: File,
        contentType: String,
        ifNoneMatch: String? = null
    ): Int = withDavCall {
        val req = Request.Builder().url(url)
            .apply { if (ifNoneMatch != null) header("If-None-Match", ifNoneMatch) }
            .put(file.asRequestBody(contentType.toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 412 || resp.code == 409) return@withDavCall resp.code
            handleHttpStatus(resp.code, file.length())
            resp.code
        }
    }

    private fun handleHttpStatus(code: Int, payloadSizeBytes: Long) {
        when (code) {
            in 200..299 -> return
            401, 403 -> throw SyncTransportException.AuthExpired(uiText(R.string.message_webdav_refused_the_username_or_password, code))
            413 -> throw SyncTransportException.PayloadTooLarge(
                payloadSizeBytes,
                uiText(R.string.message_upload_exceeds_webdav_server_size_limit_http_413)
            )
            429, 503 -> throw RetryableDavException(code)
            in 500..599 -> throw RetryableDavException(code)
            else -> throw SyncTransportException.ServerError(code, uiText(R.string.message_webdav_server_answered_http, code))
        }
    }

    private class RetryableDavException(val code: Int) : Exception("HTTP $code")

    private suspend fun <T> withDavCall(block: () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return concurrencyGate.withPermit { block() }
            } catch (e: RetryableDavException) {
                if (attempt >= maxRetries) {
                    if (e.code == 429 || e.code == 503) {
                        throw SyncTransportException.RateLimited(message = "WebDAV server is busy (${e.code})")
                    }
                    throw SyncTransportException.ServerError(e.code, "WebDAV server error (${e.code})")
                }
                delayFn(min(16_000L, 500L shl attempt))
                attempt++
            } catch (e: HttpException) {
                if (e.code == 401 || e.code == 403) {
                    throw SyncTransportException.AuthExpired(uiText(R.string.message_webdav_refused_the_username_or_password, e.code), e)
                }
                if (e.code == 413) {
                    throw SyncTransportException.PayloadTooLarge(0L)
                }
                if ((e.code == 429 || e.code in 500..599) && attempt < maxRetries) {
                    delayFn(min(16_000L, 500L shl attempt))
                    attempt++
                    continue
                }
                throw SyncTransportException.ServerError(e.code, "WebDAV HTTP ${e.code}", e)
            } catch (e: SSLHandshakeException) {
                val cert = rejectedCert ?: throw SyncTransportException.Offline(uiText(R.string.message_tls_handshake_failed), e)
                throw WebDavUntrustedCertificateException(CalDavConnection.sha256(cert), cert.subjectX500Principal.name)
            } catch (e: SSLPeerUnverifiedException) {
                val cert = rejectedCert ?: throw SyncTransportException.Offline(uiText(R.string.message_tls_host_verification_failed), e)
                throw WebDavUntrustedCertificateException(CalDavConnection.sha256(cert), cert.subjectX500Principal.name)
            } catch (e: SyncTransportException) {
                throw e
            } catch (e: IOException) {
                if (attempt >= maxRetries) throw SyncTransportException.Offline("Couldn't reach WebDAV server", e)
                delayFn(min(8_000L, 500L shl attempt))
                attempt++
            }
        }
    }

    private fun syncUrl(): HttpUrl = urlFor("BooxDay/Sync/")

    private fun urlFor(relPath: String): HttpUrl {
        val builder = baseUrl.newBuilder()
        val trailingSlash = relPath.endsWith("/")
        for (segment in relPath.split("/").filter { it.isNotEmpty() }) {
            builder.addPathSegment(segment)
        }
        if (trailingSlash) builder.addPathSegment("")
        return builder.build()
    }

    private class WebDavPinningTrustManager(
        private val system: X509TrustManager,
        private val pinnedSha256: String?,
        private val onRejected: (X509Certificate) -> Unit
    ) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            if (pinnedSha256 != null && chain.isNotEmpty() &&
                CalDavConnection.sha256(chain[0]).equals(pinnedSha256, ignoreCase = true)
            ) {
                return
            }
            try {
                system.checkServerTrusted(chain, authType)
            } catch (e: CertificateException) {
                chain.firstOrNull()?.let(onRejected)
                throw e
            }
        }

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
            system.checkClientTrusted(chain, authType)

        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
    }

    companion object {
        private const val MAX_CONCURRENT_REQUESTS = 2

        /** Validates and normalizes an HTTPS WebDAV base URL (strictly rejects `http://`). */
        fun parseHttpsBaseUrl(raw: String): HttpUrl {
            val trimmed = raw.trim()
            val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
            val parsed = withScheme.toHttpUrlOrNull()
                ?: throw IllegalArgumentException(uiText(R.string.message_invalid_webdav_url))
            if (!parsed.isHttps) throw WebDavNotHttpsException()
            return if (parsed.encodedPath.endsWith("/")) parsed
            else parsed.newBuilder().addPathSegment("").build()
        }

        /** Nextcloud Files WebDAV URL preset (`https://<host>/remote.php/dav/files/<username>/`). */
        fun buildNextcloudUrl(hostOrUrl: String, username: String): String {
            val trimmed = hostOrUrl.trim().trimEnd('/')
            val base = if ("://" in trimmed) trimmed else "https://$trimmed"
            val parsed = parseHttpsBaseUrl(base)
            val encodedUser = URLEncoder.encode(username.trim(), "UTF-8").replace("+", "%20")
            val origin = "${parsed.scheme}://${parsed.host}" +
                if (parsed.port != 443) ":${parsed.port}" else ""
            return "$origin/remote.php/dav/files/$encodedUser/"
        }

        private fun systemTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        }
    }
}

package dev.appmovilback.backup

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ClientDeviceTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val server = MockWebServer()
    private val apkHost = MockWebServer()
    private val lifetime = SupervisorJob()
    private lateinit var directory: File
    private lateinit var store: BackupStore
    private lateinit var api: ApiClient
    private lateinit var dest: Destination
    private lateinit var profile: Profile
    private val token = "A".repeat(43)
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val id = "5f61cf34-96fc-4dcf-946d-5251ac636946"

    @Before fun setup(): Unit = runBlocking {
        directory = File(context.cacheDir, "client-test-${UUID.randomUUID()}").apply { check(mkdir()) }
        store = BackupStore(PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + lifetime),
            produceFile = { File(directory, "isolated.preferences_pb") }))
        val cert = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost")
            .addSubjectAlternativeName("127.0.0.1").build()
        val localServer = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val localClient = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        for (host in listOf(server, apkHost)) { host.useHttps(localServer.sslSocketFactory(), false); host.start() }
        api = ApiClient(OkHttpClient.Builder().sslSocketFactory(localClient.sslSocketFactory(), localClient.trustManager).build())
        dest = Destination.parse(server.url("/").toString(), id, apkHost.url("/").toString())
        store.configure(dest, token)
        profile = requireNotNull(store.profile())
    }

    @After fun cleanup(): Unit = runBlocking {
        lifetime.cancelAndJoin()
        server.shutdown(); apkHost.shutdown(); directory.deleteRecursively()
    }

    private fun json(code: Int, body: JSONObject) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body.toString())
    private fun receipt() = JSONObject().put("backup_id", id).put("size_bytes", 3).put("sha256", hash)
        .put("received_at", "2026-12-28T12:00:00.000Z")
    private suspend fun expectProblem(reason: Reason, operation: suspend () -> Unit): BackupProblem {
        try { operation() } catch (problem: BackupProblem) { assertEquals(reason, problem.reason); return problem }
        throw AssertionError("Expected $reason")
    }

    @Test fun multipartAndAcknowledgements(): Unit = runBlocking {
        val file = File(directory, "sample").apply { writeText("abc") }
        val wireName = BackupPolicy.wireName("msgstore copia.db.crypt15")
        for (status in listOf(201, 200)) {
            server.enqueue(json(status, receipt())); api.upload(profile, file, wireName, hash)
            val sent = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/api/wa-backups", sent.path); assertEquals("POST", sent.method)
            assertEquals(id, sent.getHeader("X-Device-Id")); assertTrue(sent.getHeader("Authorization") == "Bearer $token")
            assertTrue(sent.getHeader("Content-Type")!!.startsWith("multipart/form-data;"))
            val parts = sent.body.readUtf8()
            assertTrue(parts.contains("name=\"file\"; filename=\"msgstore%20copia.db.crypt15\"")); assertTrue(parts.contains("\r\n\r\nabc\r\n"))
            assertTrue(parts.contains("name=\"sha256\"")); assertTrue(parts.contains(hash)); assertTrue(parts.contains("name=\"size_bytes\""))
        }
        for (bad in listOf(receipt().put("sha256", "0".repeat(64)), receipt().put("size_bytes", "3"), receipt().put("size_bytes", 4),
            receipt().put("backup_id", "bad"), receipt().put("received_at", "yesterday"))) {
            server.enqueue(json(200, bad)); expectProblem(Reason.INTEGRITY) { api.upload(profile, file, wireName, hash) }
        }
        server.enqueue(json(400, JSONObject().put("error", JSONObject().put("code", "HASH_MISMATCH"))))
        expectProblem(Reason.INTEGRITY) { api.upload(profile, file, wireName, hash) }
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertTrue(expectProblem(Reason.NETWORK) { api.upload(profile, file, wireName, hash) }.retryable)
    }

    @Test fun telemetryAuthRateLimitAndIsolation(): Unit = runBlocking {
        val journal = store.journal(dest); journal.confirmed(hash)
        repeat(65) { store.record(dest, Reason.UNCHANGED) }
        assertEquals(1, store.dashboard.first().dropped)
        val event = requireNotNull(store.nextEvent(dest)); val eventId = event.getString("event_id")
        assertEquals(setOf("event_id", "occurred_at", "app_version_code", "state", "reason"), event.keys().asSequence().toSet())
        assertTrue(event.getString("occurred_at").matches(Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z""")))
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
        val start = System.currentTimeMillis(); val limit = expectProblem(Reason.SERVER) { api.telemetry(profile, event) }
        store.restrict(dest, limit, profile); assertTrue(store.notBefore(dest) >= start + 120_000L)
        server.enqueue(json(201, JSONObject().put("event_id", id)))
        expectProblem(Reason.INTEGRITY) { api.telemetry(profile, event) }
        assertEquals(eventId, store.nextEvent(dest)!!.getString("event_id")); assertEquals(hash, store.dashboard.first().hash)
        server.enqueue(json(200, JSONObject().put("event_id", eventId))); api.telemetry(profile, event)
        store.removeEvent(dest, eventId); assertNotEquals(eventId, store.nextEvent(dest)!!.getString("event_id"))
        val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)); assertEquals("/api/wa-telemetry", request.path)
        assertEquals(eventId, JSONObject(request.body.readUtf8()).getString("event_id"))
        server.enqueue(MockResponse().setResponseCode(401)); val unauthorized = expectProblem(Reason.AUTH) { api.telemetry(profile, event) }
        store.restrict(dest, unauthorized, profile); assertTrue(store.profile()!!.blocked)
        store.configure(dest, token); store.restrict(dest, unauthorized, profile); assertFalse(store.profile()!!.blocked)
        store.tree("content://fixture.invalid/tree/example")
        val other = Destination.parse(apkHost.url("/").toString(), dest.device, "")
        store.configure(other, token); assertNull(store.profile()!!.tree); assertTrue(store.known(other).isEmpty()); assertNull(store.nextEvent(other))
        assertEquals(setOf(hash), store.known(dest)); assertFalse(File(directory, "isolated.preferences_pb").readBytes().toString(Charsets.ISO_8859_1).contains(token))
    }

    @Test fun updateRequiresANewerVersionAndNeverForwardsTheBearer(): Unit = runBlocking {
        val manifest = JSONObject().put("versionCode", BuildConfig.VERSION_CODE + 1).put("versionName", "fixture")
            .put("apkUrl", apkHost.url("/fixture.apk").toString()).put("sha256", hash)
        server.enqueue(json(404, JSONObject().put("error", JSONObject().put("code", "MANIFEST_NOT_PUBLISHED")))); assertNull(api.manifest(profile))
        server.enqueue(json(200, manifest)); val release = requireNotNull(api.manifest(profile))
        val target = File(directory, "unverified.tmp"); apkHost.enqueue(MockResponse().setBody("abc")); api.download(dest, release, target)
        val received = requireNotNull(apkHost.takeRequest(2, TimeUnit.SECONDS)); assertNull(received.getHeader("Authorization")); assertNull(received.getHeader("X-Device-Id"))
        val query = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)); assertEquals("/api/wa-app/manifest", query.path); assertTrue(query.getHeader("Authorization") == "Bearer $token")
        apkHost.enqueue(MockResponse().setBody("different")); expectProblem(Reason.INTEGRITY) { api.download(dest, release, target) }
        apkHost.enqueue(MockResponse().setBody("abc")); expectProblem(Reason.INTEGRITY) { ApkUpdates(context).fetch(api, dest, release) }
        server.enqueue(json(200, manifest.put("versionCode", BuildConfig.VERSION_CODE))); assertNull(api.manifest(profile))
        server.enqueue(json(200, manifest.put("apkUrl", server.url("/not-approved.apk").toString()))); expectProblem(Reason.INTEGRITY) { api.manifest(profile) }
        val count = apkHost.requestCount
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", apkHost.url("/redirect")))
        expectProblem(Reason.REJECTED) { api.manifest(profile) }; assertEquals(count, apkHost.requestCount)
    }

    @Test fun pickerOnlyRequestsReadAndReservationsAreGlobal(): Unit = runBlocking {
        val intent = SafPermissionManager(context).picker()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, intent.action); assertTrue(intent.hasExtra(DocumentsContract.EXTRA_INITIAL_URI))
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0); assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val now = System.currentTimeMillis()
        repeat(15) { assertTrue(store.reserveForeground(now)) }; assertFalse(store.reserveForeground(now))
        assertTrue(store.reserveForeground(now + TimeUnit.HOURS.toMillis(25)))
    }
}
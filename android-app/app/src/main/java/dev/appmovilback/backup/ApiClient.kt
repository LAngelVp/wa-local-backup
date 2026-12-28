package dev.appmovilback.backup

import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject

internal data class AppRelease(val versionCode: Long, val versionName: String, val url: HttpUrl, val hash: String)

internal class ApiClient(transport: OkHttpClient = shared) {
    private val transfer = transport.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS).callTimeout(4, TimeUnit.HOURS).build()
    private val control = transfer.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()

    private fun authenticated(profile: Profile, path: String) = Request.Builder()
        .url(requireNotNull(profile.destination.server.toHttpUrl().resolve(path)))
        .header("X-Device-Id", profile.destination.device).header("Authorization", "Bearer ${profile.token()}")
        .header("Accept", "application/json")

    suspend fun upload(profile: Profile, file: File, wireName: String, hash: String) {
        val size = file.length()
        val parts = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("sha256", hash).addFormDataPart("size_bytes", size.toString())
            .addFormDataPart("file", wireName, file.asRequestBody("application/octet-stream".toMediaType())).build()
        request(transfer, authenticated(profile, "/api/wa-backups").post(parts).build()) { response ->
            if (response.code !in setOf(200, 201)) throw failure(response)
            val receipt = fields(response, setOf("backup_id", "sha256", "size_bytes", "received_at"))
            val id = receipt["backup_id"] as? String
            val timestamp = receipt["received_at"] as? String
            if (id == null || !uuidPattern.matches(id) || receipt["sha256"] != hash || receipt["size_bytes"] != size ||
                timestamp == null || !timestamp.endsWith('Z')) throw BackupProblem(Reason.INTEGRITY)
            try { Instant.parse(timestamp) } catch (_: DateTimeParseException) { throw BackupProblem(Reason.INTEGRITY) }
        }
    }

    suspend fun telemetry(profile: Profile, event: JSONObject) {
        val payload = event.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        request(control, authenticated(profile, "/api/wa-telemetry").post(payload).build()) { response ->
            if (response.code !in setOf(200, 201)) throw failure(response)
            if (fields(response, setOf("event_id"))["event_id"] != event.getString("event_id")) throw BackupProblem(Reason.INTEGRITY)
        }
    }

    suspend fun manifest(profile: Profile): AppRelease? = request(control, authenticated(profile, "/api/wa-app/manifest").get().build()) { response ->
        if (response.code == 404 && errorCode(response) == "MANIFEST_NOT_PUBLISHED") return@request null
        if (response.code != 200) throw failure(response)
        val values = fields(response, setOf("versionCode", "versionName", "apkUrl", "sha256"))
        val version = values["versionCode"] as? Long ?: throw BackupProblem(Reason.INTEGRITY)
        val name = values["versionName"] as? String ?: throw BackupProblem(Reason.INTEGRITY)
        val url = (values["apkUrl"] as? String)?.toHttpUrlOrNull() ?: throw BackupProblem(Reason.INTEGRITY)
        val hash = values["sha256"] as? String ?: throw BackupProblem(Reason.INTEGRITY)
        if (version !in 1L..2_100_000_000L || name.length !in 1..64 || !digestPattern.matches(hash) ||
            !approved(url, profile.destination)) throw BackupProblem(Reason.INTEGRITY)
        if (version <= BuildConfig.VERSION_CODE) null else AppRelease(version, name, url, hash)
    }

    suspend fun download(dest: Destination, release: AppRelease, target: File) {
        if (!approved(release.url, dest)) throw BackupProblem(Reason.REJECTED)
        val download = Request.Builder().url(release.url).get().build()
        target.outputStream().use { output ->
            request(transfer, download) { response ->
                if (response.code != 200) throw BackupProblem(Reason.SERVER)
                val body = response.body ?: throw BackupProblem(Reason.INTEGRITY)
                if (body.contentLength() > APK_LIMIT) throw BackupProblem(Reason.REJECTED)
                val size = try { HashUtils.copy(body.byteStream(), output, APK_LIMIT) }
                catch (_: ByteLimitExceeded) { throw BackupProblem(Reason.REJECTED) }
                if (size == 0L || body.contentLength().let { it >= 0 && it != size }) {
                    throw BackupProblem(Reason.INTEGRITY)
                }
            }
        }
        if (runInterruptible { HashUtils.sha256(target) } != release.hash) throw BackupProblem(Reason.INTEGRITY)
    }

    private fun approved(url: HttpUrl, dest: Destination): Boolean {
        val origin = dest.releases.toHttpUrl()
        return url.isHttps && url.host == origin.host && url.port == origin.port && url.toUri().rawUserInfo == null && url.fragment == null
    }

    private suspend fun <T> request(client: OkHttpClient, request: Request, consume: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) { continuation.resumeWith(Result.failure(network(error))) }
                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        if (!continuation.isActive) return
                        val result: Result<T> = try {
                            Result.success(consume(it))
                        } catch (error: IOException) {
                            Result.failure(network(error))
                        } catch (_: JSONException) {
                            Result.failure(BackupProblem(Reason.INTEGRITY))
                        } catch (_: RuntimeException) {
                            Result.failure(BackupProblem(Reason.INTEGRITY))
                        }
                        continuation.resumeWith(result)
                    }
                }
            })
        }

    private fun network(error: IOException): IOException = when (error) {
        is BackupProblem -> error
        is SSLPeerUnverifiedException, is SSLHandshakeException -> BackupProblem(Reason.NETWORK)
        else -> BackupProblem(Reason.NETWORK, retryable = true)
    }

    private fun bodyText(response: Response): String {
        val body = response.body ?: throw BackupProblem(Reason.INTEGRITY)
        val media = body.contentType()
        if (media?.type != "application" || media.subtype != "json" || body.source().request(16_385L)) throw BackupProblem(Reason.INTEGRITY)
        return body.source().readUtf8()
    }

    private fun fields(response: Response, required: Set<String>): Map<String, Any> {
        val input = bodyText(response)
        try {
            return JsonReader(StringReader(input)).use { reader ->
                val result = mutableMapOf<String, Any>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (key !in required || key in result) throw BackupProblem(Reason.INTEGRITY)
                    result[key] = when (reader.peek()) {
                        JsonToken.STRING -> reader.nextString()
                        JsonToken.NUMBER -> reader.nextString().toLongOrNull() ?: throw BackupProblem(Reason.INTEGRITY)
                        else -> throw BackupProblem(Reason.INTEGRITY)
                    }
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT || result.keys != required) throw BackupProblem(Reason.INTEGRITY)
                result
            }
        } catch (_: IOException) {
            throw BackupProblem(Reason.INTEGRITY)
        } catch (_: IllegalStateException) {
            throw BackupProblem(Reason.INTEGRITY)
        }
    }

    private fun errorCode(response: Response): String? = try { JSONObject(bodyText(response)).optJSONObject("error")?.optString("code") }
    catch (_: IOException) { null } catch (_: JSONException) { null }

    private fun failure(response: Response): BackupProblem = when (response.code) {
        401 -> BackupProblem(Reason.AUTH)
        408 -> BackupProblem(Reason.NETWORK, retryable = true)
        413 -> BackupProblem(Reason.REJECTED, payloadTooLarge = true)
        429 -> {
            val now = System.currentTimeMillis()
            val seconds = response.header("Retry-After")?.toLongOrNull()?.takeIf { it >= 0 } ?: 30L
            BackupProblem(Reason.SERVER, true, now + seconds.coerceAtMost((Long.MAX_VALUE - now) / 1000L) * 1000L)
        }
        in 500..599 -> BackupProblem(Reason.SERVER, retryable = true)
        400 -> if (errorCode(response) in setOf("SIZE_MISMATCH", "HASH_MISMATCH")) BackupProblem(Reason.INTEGRITY) else BackupProblem(Reason.REJECTED)
        else -> BackupProblem(Reason.REJECTED)
    }

    private companion object {
        val shared = OkHttpClient()
        val digestPattern = Regex("[0-9a-f]{64}")
        const val APK_LIMIT = 256L * 1024 * 1024
    }
}
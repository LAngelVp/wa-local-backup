package dev.appmovilback.backup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

private val Context.backupPreferences by preferencesDataStore("wa_backup")
internal val backupLock = Mutex()
internal val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
internal val deviceTokenPattern = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")

internal data class Destination(val server: String, val device: String, val releases: String) {
    val scope: String get() = "$server|$device"

    companion object {
        fun parse(server: String, device: String, releases: String): Destination {
            fun origin(value: String): String {
                val url = requireNotNull(value.toHttpUrlOrNull())
                require(url.isHttps && url.encodedPath == "/" && url.query == null && url.fragment == null &&
                    url.toUri().rawUserInfo == null && !value.contains('@') && !value.contains('\\'))
                return url.toString()
            }
            require(uuidPattern.matches(device))
            return Destination(origin(server), device, origin(releases.ifBlank { server }))
        }
    }
}

internal class Profile(val destination: Destination, private val sealed: String, val tree: String?, val blocked: Boolean) {
    fun sameEnrollment(other: Profile) = destination.scope == other.destination.scope && sealed == other.sealed
    fun token(): String = try { TokenVault.open(destination.scope, sealed) }
    catch (_: GeneralSecurityException) { throw BackupProblem(Reason.AUTH) }
}

private object TokenVault {
    private const val ALIAS = "wa-backup-device-token"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) throw GeneralSecurityException("Device key unavailable")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    fun seal(scope: String, value: String): String {
        require(deviceTokenPattern.matches(value))
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(scope.toByteArray(Charsets.UTF_8))
        check(cipher.iv.size == 12)
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.US_ASCII)), Base64.NO_WRAP)
    }

    fun open(scope: String, value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(scope.toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.US_ASCII)
    }
}

internal data class Dashboard(val profile: Profile?, val file: String?, val hash: String?, val reason: Reason?, val dropped: Int)

internal class BackupStore(private val data: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.backupPreferences)
    private val server = stringPreferencesKey("server")
    private val device = stringPreferencesKey("device_id")
    private val releases = stringPreferencesKey("release_origin")
    private val sealedToken = stringPreferencesKey("sealed_token")
    private val uri = stringPreferencesKey("tree_uri")
    private fun text(dest: Destination, name: String) = stringPreferencesKey("${dest.scope}|$name")
    private fun hashes(dest: Destination) = stringSetPreferencesKey("${dest.scope}|confirmed_hashes")
    private fun oversized(dest: Destination) = stringSetPreferencesKey("${dest.scope}|oversized_hashes")
    private fun blocked(dest: Destination) = booleanPreferencesKey("${dest.scope}|auth_blocked")
    private fun retryAt(dest: Destination) = longPreferencesKey("${dest.scope}|not_before")
    private fun drops(dest: Destination) = intPreferencesKey("${dest.scope}|dropped_events")

    private fun view(prefs: Preferences): Dashboard {
        val dest = prefs[server]?.let { Destination(it, prefs[device]!!, prefs[releases]!!) }
            ?: return Dashboard(null, null, null, null, 0)
        return Dashboard(Profile(dest, prefs[sealedToken]!!, prefs[uri], prefs[blocked(dest)] == true),
            prefs[text(dest, "last_file")], prefs[text(dest, "last_confirmed_sha256")],
            prefs[text(dest, "last_reason")]?.let { Reason.valueOf(it) }, prefs[drops(dest)] ?: 0)
    }

    val dashboard = data.data.map(::view)
    suspend fun profile() = dashboard.first().profile

    suspend fun configure(dest: Destination, token: String) {
        val encrypted = TokenVault.seal(dest.scope, token)
        data.edit { prefs ->
            if (prefs[server] != dest.server || prefs[device] != dest.device) prefs.remove(uri)
            prefs[server] = dest.server; prefs[device] = dest.device; prefs[releases] = dest.releases
            prefs[sealedToken] = encrypted; prefs.remove(blocked(dest)); prefs.remove(oversized(dest))
        }
    }

    suspend fun tree(value: String) { data.edit { it[uri] = value } }
    suspend fun disconnect() { data.edit { prefs ->
        listOf(server, device, releases, sealedToken, uri).forEach { prefs.remove(it) }
    } }

    suspend fun known(dest: Destination): Set<String> {
        val prefs = data.data.first()
        return prefs[hashes(dest)].orEmpty() + listOfNotNull(prefs[text(dest, "last_confirmed_sha256")])
    }

    fun journal(dest: Destination): BackupJournal = object : BackupJournal {
        override suspend fun detected(name: String) { data.edit { it[text(dest, "last_file")] = name } }
        override suspend fun confirmed(hash: String) { data.edit {
            it[text(dest, "last_confirmed_sha256")] = hash
            it[hashes(dest)] = it[hashes(dest)].orEmpty() + hash
        } }
        override suspend fun retain(hashes: Set<String>) { data.edit { it[this@BackupStore.hashes(dest)] = hashes } }
        override suspend fun oversized() = data.data.first()[this@BackupStore.oversized(dest)].orEmpty()
        override suspend fun rejectSize(hash: String) { data.edit { prefs ->
            val key = this@BackupStore.oversized(dest); prefs[key] = prefs[key].orEmpty() + hash
        } }
    }

    suspend fun notBefore(dest: Destination): Long = data.data.first()[retryAt(dest)] ?: 0L
    suspend fun restrict(dest: Destination, problem: BackupProblem, credential: Profile) {
        data.edit { prefs ->
            if (problem.retryAt > (prefs[retryAt(dest)] ?: 0L)) prefs[retryAt(dest)] = problem.retryAt
            if (problem.reason == Reason.AUTH && view(prefs).profile?.let { current ->
                    current.destination.scope == dest.scope && current.sameEnrollment(credential)
                } == true) prefs[blocked(dest)] = true
        }
    }

    private fun events(prefs: Preferences, dest: Destination) = JSONArray(prefs[text(dest, "outbox")] ?: "[]")

    suspend fun record(dest: Destination, reason: Reason) {
        val event = JSONObject().put("event_id", UUID.randomUUID().toString())
            .put("occurred_at", DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(Instant.now()))
            .put("app_version_code", BuildConfig.VERSION_CODE).put("state", reason.state).put("reason", reason.name)
        data.edit { prefs ->
            val queue = events(prefs, dest)
            if (queue.length() >= 64) { queue.remove(0); prefs[drops(dest)] = (prefs[drops(dest)] ?: 0) + 1 }
            prefs[text(dest, "last_reason")] = reason.name
            prefs[text(dest, "outbox")] = queue.put(event).toString()
        }
    }

    suspend fun nextEvent(dest: Destination): JSONObject? = events(data.data.first(), dest).optJSONObject(0)

    suspend fun removeEvent(dest: Destination, id: String, discarded: Boolean = false) { data.edit { prefs ->
        val queue = events(prefs, dest)
        if (queue.optJSONObject(0)?.optString("event_id") == id) {
            queue.remove(0); prefs[text(dest, "outbox")] = queue.toString()
            if (discarded) prefs[drops(dest)] = (prefs[drops(dest)] ?: 0) + 1
        }
    } }

    suspend fun reserveForeground(now: Long): Boolean {
        val key = stringPreferencesKey("data_sync_reservations")
        var reserved = false
        data.edit { prefs ->
            val previous = JSONArray(prefs[key] ?: "[]")
            val recent = JSONArray()
            for (index in 0 until previous.length()) {
                val start = previous.getLong(index)
                if (start >= now - (24 * 60 + 20) * 60_000L) recent.put(start)
            }
            if (recent.length() < 15) { recent.put(now); reserved = true }
            prefs[key] = recent.toString()
        }
        return reserved
    }
}
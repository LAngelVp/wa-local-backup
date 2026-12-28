package dev.appmovilback.backup

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.appmovilback.backup.databinding.ActivityMainBinding
import dev.appmovilback.backup.databinding.DialogDestinationBinding
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store by lazy { BackupStore(applicationContext) }
    private val saf by lazy { SafPermissionManager(applicationContext) }
    private val api by lazy { ApiClient() }
    private val updates by lazy { ApkUpdates(applicationContext) }
    private var observing: Job? = null
    private var current: Dashboard? = null
    private var pickerScope: String? = null
    private var exportName: String? = null
    private var exportHash: String? = null
    private var exportScope: String? = null
    private var exportVersion = 0L
    private var updating = false

    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val expected = pickerScope
        pickerScope = null
        val intent = result.data
        val tree = intent?.data
        if (result.resultCode == Activity.RESULT_OK && intent != null && tree != null) perform(R.string.folder_rejected) {
            exclusive {
                require(expected != null && store.profile()?.destination?.scope == expected)
                saf.replace(store, tree, intent.flags)
                BackupSchedule.periodic(applicationContext)
            }
            binding.permission.setText(R.string.readable)
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.android.package-archive")) { target ->
        val name = exportName
        val hash = exportHash
        val scope = exportScope
        val version = exportVersion
        exportName = null; exportHash = null; exportScope = null; exportVersion = 0
        if (name != null) perform {
            val saved = withContext(Dispatchers.IO) {
                try {
                    if (target == null || hash == null || store.profile()?.destination?.scope != scope) false else {
                        updates.export(name, hash, version, target)
                        true
                    }
                } finally { updates.cached(name).delete() }
            }
            if (saved) message(R.string.export_finished)
        }
        controls()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        pickerScope = savedInstanceState?.getString("picker_scope")
        exportName = savedInstanceState?.getString("export_name")
        exportHash = savedInstanceState?.getString("export_hash")
        exportScope = savedInstanceState?.getString("export_scope")
        exportVersion = savedInstanceState?.getLong("export_version") ?: 0L
        binding.installedVersion.text = getString(R.string.version_format, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        binding.configure.setOnClickListener { configure() }
        binding.pickTree.setOnClickListener { selectTree() }
        binding.runNow.setOnClickListener { BackupSchedule.now(this); message(R.string.queued) }
        binding.checkUpdate.setOnClickListener { checkUpdate() }
        binding.disconnect.setOnClickListener { disconnect() }
        binding.appSettings.setOnClickListener { openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) }
        val batterySettings = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        binding.battery.isEnabled = batterySettings.resolveActivity(packageManager) != null
        binding.battery.setOnClickListener { openSettings(batterySettings) }
        controls()
    }

    override fun onStart() {
        super.onStart()
        perform {
            withContext(Dispatchers.IO) {
                if (backupLock.tryLock()) {
                    try { BackupScanner(File(cacheDir, "wa-snapshots")).recover() } finally { backupLock.unlock() }
                }
            }
        }
        observing = perform {
            var lastCheck: Pair<String?, Boolean>? = null
            var scheduled: String? = null
            store.dashboard.collect { state ->
                current = state
                val profile = state.profile
                val tree = profile?.tree
                val check = tree to (state.reason == Reason.TREE_ACCESS_LOST)
                if (check != lastCheck) {
                    val permission = withContext(Dispatchers.IO) {
                        if (tree == null) R.string.no_folder else try {
                            withSafSource(applicationContext, Uri.parse(tree)) { it.checkAccess() }
                            R.string.readable
                        } catch (_: BackupProblem) { R.string.revoked } catch (_: IOException) { R.string.unavailable_tree }
                    }
                    binding.permission.setText(permission)
                    lastCheck = check
                }
                val active = profile?.takeIf { it.tree != null && !it.blocked }?.destination
                if (active != null && scheduled != active.scope) {
                    BackupSchedule.periodic(applicationContext)
                    if (store.nextEvent(active) != null) BackupSchedule.delivery(applicationContext)
                }
                scheduled = active?.scope
                binding.destination.text = if (profile == null) getString(R.string.unconfigured) else
                    listOfNotNull(profile.destination.server, profile.destination.device, getString(R.string.auth_blocked).takeIf { profile.blocked }).joinToString("\n")
                binding.lastFile.text = state.file ?: getString(R.string.no_value)
                binding.lastHash.text = state.hash ?: getString(R.string.no_value)
                binding.lastState.text = state.reason?.let { getString(R.string.result_detail, it.state, description(it)) } ?: getString(R.string.no_value)
                binding.droppedEvents.visibility = if (state.dropped > 0) View.VISIBLE else View.GONE
                binding.droppedEvents.text = getString(R.string.health_dropped, state.dropped)
                controls()
            }
        }
    }

    private fun controls() {
        val profile = current?.profile
        binding.pickTree.isEnabled = profile != null
        binding.runNow.isEnabled = profile != null && profile.tree != null && !profile.blocked
        binding.checkUpdate.isEnabled = binding.runNow.isEnabled && !updating && exportName == null
        binding.disconnect.isEnabled = profile != null
    }

    private fun configure() {
        val form = DialogDestinationBinding.inflate(layoutInflater)
        current?.profile?.destination?.let { dest ->
            form.server.setText(dest.server); form.deviceId.setText(dest.device)
            if (dest.releases != dest.server) form.releases.setText(dest.releases)
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.configure).setView(form.root)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.save_destination, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val token = form.token.text.toString()
                val dest = try { Destination.parse(form.server.text.toString().trim(), form.deviceId.text.toString().trim(), form.releases.text.toString().trim()) }
                catch (_: IllegalArgumentException) { message(R.string.invalid_configuration); return@setOnClickListener }
                if (!deviceTokenPattern.matches(token)) { message(R.string.invalid_configuration); return@setOnClickListener }
                form.token.text.clear(); dialog.dismiss()
                perform {
                    exclusive {
                        val old = store.profile()
                        store.configure(dest, token)
                        if (old?.destination?.scope != dest.scope) { BackupSchedule.cancel(applicationContext); saf.release(old?.tree) }
                        else if (old?.tree != null) { BackupSchedule.periodic(applicationContext); BackupSchedule.delivery(applicationContext) }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun selectTree() {
        val dest = current?.profile?.destination ?: return
        MaterialAlertDialogBuilder(this).setTitle(R.string.consent_title)
            .setMessage(getString(R.string.consent_message, dest.server, dest.device)).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.choose) { _, _ -> perform(R.string.folder_rejected) {
                pickerScope = dest.scope
                picker.launch(saf.picker())
            } }.show()
    }

    private fun disconnect() {
        MaterialAlertDialogBuilder(this).setTitle(R.string.disconnect).setMessage(R.string.disconnect_message)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.disconnect) { _, _ -> perform {
                BackupSchedule.cancel(applicationContext)
                withContext(Dispatchers.IO) { backupLock.withLock {
                    val old = store.profile(); store.disconnect(); saf.release(old?.tree); BackupSchedule.cancel(applicationContext)
                } }
            } }.show()
    }

    private fun checkUpdate() = perform {
        updating = true; controls()
        try {
            val profile = current?.profile ?: return@perform
            val dest = profile.destination
            val release = withContext(Dispatchers.IO) {
                require(profile.tree != null && !profile.blocked)
                if (store.notBefore(dest) > System.currentTimeMillis()) throw BackupProblem(Reason.SERVER)
                try { api.manifest(profile) } catch (problem: BackupProblem) { store.restrict(dest, problem, profile); throw problem }
            }
            if (release == null) message(R.string.no_update)
            else MaterialAlertDialogBuilder(this).setTitle(getString(R.string.update_available, release.versionName, release.versionCode))
                .setMessage(getString(R.string.update_origin, dest.releases)).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.download_apk) { _, _ -> download(profile, release) }.show()
        } finally { updating = false; controls() }
    }

    private fun download(profile: Profile, release: AppRelease) = perform {
        updating = true; controls()
        try {
            val name = withContext(Dispatchers.IO) {
                require(store.profile()?.sameEnrollment(profile) == true)
                updates.fetch(api, profile.destination, release).name
            }
            exportName = name; exportHash = release.hash; exportVersion = release.versionCode; exportScope = profile.destination.scope
            try { export.launch("respaldo-${release.versionCode}.apk") } catch (missing: ActivityNotFoundException) {
                exportName = null
                withContext(Dispatchers.IO) { updates.cached(name).delete() }
                throw missing
            }
        } finally { updating = false; controls() }
    }

    private suspend fun exclusive(action: suspend () -> Unit) = withContext(Dispatchers.IO) {
        if (!backupLock.tryLock()) throw Busy()
        try { action() } finally { backupLock.unlock() }
    }

    private class Busy : Exception()
    private fun description(reason: Reason) = resources.getStringArray(R.array.health_reasons)[reason.ordinal]
    private fun message(resource: Int) = Toast.makeText(this, resource, Toast.LENGTH_LONG).show()
    private fun perform(error: Int = R.string.operation_error, action: suspend () -> Unit): Job = ui.launch {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Busy) {
            message(R.string.busy)
        } catch (problem: BackupProblem) {
            Toast.makeText(this@MainActivity, description(problem.reason), Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            message(error)
        }
    }

    private fun openSettings(intent: Intent) {
        try { startActivity(intent) } catch (_: ActivityNotFoundException) { message(R.string.settings_unavailable) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("picker_scope", pickerScope); outState.putString("export_name", exportName)
        outState.putString("export_hash", exportHash); outState.putString("export_scope", exportScope)
        outState.putLong("export_version", exportVersion)
    }

    override fun onStop() { observing?.cancel(); super.onStop() }
    override fun onDestroy() { ui.cancel(); super.onDestroy() }
}
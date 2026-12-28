package dev.appmovilback.backup

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.regex.Pattern
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val FIXTURE_DIR = "Android/media/com.whatsapp/WhatsApp/Databases"
private const val FIXTURE_FILE = "msgstore-fixture.db.crypt15"

@RunWith(AndroidJUnit4::class)
class AndroidPlatformTest {
    @Test fun realPickerPermissionAndPlatformStop(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("phase2Disposable") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName.endsWith(".debug") && Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(Build.VERSION.SDK_INT in 34..35)
        val store = BackupStore(context)
        check(store.profile() == null)
        val ui = UiDevice.getInstance(instrumentation)
        val picker = FixtureTreePicker(ui, context)
        val stalledTlsPeer = if (Build.VERSION.SDK_INT == 35) ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) else null
        try {
            val dest = Destination.parse("https://127.0.0.1:${stalledTlsPeer?.localPort ?: 1}", UUID.randomUUID().toString(), "")
            store.configure(dest, "A".repeat(43))
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                picker.select()
                val tree = withTimeoutOrNull(20_000L) { store.dashboard.first { it.profile?.tree != null }.profile?.tree }
                    ?: picker.missing("concesión SAF persistida para primary:$FIXTURE_DIR")
                val uri = Uri.parse(tree)
                assertEquals("com.android.externalstorage.documents", uri.authority)
                assertEquals("primary:$FIXTURE_DIR", DocumentsContract.getTreeDocumentId(uri))
                assertTrue(SafPermissionManager(context).persisted(uri))
                withSafSource(context, uri) { source ->
                    source.checkAccess(); assertEquals(listOf(FIXTURE_FILE), source.children().map { it.name })
                }
                if (Build.VERSION.SDK_INT == 35) {
                    verifyDataSyncTimeout(context, scenario, store, ui)
                } else {
                    withTimeout(90_000L) { store.dashboard.first { it.reason == Reason.NETWORK } }
                    scenario.recreate()
                    assertTrue(SafPermissionManager(context).persisted(uri))
                    context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    BackupSchedule.now(context)
                    withTimeout(60_000L) { store.dashboard.first { it.reason == Reason.TREE_ACCESS_LOST } }
                }
                assertNull(store.dashboard.first().hash)
                assertTrue(File(context.cacheDir, "wa-snapshots").listFiles().orEmpty().isEmpty())
            }
        } finally {
            stalledTlsPeer?.close()
            BackupSchedule.cancel(context)
            val tree = store.profile()?.tree; store.disconnect(); SafPermissionManager(context).release(tree)
        }
    }

    @RequiresApi(35)
    private suspend fun verifyDataSyncTimeout(context: Context, scenario: ActivityScenario<MainActivity>, store: BackupStore, ui: UiDevice): Unit = coroutineScope {
        assertTrue("La prueba de cuota requiere targetSdk >= 35", context.applicationInfo.targetSdkVersion >= 35)
        val manager = WorkManager.getInstance(context)
        val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val component = "${context.packageName}/androidx.work.impl.foreground.SystemForegroundService"
        val foregroundLine = Regex("""\bisForeground=true\s+foregroundId=4102\s+types=0x([0-9a-fA-F]+)\b""")
        var foreground: Boolean? = null
        var workId: UUID? = null
        var lastInfos = emptyList<WorkInfo>()
        var lastHealth: Reason? = null
        var homeRequested = false
        var sawSystemTimeout = false
        var sawRestrictedHealth = false
        var stage = "encolado de la transferencia"

        fun expired(seconds: Int): Nothing {
            val work = lastInfos.joinToString { "${it.id}: state=${it.state}, stopReason=${it.stopReason}, intentos=${it.runAttemptCount}" }
            val quota = runCatching { ui.executeShellCommand("device_config get activity_manager data_sync_fgs_timeout_duration").trim() }
                .getOrDefault("no disponible")
            throw AssertionError("API 35: $seconds s esperando $stage; id=$workId; WorkInfo=[$work]; cuotaMs=$quota; " +
                "últimoDataSync=$foreground; actividad=${scenario.state}; salud=$lastHealth; timeoutSO=$sawSystemTimeout")
        }

        suspend fun dataSyncActive(): Boolean? {
            val dump = withContext(Dispatchers.IO) { ui.executeShellCommand("dumpsys -t 3 activity -a services $component") }
            val types = foregroundLine.find(dump)?.groupValues?.get(1)?.toIntOrNull(16)
            foreground = when {
                types != null -> (types and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0
                "ACTIVITY MANAGER SERVICES" in dump && "TIMEOUT" !in dump -> false
                else -> null
            }
            return foreground
        }

        val workUpdates = launch(start = CoroutineStart.UNDISPATCHED) {
            manager.getWorkInfosForUniqueWorkFlow(BackupSchedule.TRANSFER).collect { infos ->
                lastInfos = infos
                if (workId == null) workId = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }?.id
                if (homeRequested && infos.any { it.id == workId && it.stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT }) {
                    sawSystemTimeout = true
                }
            }
        }
        val healthUpdates = launch(start = CoroutineStart.UNDISPATCHED) {
            store.dashboard.collect { state ->
                lastHealth = state.reason
                if (homeRequested && state.reason == Reason.FGS_RESTRICTED) sawRestrictedHealth = true
            }
        }
        try {
            val completed = withTimeoutOrNull(90_000L) {
                BackupSchedule.now(context).await()
                stage = "WorkInfo.RUNNING y servicio foreground de tipo dataSync"
                while (workId == null || dataSyncActive() != true) delay(150L)
                stage = "app en segundo plano tras pulsar Home"
                homeRequested = true
                assertTrue("API 35: no se pudo pulsar Home para $workId", ui.pressHome())
                while (scenario.state.isAtLeast(Lifecycle.State.STARTED)) delay(100L)
                stage = "STOP_REASON_FOREGROUND_SERVICE_TIMEOUT del mismo trabajo"
                while (!sawSystemTimeout) delay(100L)
                stage = "persistencia de FGS_RESTRICTED"
                while (!sawRestrictedHealth) delay(100L)
                stage = "cierre del servicio y retirada de la notificación"
                val cleaned = withTimeoutOrNull(10_000L) {
                    while (dataSyncActive() != false || notifications.activeNotifications.any { it.id == 4102 }) delay(150L)
                    true
                }
                if (cleaned != true) expired(10)
                true
            }
            if (completed != true) expired(90)
        } finally {
            workUpdates.cancel(); healthUpdates.cancel()
        }
    }
}

private class FixtureTreePicker(private val ui: UiDevice, private val context: Context) {
    private val documents = Pattern.compile("com\\.(?:android|google\\.android)\\.documentsui")
    private fun pickerId(names: String) = By.pkg(documents).res(Pattern.compile("[^:]+:id/(?:$names)"))
    private val entries = pickerId("dir_list")
    private val roots = pickerId("roots_list")
    private val toolbar = pickerId("toolbar")

    private fun label(vararg names: String): Pattern = Pattern.compile(
        names.joinToString("|", prefix = "^\\s*(?:", postfix = ")\\s*$") { Pattern.quote(it) },
        Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
    )

    private fun entry(name: String) = By.pkg(documents).text(label(name)).hasAncestor(entries)

    private fun atFixture(): Boolean {
        val leaf = label(FIXTURE_DIR.substringAfterLast('/'))
        return ui.hasObject(pickerId("breadcrumb_text|header_title").text(leaf)) ||
            ui.hasObject(By.pkg(documents).text(leaf).hasAncestor(toolbar))
    }

    fun missing(step: String): Nothing {
        val ids = try {
            ui.findObjects(By.res(Pattern.compile("[^:]+:id/.+"))).asSequence()
                .mapNotNull { it.resourceName }.distinct().take(16).joinToString()
        } catch (_: StaleObjectException) { "ventana en transición" }
        throw AssertionError("No se encontró $step. Paquete: ${ui.currentPackageName}; IDs visibles: [$ids]")
    }

    private suspend fun waitFor(timeoutMs: Long, probe: () -> Boolean): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (true) {
                val found = try { probe() } catch (_: StaleObjectException) { false }
                if (found) break
                delay(200L)
            }
            true
        } == true

    private suspend fun await(step: String, probe: () -> Boolean) {
        if (!waitFor(30_000L, probe)) missing(step)
    }

    private fun tap(vararg selectors: BySelector): Boolean {
        val node = selectors.firstNotNullOfOrNull { ui.findObject(it) } ?: return false
        node.click()
        return true
    }

    private suspend fun click(step: String, vararg selectors: BySelector, scrollIn: BySelector? = null) {
        var nextScroll = SystemClock.uptimeMillis() + 1_500L
        var direction = Direction.DOWN
        await(step) {
            if (tap(*selectors)) return@await true
            if (scrollIn != null && SystemClock.uptimeMillis() >= nextScroll) {
                if (ui.findObject(scrollIn)?.scroll(direction, 0.6f) == false) {
                    direction = if (direction == Direction.DOWN) Direction.UP else Direction.DOWN
                }
                nextScroll = SystemClock.uptimeMillis() + 1_500L
            }
            false
        }
    }

    suspend fun select() {
        val app = context.packageName
        val choose = context.getString(R.string.choose)
        click("app: Seleccionar carpeta (pick_tree)", By.res(app, "pick_tree").enabled(true),
            By.pkg(app).text(label(context.getString(R.string.pick_tree))).enabled(true), scrollIn = By.pkg(app).scrollable(true))
        click("consentimiento de la app: $choose", By.pkg(app).text(label(choose)).enabled(true),
            By.pkg(app).res("android", "button1").enabled(true))

        await("ventana del selector de carpetas de DocumentsUI") { ui.hasObject(By.pkg(documents)) }
        if (!waitFor(3_000L, ::atFixture)) {
            if (!ui.hasObject(roots)) {
                click("DocumentsUI: menú de ubicaciones (Show roots)",
                    By.pkg(documents).desc(label("Show roots", "Open navigation drawer", "Mostrar raíces", "Mostrar ubicaciones")),
                    By.pkg(documents).clazz("android.widget.ImageButton").hasParent(toolbar))
            }
            val storage = context.getSystemService(StorageManager::class.java)
            val primaryNames = listOfNotNull(storage?.primaryStorageVolume?.getDescription(context), Build.MODEL,
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME), "Internal storage", "Internal shared storage",
                "Almacenamiento interno", "Almacenamiento interno compartido").filter { it.isNotBlank() }.distinct()
            click("DocumentsUI: almacenamiento interno primario en el menú lateral",
                By.pkg(documents).text(label(*primaryNames.toTypedArray())).hasAncestor(roots), scrollIn = roots)
            for (folder in FIXTURE_DIR.split('/')) {
                click("DocumentsUI: carpeta '$folder' en el listado", entry(folder), scrollIn = entries)
            }
            await("DocumentsUI: carpeta Databases del fixture abierta") { atFixture() || ui.hasObject(entry(FIXTURE_FILE)) }
        }
        click("DocumentsUI: Use this folder / Usar esta carpeta",
            By.pkg(documents).text(label("Use this folder", "Usar esta carpeta", "Utilizar esta carpeta")).enabled(true),
            pickerId("button1|action_menu_select").hasAncestor(pickerId("container_save")).enabled(true))
        await("DocumentsUI: ALLOW / Permitir o retorno a la app") {
            ui.currentPackageName == app || tap(
                By.pkg(documents).text(label("Allow", "Permitir", "Autorizar")).enabled(true),
                pickerId("button1").hasAncestor(pickerId("buttonPanel")).enabled(true))
        }
    }
}
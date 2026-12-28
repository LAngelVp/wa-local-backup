package dev.appmovilback.backup

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.io.File
import java.util.UUID
import java.util.regex.Pattern
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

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
        val dest = Destination.parse("https://127.0.0.1:1", UUID.randomUUID().toString(), "")
        store.configure(dest, "A".repeat(43))
        val ui = UiDevice.getInstance(instrumentation)
        fun click(selector: BySelector) = requireNotNull(ui.wait(Until.findObject(selector), 15_000L)).click()
        val positive = By.res(Pattern.compile(".+:id/button1"))
        try {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                click(By.res(context.packageName, "pick_tree").enabled(true)); click(positive)
                click(By.res(Pattern.compile(".+:id/action_menu_select"))); click(positive)
                val tree = withTimeout(20_000L) { store.dashboard.first { it.profile?.tree != null }.profile!!.tree!! }
                val uri = Uri.parse(tree)
                assertTrue(SafPermissionManager(context).persisted(uri))
                withSafSource(context, uri) { source ->
                    source.checkAccess(); assertEquals(listOf("msgstore-fixture.db.crypt15"), source.children().map { it.name })
                }
                if (Build.VERSION.SDK_INT == 35) {
                    val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    withTimeout(90_000L) { while (notifications.activeNotifications.none { it.id == 4102 }) delay(25) }
                    assertTrue(ui.pressHome())
                    withTimeout(90_000L) { store.dashboard.first { it.reason == Reason.FGS_RESTRICTED } }
                    withTimeout(30_000L) {
                        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(BackupSchedule.TRANSFER).first { infos ->
                            infos.any { it.stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT }
                        }
                    }
                    withTimeout(10_000L) { while (notifications.activeNotifications.any { it.id == 4102 }) delay(100) }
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
            BackupSchedule.cancel(context)
            val tree = store.profile()?.tree; store.disconnect(); SafPermissionManager(context).release(tree)
        }
    }
}
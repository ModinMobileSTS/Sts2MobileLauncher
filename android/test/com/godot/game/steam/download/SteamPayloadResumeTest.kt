package com.godot.game.steam.download

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.godot.game.AndroidLinuxTestShadow
import com.godot.game.PayloadManager
import com.godot.game.R
import com.godot.game.SteamAccountActivity
import com.godot.game.steam.auth.SteamAuthPreferencesShadow
import com.godot.game.steam.auth.SteamAuthStore
import com.godot.game.steam.core.SteamSettings
import com.godot.game.steam.download.Sts2SteamPayloadDownloader.Selection
import com.godot.game.steam.ui.SteamDownloadProgressPanel
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import top.apricityx.workshop.workshop.PreparedDepotManifest

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w360dp-h640dp-mdpi",
    shadows = [AndroidLinuxTestShadow::class, SteamAuthPreferencesShadow::class],
    instrumentedPackages = ["com.godot.game.steam.auth"])
@LooperMode(LooperMode.Mode.PAUSED)
class SteamPayloadResumeTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private fun downloader() = Sts2SteamPayloadDownloader(app)
    private fun depot(id: ULong = ULong.MAX_VALUE, depotId: UInt = 2868841u) =
        PreparedDepotManifest(2868840u, depotId, id, "public-beta", 0, emptyList())

    @Test fun reopenedBranchPinsTheOriginalSnapshotAndRejectsOtherWritersAndVersions() {
        val branch = Selection.forBranch("public-beta")
        val dir = downloader().prepareStagingTask(branch, listOf(depot()), 1000).use { task ->
            File(task.directory, "game.steam.part").writeText("saved range")
            task.checkpoint.record(120)
            task.checkpoint.record(321)
            assertThrows(IOException::class.java) {
                downloader().prepareStagingTask(branch, listOf(depot(2uL)), 1000).close()
            }
            task.directory
        }
        val saved = downloader().pendingDownloads().single()
        assertEquals("public-beta", saved.sourceBranch)
        assertFalse(saved.isManifest)
        assertEquals(ULong.MAX_VALUE.toString(), saved.snapshotId)
        assertEquals(321L, saved.resume!!.writtenBytes)
        assertThrows(IOException::class.java) {
            downloader().prepareStagingTask(saved, listOf(depot(2uL)), 1000).close()
        }
        downloader().prepareStagingTask(saved, listOf(depot()), 1000).use {
            assertEquals(dir, it.directory)
            assertEquals("saved range", File(it.directory, "game.steam.part").readText())
        }
        downloader().prepareStagingTask(branch, listOf(depot(2uL)), 1000).use {
            assertNotEquals(dir, it.directory)
            assertFalse(File(it.directory, "game.steam.part").exists())
        }
    }

    @Test fun manualAndListedManifestRetriesKeepTheirDistinctSourceBranches() {
        val manual = Selection.forManifest("42", "public-beta")
        val listed = Selection.fromCurrentManifest(Sts2SteamPayloadDownloader.ManifestOption("public-beta", "43", 0))
        for (selection in listOf(manual, listed)) {
            downloader().prepareStagingTask(selection, listOf(depot(selection.manifestId.toULong())), 100).use {
                it.checkpoint.record(40)
            }
        }
        val pending = downloader().pendingDownloads().associateBy { it.manifestId }
        assertEquals(setOf("42", "43"), pending.keys)
        assertEquals("", pending.getValue("42").sourceBranch)
        assertEquals("public-beta", pending.getValue("42").requestBranch)
        assertEquals("public-beta", pending.getValue("43").sourceBranch)
    }

    @Test fun cancellingAtInstallKeepsThePayloadAndSuccessfulRetryConsumesTheResumeEntry() {
        val manager = PayloadManager(app)
        val selection = Selection.forBranch("public-beta")
        val source = PayloadManager.SourceInfo("steam_depot", "Steam", 200, "")
        val control = PayloadManager.ImportControl()
        downloader().prepareStagingTask(selection, listOf(depot()), 200).use { task ->
            val root = task.directory
            val pck = ByteBuffer.allocate(152).order(ByteOrder.LITTLE_ENDIAN)
            pck.put("GDPC".toByteArray()).putLong(32, 104L)
            pck.position(104)
            pck.putInt(1).putInt(4).put("test".toByteArray())
            File(root, PayloadManager.PCK_FILE_NAME).writeBytes(pck.array())
            File(root, PayloadManager.RELEASE_INFO_FILE_NAME).writeText("""{"version":"test"}""")
            File(root, PayloadManager.ASSEMBLY_DIR_NAME).mkdirs()
            File(root, PayloadManager.STS2_DLL_PATH).writeText("assembly")
            File(root, PayloadManager.STS2_DEPS_PATH).writeText("{}")
            File(root, PayloadManager.STS2_RUNTIME_CONFIG_PATH).writeText("{}")
            task.checkpoint.record(200)
            assertThrows(IOException::class.java) {
                manager.importPayloadDirectory(root, source, { _, stage -> if (stage == "install") control.cancel() }, control)
            }
            assertTrue(control.isCancelled)
            assertArrayEquals(pck.array(), File(root, PayloadManager.PCK_FILE_NAME).readBytes())
        }
        val saved = downloader().pendingDownloads().single()
        downloader().prepareStagingTask(saved, listOf(depot()), 200).use { task ->
            val status = manager.importPayloadDirectory(task.directory, source, null, null)
            assertTrue(status.message, status.ready)
            assertEquals("assembly", File(status.gameDir, PayloadManager.STS2_DLL_PATH).readText())
            assertFalse(task.directory.exists())
        }
        assertTrue(downloader().pendingDownloads().isEmpty())
    }

    @Test fun steamCenterOffersSavedVersionAfterReopeningAndStillRequiresLogin() {
        SteamAuthStore.clear(app)
        SteamSettings.markAccountSafetyNoticeSeen(app)
        downloader().prepareStagingTask(Selection.forBranch("public-beta"), listOf(depot()), 1000).use {
            it.checkpoint.record(400)
        }
        Robolectric.buildActivity(SteamAccountActivity::class.java).use { controller ->
            val activity = controller.get()
            activity.setTheme(R.style.Theme_Sts2ExtraSettings)
            controller.setup()
            shadowOf(Looper.getMainLooper()).idle()
            val views = textViews(activity.window.decorView).filter { it.isShown }.toList()
            val label = views.single { it.text.contains(ULong.MAX_VALUE.toString()) }
            assertTrue(label.text.contains("public-beta"))
            assertTrue(label.text.contains("400"))
            val resume = views.single { it.text == activity.getString(R.string.steam_payload_resume) }
            assertTrue(resume.isEnabled && resume.performClick())
            assertTrue(ShadowDialog.getLatestDialog().isShowing)
            assertEquals(400L, downloader().pendingDownloads().single().resume!!.writtenBytes)
        }
    }

    @Test fun loginDetourRetainsExactSelectionAndDoesNotReviveDeletedCheckpoints() {
        val id = ULong.MAX_VALUE.toString()
        val manual = Selection.fromLoginRequest(app, Selection.forManifest(id, "beta").loginRequest())!!
        assertEquals(id, manual.manifestId)
        assertEquals("beta", manual.requestBranch)
        assertEquals("", manual.sourceBranch)
        val current = Selection.fromLoginRequest(app,
            Selection.fromCurrentManifest(Sts2SteamPayloadDownloader.ManifestOption("public", id, 0)).loginRequest())!!
        assertEquals(id, current.manifestId)
        assertEquals("public", current.sourceBranch)
        val root = downloader().prepareStagingTask(Selection.forBranch("public-beta"), listOf(depot()), 1000).use {
            it.checkpoint.record(400)
            it.directory
        }
        val saved = downloader().pendingDownloads().single().loginRequest()
        val restored = Selection.fromLoginRequest(app, saved)!!
        assertEquals(id, restored.snapshotId)
        assertEquals(400L, restored.resume!!.writtenBytes)
        assertTrue(root.deleteRecursively())
        assertNull(Selection.fromLoginRequest(app, saved))
    }

    @Test fun verifyingLocalBytesDoesNotGenerateAPeakNetworkRate() {
        Robolectric.buildActivity(SteamAccountActivity::class.java).use { controller ->
            val activity = controller.get()
            activity.setTheme(R.style.Theme_Sts2ExtraSettings)
            val panel = SteamDownloadProgressPanel(activity)
            panel.reset("public-beta")
            panel.update("download", 20, "", 0, 10000)
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(Duration.ofSeconds(1))
            panel.update("verify", 50, "", 5000, 10000)
            assertTrue(textViews(panel.view).any { it.text == activity.getString(R.string.steam_download_phase_verify) })
            main.idleFor(Duration.ofSeconds(1))
            panel.update("download", 60, "", 7000, 10000)
            assertFalse(textViews(panel.view).any { it.text.endsWith("B/s") })
            main.idleFor(Duration.ofSeconds(1))
            panel.update("download", 70, "", 8000, 10000)
            assertTrue(textViews(panel.view).any { it.text == "1000 B/s" })
        }
    }

    private fun textViews(root: View): Sequence<TextView> = sequence {
        if (root is TextView) yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(textViews(root.getChildAt(i)))
    }
}

package com.wultonhan.memory

import android.app.Application
import android.content.pm.PackageManager
import android.util.Log
import java.lang.ref.WeakReference
import androidx.compose.runtime.*
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.DefaultStage
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.LocalSpatialContainerRecenterManager
import com.pico.spatial.ui.platform.LocalStageImmersionManager
import com.pico.spatial.ui.platform.SpatialContainerRecenterListener
import com.pico.spatial.ui.platform.StageImmersionListener
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : SpatialLaunchActivity() {
    private val host get() = application as MemoryApplication

    // Keep the existing spatial Activity. Starting a transparent picker on
    // this stage can pause the scene without a visible documents window.
    internal fun requestGallery() {
        try {
            requestPermissions(DeviceGallery.permissions, 73)
        } catch (_: RuntimeException) {
            host.album.galleryResult()
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == 71) offerGuide()
        if (code == 73) host.album.galleryResult()
    }

    private fun offerGuide() {
        val album = host.album
        if (album.reviewStarter == null && album.path.controls.driver == null) album.guide.offer()
    }

    override fun onPostResume() {
        super.onPostResume()
        host.stageHost = WeakReference(this)
        // The replay driver ships in the local preview build only. Shell extras
        // on real headsets cannot turn a hand-tracking session into a replay.
        if (android.os.Build.HARDWARE == "ranchu" && android.os.Build.MODEL == "swan_arm64") {
            intent.getStringExtra("review_starter")?.let { id ->
                intent.removeExtra("review_starter")
                val replay = intent.getStringExtra("review_input")
                host.album.path.controls.driver = if (replay.isNullOrEmpty()) null else runCatching {
                    Class.forName("com.wultonhan.memory.ReviewGestures")
                        .getConstructor(String::class.java).newInstance(replay) as SimulatorInput
                }.getOrNull()
                host.album.reviewStarter = id
            }
        }
        // Optional. A refusal leaves system pointer events available and never
        // triggers another dialog. A later grant in Settings works on next grip.
        val prefs = getSharedPreferences("grip", MODE_PRIVATE)
        if (checkSelfPermission(HAND_PERMISSION) == PackageManager.PERMISSION_GRANTED ||
            prefs.getBoolean("asked", false)) {
            offerGuide()
            return
        }
        prefs.edit().putBoolean("asked", true).apply()
        try {
            requestPermissions(arrayOf(HAND_PERMISSION), 71)
        } catch (_: RuntimeException) {
            Log.w("MemoryStage", "Hand permission unavailable, using system gestures")
            offerGuide()
        }
    }

    override fun onPause() {
        if (host.stageHost?.get() === this) host.stageHost = null
        super.onPause()
    }
}

class MemoryApplication : Application() {
    internal var stageHost: WeakReference<MainActivity>? = null
    lateinit var album: AlbumController
        private set

    internal var world: EveningWorld? = null
        private set

    // Main-thread diagnostics read the live Stage, never an injected dial value.
    internal fun backdrop(): BackdropReadback? = world?.readback()

    override fun onCreate() {
        super.onCreate()
        album = AlbumController(this)
        launch {
            DefaultStage {
                PicoTheme {
                    val height = viewerHeight()
                    Surroundings()
                    OrbLab.Observe(this@MemoryApplication)
                    val optics = OrbLab.tuning.params
                    val hasLabAssets = remember {
                        this@MemoryApplication.assets.list("showcase")?.contains("IMG_5888.mov") == true
                    }
                    if (optics.lab == 0 || !hasLabAssets) {
                        AlbumStage(album, height)
                        CinemaWindow(album, height)
                    } else {
                        CinemaWindow(album, height, optics.showcase())
                    }
                }
            }
        }
    }

    @Composable
    private fun Surroundings() {
        // One animated backdrop drives scenery and the glass environment.
        // No dial-driven recomposition of the gallery, media or interaction.
        val manager = LocalStageImmersionManager.current
        val evening = remember(manager) { EveningWorld(manager) }
        DisposableEffect(evening) {
            world = evening
            val listener = object : StageImmersionListener {
                override fun onImmersionChanged(immersionLevel: Int) {
                    Log.d("MemoryStage", "Immersion $immersionLevel")
                }
            }
            manager.addImmersionListener(listener)
            Log.i("MemoryStage", "Progressive stage ${manager.currentImmersionLevel.intValue} " +
                "(${manager.immersionMinLevel}..${manager.immersionMaxLevel})")
            onDispose {
                manager.removeImmersionListener(listener)
                if (world === evening) world = null
                evening.close()
            }
        }
        evening.Content()
    }
}

// Stage aligns the horizontal axes with the wearer and sets y=0 at the floor.
// Sample once per alignment, then keep the scene still when the wearer moves.
@Composable
private fun viewerHeight(): Float {
    val manager = LocalSpatialContainerRecenterManager.current
    var alignment by remember { mutableIntStateOf(0) }
    var height by remember { mutableFloatStateOf(1.32f) }
    DisposableEffect(manager) {
        val listener = object : SpatialContainerRecenterListener {
            override fun onRecenter() { alignment++ }
        }
        manager.register(listener)
        onDispose { manager.unregister(listener) }
    }
    LaunchedEffect(alignment) {
        if (alignment != 0) delay(200)
        try {
            val hmd = HMDTrackingProvider()
            hmd.start()
            try {
                val sample = withTimeoutOrNull(2000) {
                    hmd.dataFlow.first { it.hmdPose.position.y in .65f..2.25f }
                }
                if (sample != null) height = sample.hmdPose.position.y
            } finally {
                hmd.stop()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("MemoryStage", "Height unavailable, keeping current alignment", e)
        }
    }
    return height
}

package com.wultonhan.memory

import android.util.Log
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import com.pico.spatial.core.annotation.ExperimentalSpatialApi
import com.pico.spatial.core.ecs.DirectionalLightComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ImageBasedLightSource
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.OpacityControllerComponent
import com.pico.spatial.core.ecs.PortalComponent
import com.pico.spatial.core.ecs.PortalWorldComponent
import com.pico.spatial.core.ecs.StageEnvironmentLightingComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.portal.PortalBackgroundMode
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.ImageBasedLightingGenerationOption
import com.pico.spatial.core.ecs.resource.Material
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicallyBasedMaterial
import com.pico.spatial.core.ecs.resource.PortalMaterial
import com.pico.spatial.core.ecs.resource.PrimitiveSphereTopology
import com.pico.spatial.core.ecs.resource.SphereOption
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.platform.StageImmersionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Stage-space scenery only. The lights, real-world background and scenery are
 * siblings. The album, the screen and all input stay outside this hierarchy. */
@OptIn(ExperimentalSpatialApi::class)
internal class EveningWorld(private val manager: StageImmersionManager) {
    private val root = Entity()
    private val scenery = root.at()
    private var portal: Entity? = null
    private var applied = -1f
    private val maps = mutableListOf<TextureResource>()

    @Composable
    fun Content() {
        val opacity = animateFloatAsState(
            BackdropFade.opacity(manager.currentImmersionLevel.intValue),
            animationSpec = tween(BackdropFade.DURATION_MS), label = "Room backdrop"
        ).value
        SpatialView(
            initial = { content, _ ->
                content.addEntity(root)
                mountBackdrop(opacity)
                loadScenery()
            },
            update = { _, _ -> blend(opacity) }
        )
    }

    fun mountBackdrop(opacity: Float) {
        if (portal == null) portal = makePortal()
        blend(opacity)
    }

    // One empty portal world provides a system-composited room behind the
    // 48 m sky, without a camera stream, extra windows or six portal passes.
    private fun makePortal(): Entity? {
        var shell: Entity? = null
        var world: Entity? = null
        return try {
            world = root.at(y = 1.5f)
            world.components.set(PortalWorldComponent())
            shell = root.at(y = 1.5f)
            shell.enabled = false
            shell.draw(MeshResource.createSphere(54f), PortalMaterial())
            shell.components.set(PortalComponent(
                targetEntity = world, doubleSide = true,
                allowClipping = false, allowEntityCrossing = false,
                backgroundMode = PortalBackgroundMode.PASSTHROUGH
            ))
            check(ready(shell)) { "Passthrough portal readback failed" }
            shell
        } catch (e: Exception) {
            Log.w("EveningWorld", "Room background unavailable, retaining system blend", e)
            shell?.let { if (it.valid) it.destroy(true) }
            world?.let { if (it.valid) it.destroy(true) }
            null
        }
    }

    private fun ready(shell: Entity): Boolean {
        val component = shell.components[PortalComponent::class.java] ?: return false
        val target = component.targetEntity?.takeIf { it.valid } ?: return false
        return target.components[PortalWorldComponent::class.java] != null &&
            shell.components[ModelComponent::class.java] != null && component.enable &&
            component.doubleSide && component.backgroundMode == PortalBackgroundMode.PASSTHROUGH
    }

    /** Main-thread render operation. Does not write to the Stage's crown state. */
    internal fun blend(requested: Float) {
        if (!root.valid || !scenery.valid) return
        val shell = portal?.takeIf { it.valid }
        val opacity = BackdropFade.resolve(requested, shell != null)
        if (opacity == applied) return
        // OpacityControllerComponent propagates through a hierarchy but
        // cannot fade PortalMaterial. Disable each unused branch explicitly.
        if (shell != null && opacity < 1f && !shell.selfEnabled) shell.enabled = true
        scenery.components.set(OpacityControllerComponent(opacity))
        if (scenery.selfEnabled != (opacity > 0f)) scenery.enabled = opacity > 0f
        if (shell != null && opacity == 1f && shell.selfEnabled) shell.enabled = false
        // Use the resolved, animated value. An aborted fade or an unavailable
        // passthrough portal must never leave a different sky in the glass.
        OrbLake.followBackdrop(opacity)
        applied = opacity
    }

    fun readback(): BackdropReadback? {
        if (!root.valid || !scenery.valid) return null
        val fade = scenery.components[OpacityControllerComponent::class.java] ?: return null
        val shell = portal?.takeIf { it.valid }
        return BackdropReadback(
            manager.currentImmersionLevel.intValue, manager.immersionMinLevel, manager.immersionMaxLevel,
            fade.opacity, scenery.selfEnabled,
            shell != null && ready(shell), shell?.selfEnabled == true,
            root.components[StageEnvironmentLightingComponent::class.java] != null
        )
    }

    fun close() {
        if (root.valid) root.destroy(true)
        maps.forEach { if (it.valid) it.close() }
        maps.clear()
    }

    private suspend fun loadScenery() {
        root.at(pitch = -43f, yaw = 28f).components.set(
            DirectionalLightComponent(Color4(1f, .81f, .62f, 1f), 820f)
        )
        val sky = unlit(Color4(.016f, .04f, .105f, 1f)).apply {
            // Looking out from the centre, we only see the sphere's back faces.
            setCullingMode(MaterialCullingMode.FRONT)
        }
        scenery.at(y = 1.5f).draw(
            MeshResource.createSphere(SphereOption(48f).setTopology(PrimitiveSphereTopology.LATLON)), sky
        )
        val floor = unlit(Color4(.06f, .042f, .045f, 1f))
        scenery.at(y = -.004f, pitch = -90f).draw(MeshResource.createPlane(4.8f, 4.8f, .08f), floor)
        scenery.lanterns()
        applyMap(VirtualScene.PANORAMA, sky)
        applyMap(VirtualScene.FLOOR, floor)
        // The small, downsampled copy avoids decoding a second 4K panorama for reflections.
        loadMap(VirtualScene.PROBE, forLighting = true) { map ->
            root.components.set(StageEnvironmentLightingComponent(ImageBasedLightSource.Single(map), 8f))
        }
    }

    private suspend fun applyMap(path: String, target: UnlitMaterial) = loadMap(path) { texture ->
        target.setBaseColorTexture(texture)
        target.setBaseColor(Color4.WHITE)
    }

    private suspend fun loadMap(path: String, forLighting: Boolean = false, bind: (TextureResource) -> Unit) {
        var pending: TextureResource? = null
        try {
            withContext(Dispatchers.IO) {
                pending = if (forLighting) TextureResource.load(path, option =
                    ImageBasedLightingGenerationOption().apply { desiredCubemapFaceSize = 64L }
                ) else TextureResource.load(path)
            }
            val texture = checkNotNull(pending)
            if (!root.valid || !texture.valid) return
            bind(texture)
            maps += texture
            pending = null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            // The backdrop's solid colour and the key light still work without the texture.
            Log.w("EveningWorld", "Could not load $path", e)
        } finally {
            pending?.let { if (it.valid) it.close() }
        }
    }
}

private fun Entity.at(
    x: Float = 0f, y: Float = 0f, z: Float = 0f, pitch: Float = 0f, yaw: Float = 0f
): Entity {
    val child = Entity()
    addChild(child)
    child.components.set(TransformComponent(
        Vector3(x, y, z), EulerAngles(pitch, yaw, 0f), Vector3(1f, 1f, 1f)
    ))
    return child
}

private fun Entity.draw(mesh: MeshResource, material: Material) {
    components.set(ModelComponent(mesh, material))
}

private fun unlit(tint: Color4) = UnlitMaterial.create(BlendingMode.OPAQUE).apply { setBaseColor(tint) }

// The pools of lamplight are baked into the timber. No per-lamp dynamic lights or shadows.
private fun Entity.lanterns() {
    val bronze = PhysicallyBasedMaterial.create(BlendingMode.OPAQUE).apply {
        setBaseColor(Color4(.37f, .16f, .062f, 1f))
        setEmissiveColor(Color4(.055f, .021f, .009f, 1f))
        setRoughness(.32f)
        setMetallic(.78f)
    }
    val glow = unlit(Color4(1f, .61f, .26f, 1f))
    val foot = MeshResource.createCylinder(height = .066f, radius = .115f)
    val wick = MeshResource.createCylinder(height = .22f, radius = .079f)
    val cap = MeshResource.createCylinder(height = .03f, radius = .108f)
    val finial = MeshResource.createSphere(.024f)
    for (x in listOf(-2.12f, 2.12f)) for (z in listOf(-2.12f, 2.12f)) {
        val light = at(x, 0f, z)
        light.at(y = .03f).draw(foot, bronze)
        light.at(y = .17f).draw(wick, glow)
        light.at(y = .28f).draw(cap, bronze)
        light.at(y = .305f).draw(finial, bronze)
    }
}

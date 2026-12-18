package com.wultonhan.memory

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ObjectAudioComponent
import com.pico.spatial.core.ecs.audio.AudioChannelLayout
import com.pico.spatial.core.ecs.audio.AudioFormat
import com.pico.spatial.core.ecs.audio.AudioPlayerController
import com.pico.spatial.core.ecs.audio.AudioStreamConfig
import com.pico.spatial.core.ecs.audio.AudioStreamPlayerController
import com.pico.spatial.core.ecs.audio.DistanceAttenuationMode
import com.pico.spatial.core.ecs.resource.AudioResource
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One native point source on the moving glass, never on the camera-facing poster. */
internal class OrbAudio(
    private val scope: CoroutineScope,
    context: Context? = null,
    private val testMuted: Boolean = false,
) : Closeable {
    private val app = context?.applicationContext
    private enum class Clip(val path: String) {
        PICK("audio/pinch.wav"), DING("audio/ding.wav"),
        STRIKE("audio/strike.wav"), TAP("audio/tap.wav"),
        ROLL_A("audio/roll_a.wav"), ROLL_B("audio/roll_b.wav"), TURN("audio/roll_turn.wav"),
        SHOWCASE("showcase/IMG_5888-orb.wav"),
    }

    private val clips = mutableMapOf<Clip, AudioResource>()
    private val tails = mutableMapOf<Clip, AudioPlayerController>()
    private var held: Entity? = null
    private var closed = false
    private var playing: AudioPlayerController? = null
    private var streaming: AudioStreamPlayerController? = null
    private var soundtrack: Job? = null
    private var source: String? = null
    private var clockOffsetMs = 0L

    private fun launchSound(block: suspend () -> Unit) = scope.launch {
        try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            // A provider exception may contain a private file name or URI.
            val frame = error.stackTrace.firstOrNull()
            Log.w(TAG, "Spatial audio unavailable: ${error.javaClass.simpleName} at $frame")
        }
    }

    // Retain the resources across grabs. No APK or provider I/O on the scene thread.
    private val loading = launchSound {
        for (clip in Clip.entries) {
            var pending: AudioResource? = null
            try {
                withContext(Dispatchers.IO) {
                    if (clip != Clip.SHOWCASE || app == null ||
                        app.assets.list("showcase")?.contains("IMG_5888-orb.wav") == true
                    ) {
                        pending = AudioResource.load("orb-${clip.name}", "asset://${clip.path}", LoadType.FROM_ASSETS)
                    }
                }
                val resource = pending ?: continue
                if (resource.valid && !closed) {
                    // A ball can be destroyed on import or scroll. Keep the shared clip
                    // alive across emitters until this scene's OrbAudio.close().
                    resource.toGlobal()
                    clips[clip] = resource
                    pending = null
                } else if (!closed) {
                    Log.w(TAG, "${clip.name} resource unavailable")
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "${clip.name} preload failed: ${error.javaClass.simpleName}")
            } finally {
                pending?.close()
            }
        }
    }

    private fun attach(root: Entity) {
        if (root.components[ObjectAudioComponent::class.java] == null) {
            root.components.set(ObjectAudioComponent(
                volume = if (testMuted) 0f else .9f,
                distanceAttenuationMode = DistanceAttenuationMode.INVERSE_SQUARED,
                soundRadiusLevel = OrbGeometry.RADIUS,
                reverbVolume = .07f,
            ))
        }
    }

    fun grab(root: Entity, indirect: Boolean) {
        if (closed) return
        // A re-grip of the pinned glass keeps the same playing stream.
        if (root !== held) release()
        held = root
        // A remote grab is silent in flight. Only the catch rings.
        if (!indirect) cue(root, Clip.PICK)
    }

    fun arrive(root: Entity) {
        if (!closed && root === held) cue(root, Clip.DING)
    }

    fun contact(root: Entity, lighter: Boolean = false) {
        if (!closed && root.valid) cue(root, if (lighter) Clip.TAP else Clip.STRIKE)
    }

    private var nextRoll = Clip.ROLL_A
    fun roll(root: Entity, bend: Boolean, gain: Float) {
        if (closed || !root.valid) return
        val sound = if (bend) Clip.TURN else nextRoll
        if (!bend) nextRoll = if (nextRoll == Clip.ROLL_A) Clip.ROLL_B else Clip.ROLL_A
        cue(root, sound, gain)
    }

    private fun cue(root: Entity, clip: Clip, gain: Float = 1f) {
        val at = SystemClock.elapsedRealtime()
        launchSound {
            if (clip !in clips) loading.join()
            if (closed || !root.valid || ((clip == Clip.PICK || clip == Clip.DING) && held !== root) ||
                SystemClock.elapsedRealtime() - at > 140) return@launchSound
            val resource = clips[clip] ?: return@launchSound
            attach(root)
            // PICO caches the controller per entity/resource. Retire a repeated cue first,
            // so its old delayed cleanup cannot cut off the new attack on a quick re-grab.
            tails.remove(clip)?.finish()
            val player = root.prepareAudio(resource)
            tails[clip] = player
            try {
                // Change only this cue, never the movie stream sharing its emitter.
                if (!player.valid || !player.setVolume(if (testMuted) 0f else gain) || !player.play()) return@launchSound
                // Let the short echo play out even when the hand opens immediately.
                delay(player.getDuration().takeIf { it in 1..2000 }?.plus(100) ?: 1200)
            } finally {
                if (tails.remove(clip, player)) player.finish()
            }
        }
    }

    /** Feed the preview's media clock on the first visible frame and periodically thereafter. */
    fun movie(root: Entity, item: MemoryItem, positionMs: Long) {
        if (closed || root !== held || item.isPhoto || item.missing) return
        val demo = item.builtin && (item.source == AppleShowcase.source("IMG_5888.mov") ||
            item.source == AppleShowcase.source("IMG_5888-preview.mp4"))
        val offset = positionMs.coerceAtLeast(0) - SystemClock.elapsedRealtime()
        if (source == item.source) {
            if (demo) {
                clockOffsetMs = offset
                runCatching { playing?.sync() }
                return
            }
            // Restart the imported audio decoder only on a seek or loop, never every tick.
            if (abs(offset - clockOffsetMs) <= 180) return
        }
        stopMovie()
        clockOffsetMs = offset
        source = item.source
        soundtrack = launchSound {
            if (demo) {
                loading.join()
                val clip = clips[Clip.SHOWCASE] ?: return@launchSound
                attach(root)
                val player = root.prepareAudio(clip)
                playing = player
                if (!player.valid || (testMuted && !player.setVolume(0f))) return@launchSound
                player.setLoop(true)
                if (player.play()) player.sync(first = true)
            } else {
                app?.let { playImport(it, root, item.source, offset) }
            }
        }
    }

    private fun AudioPlayerController.sync(first: Boolean = false) {
        val duration = getDuration()
        if (duration <= 0) return
        val target = (SystemClock.elapsedRealtime() + clockOffsetMs).coerceAtLeast(0) % duration
        val delta = abs(getCurrentPosition() - target)
        if (first && target > 20 || minOf(delta, duration - delta) > 150) seekTo(target)
    }

    private fun AudioPlayerController.finish() {
        runCatching { if (valid) stop() }
        runCatching { close() }
    }

    fun stopMovie() {
        // Silence any buffered PCM before the wall restores embedded sound.
        // Let the writer finish its current write before releasing the stream.
        runCatching { streaming?.setVolume(0f) }
        soundtrack?.cancel()
        soundtrack = null
        streaming = null
        playing?.finish()
        playing = null
        source = null
    }

    fun release() {
        held = null
        stopMovie()
    }

    override fun close() {
        closed = true
        release()
        loading.cancel()
        tails.values.forEach { it.finish() }
        tails.clear()
        clips.values.forEach { runCatching { it.close() } }
        clips.clear()
    }

    /** Instrumentation can verify the bound native player without requiring audible playback. */
    fun verified(root: Entity, cue: String? = null): Boolean = runCatching {
        val emitter = root.components[ObjectAudioComponent::class.java] ?: return false
        if (emitter.distanceAttenuationMode != DistanceAttenuationMode.INVERSE_SQUARED ||
            abs(emitter.soundRadiusLevel - OrbGeometry.RADIUS) > .0001f) return false
        if (cue == null) streaming?.let {
            return it.valid && it.entity?.id == root.id && it.isPlaying() && it.getStreamPosition() > 0
        }
        val player = when {
            cue != null -> tails[Clip.entries.first { it.path == "audio/$cue.wav" }]
            source != null -> playing
            else -> tails.values.lastOrNull()
        }
        if (player == null || !player.valid || player.entity?.id != root.id) return false
        val duration = player.getDuration()
        val position = player.getCurrentPosition()
        val active = player.isPlaying()
        Log.i(TAG, "Object audio duration=$duration position=$position playing=$active")
        active && duration > 0 && position >= 0 && (!testMuted || player.getVolume() == 0f)
    }.getOrDefault(false)

    /** Prepare the native stream on the scene thread. Only its PCM writer runs off-thread. */
    private suspend fun playImport(context: Context, root: Entity, path: String, offset: Long) {
        var player: AudioStreamPlayerController? = null
        val track = MonoTrack(offset) { rate ->
            withContext(Dispatchers.Main.immediate) {
                currentCoroutineContext().ensureActive()
                attach(root)
                root.prepareAudioStream(AudioStreamConfig(
                    channelLayout = AudioChannelLayout.OUTPUT_LAYOUT_MONO,
                    audioFormat = AudioFormat(sampleRate = rate)
                )).also {
                    player = it
                    streaming = it
                    check(it.valid && it.setVolume(if (testMuted) 0f else .72f) && it.play())
                }
            }
        }
        try {
            withContext(Dispatchers.IO) { track.play(context, path) }
        } finally {
            if (streaming === player) streaming = null
            player?.let {
                runCatching { if (it.valid) it.stop() }
                runCatching { it.close() }
            }
        }
    }

    private companion object {
        const val TAG = "MemoryAudio"
    }
}


/** MP4/MOV aren't PICO audio resources. Decode only the sound track of a held import.
 * Stream mono PCM to the moving emitter with a small lead over the picture clock.
 * No duplicate video decoder, whole-film allocation, or copy of private media on disk. */
private class MonoTrack(
    private val offsetMs: Long,
    private val openStream: suspend (rate: Int) -> AudioStreamPlayerController,
) {
    private var rate = 0
    private var channels = 0
    private var mono = ByteBuffer.allocateDirect(8192).order(ByteOrder.LITTLE_ENDIAN)
    private var output: AudioStreamPlayerController? = null

    private val playheadMs get() = (SystemClock.elapsedRealtime() + offsetMs).coerceAtLeast(0)

    suspend fun play(context: Context, path: String) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            openMemoryAsset(context, path).use {
                extractor.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return
            extractor.selectTrack(track)
            extractor.seekTo(playheadMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val input = extractor.getTrackFormat(track)
            codec = MediaCodec.createDecoderByType(checkNotNull(input.getString(MediaFormat.KEY_MIME)))
            codec.configure(input, null, null, 0)
            codec.start()
            decode(extractor, codec)
            delay(140) // drain the last short packet
        } finally {
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    private suspend fun decode(extractor: MediaExtractor, decoder: MediaCodec) {
        var ended = false
        val info = MediaCodec.BufferInfo()
        while (true) {
            currentCoroutineContext().ensureActive()
            val slot = if (ended) -1 else decoder.dequeueInputBuffer(0)
            if (slot >= 0) {
                val size = extractor.readSampleData(checkNotNull(decoder.getInputBuffer(slot)), 0)
                if (size < 0) {
                    decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    ended = true
                } else {
                    decoder.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
            val index = decoder.dequeueOutputBuffer(info, 5000L)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = decoder.outputFormat
                val pcm = android.media.AudioFormat.ENCODING_PCM_16BIT
                require(format.getInteger(MediaFormat.KEY_PCM_ENCODING, pcm) == pcm)
                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                require(channels in 1..16 && sampleRate in 8000..192000)
                require(output == null || rate == sampleRate)
                rate = sampleRate
            }
            if (index < 0) continue
            try {
                if (info.size > 0 && channels > 0) {
                    write(checkNotNull(decoder.getOutputBuffer(index)), info)
                }
            } finally {
                decoder.releaseOutputBuffer(index, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        }
    }

    private suspend fun write(pcm: ByteBuffer, info: MediaCodec.BufferInfo) {
        val stream = output ?: openStream(rate).also { output = it }
        val frames = info.size / (channels * 2)
        val lead = info.presentationTimeUs / 1000 - playheadMs
        if (lead > 65) delay(lead - 65)
        val skip = ((-lead).coerceAtLeast(0) * rate / 1000).coerceAtMost(frames.toLong()).toInt()
        if (skip >= frames) return
        pcm.order(ByteOrder.LITTLE_ENDIAN).position(info.offset + skip * channels * 2)
        if (mono.capacity() < frames * 2) {
            mono = ByteBuffer.allocateDirect(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        }
        mono.clear()
        repeat(frames - skip) {
            var sum = 0
            repeat(channels) { sum += pcm.short }
            mono.putShort((sum / channels).toShort())
        }
        mono.flip()
        while (mono.hasRemaining()) {
            currentCoroutineContext().ensureActive()
            val written = stream.writeStreamData(mono.slice(), mono.remaining() / 2, false)
            when {
                written > 0 -> mono.position(mono.position() + written.toInt() * 2)
                written == 0L || written == -11L -> delay(4) // FIFO full / EAGAIN
                else -> error("Audio stream rejected PCM")
            }
        }
    }
}

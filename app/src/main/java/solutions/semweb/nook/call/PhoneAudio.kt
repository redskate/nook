package solutions.semweb.nook.call

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.reportException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Microphone and earpiece at the same time.
 *
 *   microphone -> AMR -> onPacket
 *   play()     -> PCM -> JitterBuffer -> earpiece
 */
class PhoneAudio(private val context: Context) : CallAudio {

    companion object {
        private const val TAG = "PhoneAudio"
        private const val FRAME_BYTES = VoicePacket.FRAME_SAMPLES * 2
    }

    @Volatile private var running = false
    @Volatile private var muted = false
    @Volatile private var waiting = false
    @Volatile private var wantedMode = VoiceMode.NORMAL
    @Volatile private var tap: CallTap? = null
    private val received = ArrayBlockingQueue<ByteArray>(100)
    private val jitter = JitterBuffer()
    private val beeps = BeepMixer()
    private val threads = ArrayList<Thread>()

    override fun setMuted(muted: Boolean) {
        this.muted = muted
    }

    override fun play(packet: ByteArray) {
        received.offer(packet)
    }

    override fun setWaiting(waiting: Boolean) {
        this.waiting = waiting
    }

    override fun setMode(mode: VoiceMode) {
        wantedMode = mode
    }

    override fun setTap(tap: CallTap?) {
        this.tap = tap
    }

    override fun beep(better: Boolean) = beeps.request(better)

    override fun start(onPacket: (ByteArray) -> Unit, onError: () -> Unit) {
        running = true
        threads += worker("nook-call-mic", onError) { recordAndEncode(onPacket) }
        threads += worker("nook-call-decode", onError) { decode() }
        threads += worker("nook-call-play", onError) { playOut() }
    }

    override fun stop() {
        running = false
        threads.forEach { it.join(500) }
        threads.clear()
    }

    private fun worker(name: String, onError: () -> Unit, work: () -> Unit) = thread(name = name) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            work()
        } catch (e: Exception) {
            LogUtils.e(context, TAG, "$name: ${e.message}")
            if (running) {
                reportException(TAG, context, e)
                onError()
            }
        }
    }

    // ---------- microphone ----------

    @SuppressLint("MissingPermission")      // checked before the call starts
    private fun recordAndEncode(onPacket: (ByteArray) -> Unit) {
        val minimum = AudioRecord.getMinBufferSize(
            VoicePacket.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // VOICE_COMMUNICATION: Android removes the echo of the loudspeaker
        val microphone = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, VoicePacket.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, FRAME_BYTES * 12))
        var echo: AcousticEchoCanceler? = null
        var noise: NoiseSuppressor? = null
        var encoder: VoiceEncoder? = null
        try {
            check(microphone.state == AudioRecord.STATE_INITIALIZED) { "Microphone not available" }
            if (AcousticEchoCanceler.isAvailable()) {
                echo = AcousticEchoCanceler.create(microphone.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noise = NoiseSuppressor.create(microphone.audioSessionId)?.apply { enabled = true }
            }

            var used = wantedMode
            encoder = VoiceEncoder(used)
            microphone.startRecording()
            check(microphone.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone in use" }

            val pcm = ByteArray(FRAME_BYTES)
            val packet = ByteArrayOutputStream()
            var framesInPacket = 0

            while (running) {
                var filled = 0
                while (running && filled < FRAME_BYTES) {
                    val read = microphone.read(pcm, filled, FRAME_BYTES - filled)
                    check(read >= 0) { "Microphone error $read" }
                    filled += read
                }
                val wanted = wantedMode
                if (wanted != used) {
                    // The old voice stays if this phone cannot do the other one
                    val other = try {
                        VoiceEncoder(wanted)
                    } catch (e: Exception) {
                        LogUtils.w(context, TAG, "No encoder for $wanted: ${e.message}")
                        null
                    }
                    used = wanted
                    if (other != null) {
                        // What is ready leaves now: a packet has only one kind of voice
                        if (framesInPacket > 0) onPacket(packet.toByteArray())
                        packet.reset()
                        framesInPacket = 0
                        encoder?.release()
                        encoder = other
                    }
                }

                // Muted: silence is sent, encrypted like the voice
                if (muted || waiting) pcm.fill(0)
                tap?.spoken(pcm.toSamples())

                val current = encoder ?: break
                for (frame in current.encode(pcm)) {
                    if (framesInPacket == 0) packet.write(VoicePacket.begin(current.kind))
                    packet.write(frame)
                    if (++framesInPacket >= current.framesPerPacket) {
                        onPacket(packet.toByteArray())
                        packet.reset()
                        framesInPacket = 0
                    }
                }
            }
            microphone.stop()
        } finally {
            echo?.release()
            noise?.release()
            microphone.release()
            encoder?.release()
        }
    }

    // ---------- earpiece ----------

    private class Decoder(kind: AmrKind) {
        private val half = if (kind == AmrKind.NARROW) HalfRate() else null
        private val codec = MediaCodec.createDecoderByType(kind.mime)
        private var frameNumber = 0L

        init {
            try {
                codec.configure(MediaFormat.createAudioFormat(kind.mime, kind.sampleRate, 1), null, null, 0)
                codec.start()
            } catch (e: Exception) {
                codec.release()
                throw e
            }
        }

        /** Always 16 kHz */
        fun decode(frame: ByteArray, onSound: (ShortArray) -> Unit) {
            codec.exchange(frame, frameNumber++ * 20_000) { pcm ->
                val samples = pcm.toSamples()
                onSound(half?.up(samples) ?: samples)
            }
        }

        fun release() = codec.release()
    }

    private fun decode() {
        val decoders = HashMap<AmrKind, Decoder>()
        try {
            var samples = ShortArray(VoicePacket.FRAME_SAMPLES)
            var filled = 0

            while (running) {
                val packet = received.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val decoder = VoicePacket.kindOf(packet).let { kind -> decoders.getOrPut(kind) { Decoder(kind) } }
                val frames = VoicePacket.frames(packet)
                jitter.expect(frames.size)
                for (frame in frames) decoder.decode(frame) { sound ->
                    for (sample in sound) {
                        samples[filled++] = sample
                        if (filled == samples.size) {
                            jitter.put(samples)
                            samples = ShortArray(VoicePacket.FRAME_SAMPLES)
                            filled = 0
                        }
                    }
                }
            }
        } finally {
            decoders.values.forEach { it.release() }
        }
    }

    private fun playOut() {
        val minimum = AudioTrack.getMinBufferSize(
            VoicePacket.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(VoicePacket.SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(minimum, FRAME_BYTES * 2))
            .build()
        try {
            val silence = ShortArray(VoicePacket.FRAME_SAMPLES)
            track.play()
            // write() waits for the earpiece: this gives the rhythm of 20 ms
            while (running) {
                val voice = jitter.next()
                tap?.heard(voice)
                val frame = beeps.mix(voice).takeUnless { waiting } ?: silence
                val written = track.write(frame, 0, VoicePacket.FRAME_SAMPLES)
                check(written >= 0) { "Earpiece error $written" }
            }
        } finally {
            track.release()
        }
    }
}

/** From 20 ms of the microphone to frames */
internal class VoiceEncoder(mode: VoiceMode) {
    val kind = mode.kind
    val framesPerPacket = mode.framesPerPacket
    private val half = if (kind == AmrKind.NARROW) HalfRate() else null
    private val codec = MediaCodec.createEncoderByType(kind.mime)
    private var frameNumber = 0L

    init {
        try {
            val format = MediaFormat.createAudioFormat(kind.mime, kind.sampleRate, 1)
            format.setInteger(MediaFormat.KEY_BIT_RATE, mode.bitRate)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    fun encode(pcm: ByteArray): List<ByteArray> {
        val input = if (half == null) pcm else half.down(pcm.toSamples()).toBytes()
        val frames = ArrayList<ByteArray>(2)
        codec.exchange(input, frameNumber++ * 20_000) { frames += kind.split(it) }
        return frames
    }

    fun release() = codec.release()
}

private fun ByteArray.toSamples(): ShortArray =
    ShortArray(size / 2).also { ByteBuffer.wrap(this).order(ByteOrder.nativeOrder()).asShortBuffer().get(it) }

internal fun ShortArray.toBytes(): ByteArray =
    ByteArray(size * 2).also { ByteBuffer.wrap(it).order(ByteOrder.nativeOrder()).asShortBuffer().put(this) }

/** Gives one frame to the codec and takes everything that is ready */
private inline fun MediaCodec.exchange(input: ByteArray, timeUs: Long, onOutput: (ByteArray) -> Unit) {
    val inputIndex = dequeueInputBuffer(20_000L)
    if (inputIndex >= 0) {
        getInputBuffer(inputIndex)!!.apply { clear(); put(input) }
        queueInputBuffer(inputIndex, 0, input.size, timeUs, 0)
    }
    val info = MediaCodec.BufferInfo()
    while (true) {
        val outputIndex = dequeueOutputBuffer(info, 0)
        if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
        if (outputIndex < 0) return
        val output = ByteArray(info.size)
        getOutputBuffer(outputIndex)!!.apply { position(info.offset); get(output) }
        releaseOutputBuffer(outputIndex, false)
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) onOutput(output)
    }
}

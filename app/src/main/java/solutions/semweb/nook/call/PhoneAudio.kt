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
 *   microphone -> AMR-WB -> onPacket
 *   play()     -> PCM    -> JitterBuffer -> earpiece
 */
class PhoneAudio(private val context: Context) : CallAudio {

    companion object {
        private const val TAG = "PhoneAudio"
        private const val FRAME_BYTES = AmrWb.FRAME_SAMPLES * 2
        private const val CODEC_WAIT_US = 20_000L
    }

    @Volatile private var running = false
    @Volatile private var muted = false
    @Volatile private var waiting = false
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
            AmrWb.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // VOICE_COMMUNICATION: Android removes the echo of the loudspeaker
        val microphone = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, AmrWb.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, FRAME_BYTES * 6))
        var echo: AcousticEchoCanceler? = null
        var noise: NoiseSuppressor? = null
        var encoder: MediaCodec? = null
        try {
            check(microphone.state == AudioRecord.STATE_INITIALIZED) { "Microphone not available" }
            if (AcousticEchoCanceler.isAvailable()) {
                echo = AcousticEchoCanceler.create(microphone.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noise = NoiseSuppressor.create(microphone.audioSessionId)?.apply { enabled = true }
            }

            val format = MediaFormat.createAudioFormat(AmrWb.MIME, AmrWb.SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, AmrWb.BIT_RATE)
            }
            val codec = MediaCodec.createEncoderByType(AmrWb.MIME)
            encoder = codec
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            microphone.startRecording()
            check(microphone.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone in use" }

            val pcm = ByteArray(FRAME_BYTES)
            val packet = ByteArrayOutputStream()
            var framesInPacket = 0
            var frameNumber = 0L

            while (running) {
                var filled = 0
                while (running && filled < FRAME_BYTES) {
                    val read = microphone.read(pcm, filled, FRAME_BYTES - filled)
                    check(read >= 0) { "Microphone error $read" }
                    filled += read
                }
                // Muted: silence is sent, encrypted like the voice
                if (muted || waiting) pcm.fill(0)

                codec.exchange(pcm, frameNumber++ * 20_000) { encoded ->
                    for (frame in AmrWb.split(encoded)) {
                        packet.write(frame)
                        if (++framesInPacket == AmrWb.FRAMES_PER_PACKET) {
                            onPacket(packet.toByteArray())
                            packet.reset()
                            framesInPacket = 0
                        }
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

    private fun decode() {
        val codec = MediaCodec.createDecoderByType(AmrWb.MIME)
        try {
            codec.configure(MediaFormat.createAudioFormat(AmrWb.MIME, AmrWb.SAMPLE_RATE, 1), null, null, 0)
            codec.start()
            var frameNumber = 0L
            var samples = ShortArray(AmrWb.FRAME_SAMPLES)
            var filled = 0

            while (running) {
                val packet = received.poll(200, TimeUnit.MILLISECONDS) ?: continue
                for (frame in AmrWb.split(packet)) {
                    codec.exchange(frame, frameNumber++ * 20_000) { pcm ->
                        val decoded = ByteBuffer.wrap(pcm).order(ByteOrder.nativeOrder()).asShortBuffer()
                        while (decoded.hasRemaining()) {
                            samples[filled++] = decoded.get()
                            if (filled == samples.size) {
                                jitter.put(samples)
                                samples = ShortArray(AmrWb.FRAME_SAMPLES)
                                filled = 0
                            }
                        }
                    }
                }
            }
        } finally {
            codec.release()
        }
    }

    private fun playOut() {
        val minimum = AudioTrack.getMinBufferSize(
            AmrWb.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(AmrWb.SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(minimum, FRAME_BYTES * 2))
            .build()
        try {
            val silence = ShortArray(AmrWb.FRAME_SAMPLES)
            track.play()
            // write() waits for the earpiece: this gives the rhythm of 20 ms
            while (running) {
                val frame = beeps.mix(jitter.next()).takeUnless { waiting } ?: silence
                val written = track.write(frame, 0, AmrWb.FRAME_SAMPLES)
                check(written >= 0) { "Earpiece error $written" }
            }
        } finally {
            track.release()
        }
    }

    /** Gives one frame to the codec and takes everything that is ready */
    private inline fun MediaCodec.exchange(input: ByteArray, timeUs: Long, onOutput: (ByteArray) -> Unit) {
        val inputIndex = dequeueInputBuffer(CODEC_WAIT_US)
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
}

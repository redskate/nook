package solutions.semweb.nook.call

import android.content.Context
import solutions.semweb.nook.LogUtils
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** Hears a call from inside, 20 ms at a time. Must be quick: the call does not wait. */
interface CallTap {
    fun spoken(samples: ShortArray)
    /** @param samples null: nothing has arrived. The rhythm of the recording comes from here. */
    fun heard(samples: ShortArray?)
}

/** Puts the two voices together: they come from two threads, each with its own rhythm */
class VoiceMixer {
    private companion object {
        const val MOST_WAITING = 10                     // 200 ms: more would be an echo
    }

    private val spoken = ArrayBlockingQueue<ShortArray>(50)

    fun spoken(samples: ShortArray) {
        while (spoken.size >= MOST_WAITING) spoken.poll()
        spoken.offer(samples)
    }

    fun mix(heard: ShortArray?): ShortArray {
        val own = spoken.poll()
        return ShortArray(VoicePacket.FRAME_SAMPLES) { i ->
            val sum = (own?.getOrNull(i)?.toInt() ?: 0) + (heard?.getOrNull(i)?.toInt() ?: 0)
            sum.coerceIn(-32768, 32767).toShort()
        }
    }
}

/**
 * Records a call, both voices together, in the HD quality of the telephone networks: 11 MB for one hour.
 * On the disk it is encrypted from the first second, with a key that exists only in the memory: if NooK is
 * killed nobody can read the rest. Afterwards it becomes a document of the chat, see RecordedCalls.
 */
class CallRecorder(private val context: Context) : CallTap {

    companion object {
        private const val TAG = "CallRecorder"
        private const val PREFIX = "recording_"
        private val HEADER = "#!AMR-WB\n".toByteArray()     // of a file .amr
        private const val WAITING_FRAMES = 500              // 10 s, if the disk is slow
    }

    private val mixer = VoiceMixer()
    private val waiting = ArrayBlockingQueue<ShortArray>(WAITING_FRAMES)
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
    private val startVector = IvParameterSpec(ByteArray(16).also { SecureRandom().nextBytes(it) })
    private val file = File(context.cacheDir, PREFIX + System.currentTimeMillis())
    @Volatile private var running = true
    private var frames = 0L

    var length = 0L
        private set
    val seconds: Long get() = frames * VoicePacket.FRAME_MS / 1000

    private val worker: Thread

    init {
        // Without their key they are of no use
        context.cacheDir.listFiles()?.filter { it.name.startsWith(PREFIX) }?.forEach { it.delete() }
        worker = thread(name = "nook-call-record") {
            try {
                write()
            } catch (e: Exception) {
                LogUtils.e(context, TAG, "Recording interrupted: ${e.message}")     // what is there remains
            }
        }
    }

    override fun spoken(samples: ShortArray) = mixer.spoken(samples)

    override fun heard(samples: ShortArray?) {
        if (running) waiting.offer(mixer.mix(samples))
    }

    private fun cipher(mode: Int) = Cipher.getInstance("AES/CTR/NoPadding").apply { init(mode, key, startVector) }

    private fun write() {
        val encoder = VoiceEncoder(VoiceMode.NORMAL)
        try {
            CipherOutputStream(BufferedOutputStream(FileOutputStream(file)), cipher(Cipher.ENCRYPT_MODE)).use { output ->
                output.write(HEADER)
                length = HEADER.size.toLong()
                while (running || waiting.isNotEmpty()) {
                    val sound = waiting.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    for (frame in encoder.encode(sound.toBytes())) {
                        output.write(frame)
                        length += frame.size
                        frames++
                    }
                }
            }
        } finally {
            encoder.release()
        }
    }

    /** Waits until everything is written. Not on the main thread. */
    fun finish() {
        running = false
        worker.join(15_000)
    }

    @Throws(IOException::class)
    fun read(): InputStream = CipherInputStream(file.inputStream().buffered(), cipher(Cipher.DECRYPT_MODE))

    fun delete() {
        file.delete()
    }
}

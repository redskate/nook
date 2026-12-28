package solutions.semweb.nook.chat

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.R
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Shows a text file of the chat inside NooK, without ever writing it to disk in clear.
 * The decrypted bytes are read in memory from the chat file and shown read-only.
 * Screenshots follow the general NooK setting (BaseActivity); the text stays selectable,
 * so it can be copied.
 */
class TextViewerActivity : BaseActivity() {

    companion object {
        private const val EXTRA_ID = "text_in_memory"
        private const val EXTRA_NAME = "text_name"
        private const val MAX_BYTES = 4 * 1024 * 1024   // show up to 4 MB; bigger is truncated

        /** Files that must not be written to disk in clear: kept only in memory */
        private val inMemory = ConcurrentHashMap<String, ChatFile>()

        fun open(context: Context, name: String, file: ChatFile) {
            val id = UUID.randomUUID().toString()
            inMemory[id] = file
            context.startActivity(
                Intent(context, TextViewerActivity::class.java)
                    .putExtra(EXTRA_ID, id)
                    .putExtra(EXTRA_NAME, name)
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_text_viewer)
        findViewById<ImageButton>(R.id.close_button).setOnClickListener { finish() }
        findViewById<TextView>(R.id.text_viewer_title).text = intent.getStringExtra(EXTRA_NAME) ?: ""
        val body = findViewById<TextView>(R.id.text_viewer_body)

        val file = intent.getStringExtra(EXTRA_ID)?.let { inMemory[it] }
        if (file == null) {
            Toast.makeText(this, R.string.text_not_showable, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        Thread {
            val shown = readText(file)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (shown == null) {
                    Toast.makeText(this, R.string.text_not_showable, Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    body.text = shown
                }
            }
        }.start()
    }

    /** Reads up to MAX_BYTES from the decrypted stream and decodes it as UTF-8 (lenient). */
    private fun readText(file: ChatFile): String? = try {
        val out = ByteArrayOutputStream()
        file.input().use { input ->
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (total < MAX_BYTES) {
                val read = input.read(buffer, 0, minOf(buffer.size, MAX_BYTES - total))
                if (read < 0) break
                out.write(buffer, 0, read)
                total += read
            }
        }
        var bytes = out.toByteArray()
        // Drop a UTF-8 BOM if present
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            bytes = bytes.copyOfRange(3, bytes.size)
        }
        val text = String(bytes, Charsets.UTF_8)
        if (file.length > MAX_BYTES) "$text\n\n…" else text
    } catch (e: Exception) {
        null
    }

    override fun onDestroy() {
        if (isFinishing) intent.getStringExtra(EXTRA_ID)?.let { inMemory.remove(it) }
        super.onDestroy()
    }
}

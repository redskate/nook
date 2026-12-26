package solutions.semweb.nook.chat

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.ImageButton
import android.widget.Toast
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.R
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Shows a photo of the chat on the whole screen, inside NooK */
class ImageViewerActivity : BaseActivity() {

    companion object {
        private const val EXTRA_MEMORY = "image_in_memory"
        private const val WANTED_SIDE = 2048f

        /** Photos that must not be written to disk in clear */
        private val inMemory = ConcurrentHashMap<String, PreviewSource>()

        fun open(context: Context, photo: PreviewSource) {
            val id = UUID.randomUUID().toString()
            inMemory[id] = photo
            context.startActivity(Intent(context, ImageViewerActivity::class.java).putExtra(EXTRA_MEMORY, id))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_image_viewer)
        findViewById<ImageButton>(R.id.close_button).setOnClickListener { finish() }

        val source = intent.getStringExtra(EXTRA_MEMORY)?.let { inMemory[it] }
        val view = findViewById<ZoomImageView>(R.id.image_viewer)

        Thread {
            // Turned the right way, and not bigger than needed
            val photo = source?.size()?.let { (width, height) ->
                val scale = minOf(1f, WANTED_SIDE / maxOf(width, height))
                source.decode((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (photo != null) {
                    view.setPhoto(photo)
                } else {
                    Toast.makeText(this, R.string.photo_not_showable, Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }.start()
    }

    override fun onDestroy() {
        if (isFinishing) intent.getStringExtra(EXTRA_MEMORY)?.let { inMemory.remove(it) }
        super.onDestroy()
    }
}

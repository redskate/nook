package solutions.semweb.nook.video

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.chat.ChatFile

/** Shows a video of the chat on the whole screen, inside NooK: no other app sees it */
class VideoPlayerActivity : BaseActivity() {

    companion object {
        private const val EXTRA_TICKET = "ticket"

        fun intent(context: Context, file: ChatFile): Intent =
            Intent(context, VideoPlayerActivity::class.java).putExtra(EXTRA_TICKET, ChatFile.handOver(file))
    }

    private lateinit var player: ChatVideoView
    private var position = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_video_player)
        useWholeScreen()
        position = savedInstanceState?.getInt("position") ?: 0

        findViewById<ImageButton>(R.id.video_close).setOnClickListener { finish() }
        player = findViewById(R.id.video_player)
        player.onError = {
            Toast.makeText(this, R.string.video_not_playable, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    /** Also under the bars of Android: they come back for a moment by swiping from the edge */
    private fun useWholeScreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onStart() {
        super.onStart()
        // Null after Android has closed NooK in the background: the content was only in memory
        val file = ChatFile.taken(intent.getStringExtra(EXTRA_TICKET)) ?: return finish()
        player.play(file, position)
    }

    override fun onPause() {
        position = player.currentPosition
        player.pause()
        super.onPause()
    }

    override fun onStop() {
        player.close()
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) ChatFile.forget(intent.getStringExtra(EXTRA_TICKET))
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("position", position)
    }
}

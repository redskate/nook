package solutions.semweb.nook.chat

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.R
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Shows a PDF of the chat inside NooK.
 *
 * Android's built-in PdfRenderer needs a seekable file, so the decrypted bytes are written
 * to a private file in NooK's own cache (readable only by NooK, inside its sandbox),
 * rendered page by page, and the file is deleted as soon as the viewer closes.
 * No external library is used. Screenshots follow the general NooK setting (BaseActivity).
 */
class PdfViewerActivity : BaseActivity() {

    companion object {
        private const val TAG = "PdfViewerActivity"
        private const val EXTRA_ID = "pdf_in_memory"
        private const val EXTRA_NAME = "pdf_name"
        private const val PAGE_WIDTH = 1600   // rendered page width in px; ZoomImageView allows zooming in

        private val inMemory = ConcurrentHashMap<String, ChatFile>()

        fun open(context: Context, name: String, file: ChatFile) {
            val id = UUID.randomUUID().toString()
            inMemory[id] = file
            context.startActivity(
                Intent(context, PdfViewerActivity::class.java)
                    .putExtra(EXTRA_ID, id)
                    .putExtra(EXTRA_NAME, name)
            )
        }
    }

    private var renderer: PdfRenderer? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var tempFile: File? = null
    private var pageIndex = 0

    private lateinit var page: ZoomImageView
    private lateinit var pageLabel: TextView
    private lateinit var prev: ImageButton
    private lateinit var next: ImageButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pdf_viewer)
        findViewById<ImageButton>(R.id.close_button).setOnClickListener { finish() }
        findViewById<TextView>(R.id.pdf_title).text = intent.getStringExtra(EXTRA_NAME) ?: ""
        page = findViewById(R.id.pdf_page)
        pageLabel = findViewById(R.id.pdf_page_label)
        prev = findViewById(R.id.pdf_prev)
        next = findViewById(R.id.pdf_next)
        prev.setOnClickListener { showPage(pageIndex - 1) }
        next.setOnClickListener { showPage(pageIndex + 1) }

        val file = intent.getStringExtra(EXTRA_ID)?.let { inMemory[it] }
        if (file == null) { toastAndClose(); return }

        Thread {
            val ok = openRenderer(file)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (!ok) toastAndClose() else showPage(0)
            }
        }.start()
    }

    /** Copies the decrypted bytes to a private cache file and opens the renderer. */
    private fun openRenderer(file: ChatFile): Boolean = try {
        val temp = File(cacheDir, "pdfview_${UUID.randomUUID()}.tmp")
        file.input().use { input -> temp.outputStream().use { input.copyTo(it) } }
        tempFile = temp
        val pfd = ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
        descriptor = pfd
        renderer = PdfRenderer(pfd)
        (renderer?.pageCount ?: 0) > 0
    } catch (e: Exception) {
        LogUtils.d(this, TAG, "Cannot open PDF: ${e.message}")
        false
    }

    private fun showPage(wanted: Int) {
        val r = renderer ?: return
        val count = r.pageCount
        if (count <= 0) return
        val index = wanted.coerceIn(0, count - 1)
        pageIndex = index
        val bitmap = try {
            val p = r.openPage(index)
            try {
                val height = (p.height.toFloat() / p.width * PAGE_WIDTH).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(PAGE_WIDTH, height, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp
            } finally {
                p.close()
            }
        } catch (e: Exception) {
            LogUtils.d(this, TAG, "Cannot render page $index: ${e.message}")
            null
        }
        if (bitmap != null) page.setPhoto(bitmap)
        pageLabel.text = String.format(Locale.getDefault(), "%d / %d", index + 1, count)
        prev.isEnabled = index > 0
        next.isEnabled = index < count - 1
    }

    private fun toastAndClose() {
        Toast.makeText(this, R.string.pdf_not_showable, Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onDestroy() {
        try { renderer?.close() } catch (_: Exception) {}
        try { descriptor?.close() } catch (_: Exception) {}
        tempFile?.delete()
        if (isFinishing) intent.getStringExtra(EXTRA_ID)?.let { inMemory.remove(it) }
        super.onDestroy()
    }
}

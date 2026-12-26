package solutions.semweb.nook.documents

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import solutions.semweb.nook.AppLockManager
import solutions.semweb.nook.BaseActivity
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.chat.AudioPlayer
import solutions.semweb.nook.chat.ChatFile
import solutions.semweb.nook.chat.ImageSource
import solutions.semweb.nook.chat.MimeTypes
import solutions.semweb.nook.chat.ReceivedFileOpener
import solutions.semweb.nook.chat.SecureFiles
import solutions.semweb.nook.chat.VideoSource
import solutions.semweb.nook.safeRunSuspend

/** The protected files of all the chats: to look at them again, to clean up, and to give a copy outside */
class DocumentsActivity : BaseActivity() {

    companion object {
        private const val TAG = "DocumentsActivity"
        private const val EXTRA_MOVE = "move"

        /** @param moves starts at once to take the files from the public folder */
        fun intent(context: Context, moves: Boolean = false): Intent =
            Intent(context, DocumentsActivity::class.java).putExtra(EXTRA_MOVE, moves)

        /** Waits here while Android asks where to save */
        private var toSave: List<Pair<String, ChatFile>> = emptyList()
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var list: DocumentList
    private lateinit var audio: AudioPlayer
    private lateinit var opener: ReceivedFileOpener

    private var documents: List<Document> = emptyList()
    private val selected = LinkedHashSet<Long>()
    private var isBySize = false
    private var isBusy = false
    private val rows = Rows()

    private val saveOne = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = result.data?.data
        val files = toSave
        toSave = emptyList()
        if (result.resultCode == RESULT_OK && target != null) {
            work { showSaved(files.size, if (files.size == 1 && OutsideCopies.write(applicationContext, files[0].second, target)) 1 else 0) }
        }
    }

    private val saveMany = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val folder = result.data?.data
        val files = toSave
        toSave = emptyList()
        if (result.resultCode == RESULT_OK && folder != null) {
            work { showSaved(files.size, files.count { (name, file) -> OutsideCopies.writeInto(applicationContext, folder, name, file) }) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_documents)
        list = DocumentList(applicationContext)
        audio = AudioPlayer(applicationContext).apply {
            onChange = { rows.notifyDataSetChanged() }
            onError = { toast(getString(R.string.audio_not_playable)) }
        }
        opener = ReceivedFileOpener(this, scope, audio) { null }
        opener.onSaveAs = { name, file -> save(listOf(name to file)) }

        findViewById<RecyclerView>(R.id.documents_list).apply {
            layoutManager = LinearLayoutManager(this@DocumentsActivity)
            adapter = rows
        }
        findViewById<View>(R.id.documents_back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.documents_order).setOnClickListener {
            isBySize = !isBySize
            show()
        }
        findViewById<View>(R.id.documents_public).setOnClickListener { askToMove() }
        findViewById<View>(R.id.documents_save).setOnClickListener { withContents { save(it) } }
        findViewById<View>(R.id.documents_share).setOnClickListener { askToShare() }
        findViewById<View>(R.id.documents_delete).setOnClickListener { askToDelete() }

        OutsideCopies.deleteOld(this)
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_MOVE, false)) moveFromPublicFolder() else reload()
    }

    override fun onResume() {
        super.onResume()
        // NooK has been locked in the meantime: the main window asks for the password
        if (AppLockManager.getInstance(this).isAppCurrentlyLocked()) finish()
    }

    override fun onStop() {
        audio.stop()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ========== LIST ==========

    private var loading: Job? = null

    private fun reload() {
        loading?.cancel()
        loading = scope.launch {
            quietly {
                val protectedFiles = withContext(Dispatchers.IO) { SecureFiles.count(applicationContext) }
                val all = withContext(Dispatchers.IO) {
                    list.load { found, done, total ->
                        onScreen { showWhileLoading(found, done, total, protectedFiles) }
                    }
                }
                documents = all
                selected.retainAll(all.map { it.id }.toSet())
                // It should be 0. If not, the files are there, but their messages have not been found
                notFound = protectedFiles - all.count { it.message.fileKey != null }
                show()
                val old = withContext(Dispatchers.IO) { PublicFolder(applicationContext).files().size }
                findViewById<TextView>(R.id.documents_public).apply {
                    visibility = if (old > 0) View.VISIBLE else View.GONE
                    text = getString(R.string.documents_in_public_folder, old)
                }
            }
        }
    }

    private var notFound = 0

    private fun showWhileLoading(found: List<Document>, done: Int, total: Int, protectedFiles: Int) {
        documents = found
        show()
        findViewById<TextView>(R.id.documents_summary).text =
            getString(R.string.documents_loading, protectedFiles, found.size, if (total > 0) done * 100 / total else 100)
    }

    /** If the window is closed the work stops: that is not an error to report */
    private suspend fun quietly(action: suspend () -> Unit) {
        safeRunSuspend(TAG, applicationContext) {
            try {
                action()
            } catch (e: CancellationException) {
                LogUtils.d(TAG, "Stopped: the window has been closed")
            }
        }
    }

    private fun show() {
        documents = if (isBySize) documents.sortedByDescending { it.size } else documents.sortedByDescending { it.time }
        findViewById<TextView>(R.id.documents_order).setText(if (isBySize) R.string.documents_by_size else R.string.documents_by_date)
        val chosen = documents.filter { it.id in selected }
        findViewById<TextView>(R.id.documents_summary).text = when {
            documents.isEmpty() && notFound <= 0 -> getString(R.string.documents_empty)
            chosen.isEmpty() -> getString(R.string.documents_summary, documents.size, sizeText(documents)) +
                if (notFound > 0) "\n" + getString(R.string.documents_not_found, notFound) else ""
            else -> getString(R.string.documents_selected, chosen.size, sizeText(chosen))
        }
        findViewById<View>(R.id.documents_actions).visibility = if (chosen.isEmpty()) View.GONE else View.VISIBLE
        rows.notifyDataSetChanged()
    }

    private fun sizeText(of: List<Document>): String = Formatter.formatShortFileSize(this, of.sumByLong { it.size })
    private inline fun <T> List<T>.sumByLong(value: (T) -> Long): Long = fold(0L) { sum, item -> sum + value(item) }

    private fun choose(document: Document) {
        if (!selected.add(document.id)) selected.remove(document.id)
        show()
    }

    private inner class Row(view: View) : RecyclerView.ViewHolder(view) {
        val picture: ImageView = view.findViewById(R.id.document_picture)
        val symbol: TextView = view.findViewById(R.id.document_symbol)
        val name: TextView = view.findViewById(R.id.document_name)
        val details: TextView = view.findViewById(R.id.document_details)
        val check: TextView = view.findViewById(R.id.document_check)
    }

    private inner class Rows : RecyclerView.Adapter<Row>() {
        private val pictures = object : LruCache<Long, Bitmap>(8 * 1024 * 1024) {
            override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount
        }

        override fun getItemCount(): Int = documents.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row =
            Row(LayoutInflater.from(parent.context).inflate(R.layout.item_document, parent, false))

        override fun onBindViewHolder(row: Row, position: Int) {
            val document = documents[position]
            val message = document.message
            row.name.text = document.name
            row.details.text = listOf(
                (if (message.isOutgoing) "⬆ " else "⬇ ") + document.person.ifEmpty { getString(R.string.documents_no_message) },
                Formatter.formatShortFileSize(this@DocumentsActivity, document.size),
                DateUtils.formatDateTime(this@DocumentsActivity, document.time,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_NUMERIC_DATE)
            ).joinToString(" · ")
            row.check.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
            row.check.text = if (document.id in selected) "☑" else "☐"
            row.symbol.text = when {
                audio.isPlaying(document.id) -> "⏹"
                message.isAudio -> "🎵"
                message.isVideo -> "🎬"
                message.isImage -> "🖼"
                else -> "📄"
            }
            bindPicture(row, document)
            row.itemView.setOnClickListener {
                when {
                    selected.isNotEmpty() -> choose(document)
                    message.isAudio -> opener.playAudio(message)
                    else -> opener.open(message)
                }
            }
            row.itemView.setOnLongClickListener { choose(document); true }
        }

        private fun bindPicture(row: Row, document: Document) {
            row.picture.setImageDrawable(null)
            row.picture.tag = document.id
            if (!document.message.isImage && !document.message.isVideo) return
            pictures.get(document.id)?.let { return row.picture.setImageBitmap(it) }
            scope.launch {
                val picture = withContext(Dispatchers.IO) {
                    val file = list.contentOf(document) ?: return@withContext null
                    val source = if (document.message.isVideo) VideoSource(file) else ImageSource.of { file.input() }
                    val (width, height) = source.size() ?: return@withContext null
                    val scale = minOf(1f, 160f / minOf(width, height))
                    source.decode((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
                } ?: return@launch
                pictures.put(document.id, picture)
                if (row.picture.tag == document.id) row.picture.setImageBitmap(picture)
            }
        }
    }

    // ========== ACTIONS ==========

    /** One thing at a time, in the background */
    private fun work(after: () -> Unit = {}, action: suspend () -> Unit) {
        if (isBusy) return
        isBusy = true
        val progress = findViewById<View>(R.id.documents_working)
        progress.visibility = View.VISIBLE
        scope.launch {
            quietly { withContext(Dispatchers.IO) { action() } }
            isBusy = false
            progress.visibility = View.GONE
            after()
        }
    }

    private suspend fun onScreen(action: () -> Unit) = withContext(Dispatchers.Main) { action() }

    private fun withContents(action: (List<Pair<String, ChatFile>>) -> Unit) {
        val chosen = documents.filter { it.id in selected }
        var files: List<Pair<String, ChatFile>> = emptyList()
        work(after = { if (files.isNotEmpty()) action(files) }) {
            files = chosen.mapNotNull { document -> list.contentOf(document)?.let { document.name to it } }
        }
    }

    private fun save(files: List<Pair<String, ChatFile>>) {
        toSave = files
        try {
            if (files.size == 1) saveOne.launch(OutsideCopies.askWhere(files[0].first))
            else saveMany.launch(OutsideCopies.askFolder())
        } catch (e: ActivityNotFoundException) {
            toSave = emptyList()
            toast(getString(R.string.save_failed))
        }
    }

    private suspend fun showSaved(wanted: Int, saved: Int) = onScreen {
        toast(getString(if (saved == wanted && wanted > 0) R.string.saved_outside_nook else R.string.save_failed) + " ($saved/$wanted)")
        selected.clear()
        show()
    }

    private fun askToShare() {
        AlertDialog.Builder(this)
            .setMessage(R.string.documents_share_question)
            .setPositiveButton(R.string.documents_share) { _, _ ->
                withContents { files ->
                    work {
                        val copies = files.map { (name, file) -> OutsideCopies.forOtherApp(applicationContext, name, file) }
                        val type = if (files.size == 1) MimeTypes.mimeTypeOf(files[0].first) else "*/*"
                        onScreen {
                            startActivity(Intent.createChooser(OutsideCopies.share(copies, type), getString(R.string.documents_share)))
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askToDelete() {
        val chosen = documents.filter { it.id in selected }
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.documents_delete_question, chosen.size, sizeText(chosen)))
            .setPositiveButton(R.string.documents_delete) { _, _ ->
                audio.stop()
                work {
                    chosen.forEach { list.delete(it) }
                    onScreen {
                        selected.clear()
                        reload()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun askToMove() {
        AlertDialog.Builder(this)
            .setMessage(R.string.documents_move_explanation)
            .setPositiveButton(R.string.documents_move) { _, _ -> moveFromPublicFolder() }
            .setNegativeButton(R.string.documents_not_now, null)
            .show()
    }

    private fun moveFromPublicFolder() {
        val summary = findViewById<TextView>(R.id.documents_summary)
        findViewById<View>(R.id.documents_public).visibility = View.GONE
        work {
            // Also if this window is closed in the meantime: no file may remain half moved
            val result = withContext(NonCancellable) {
                list.takeFromPublicFolder(
                    onSearch = { done, total -> onScreen { summary.text = getString(R.string.documents_searching, done, total) } },
                    onProgress = { done, total -> onScreen { summary.text = getString(R.string.documents_moving, done, total) } }
                )
            }
            onScreen {
                AlertDialog.Builder(this)
                    .setMessage(getString(R.string.documents_moved, result.moved) +
                        if (result.failed > 0) "\n\n" + getString(R.string.documents_not_moved, result.failed) else "")
                    .setPositiveButton(R.string.ok, null)
                    .show()
                reload()
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}

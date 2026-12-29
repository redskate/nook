package solutions.semweb.nook.chat

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.text.InputType
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.RadioButton
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.crypto.WordPasswordGenerator
import solutions.semweb.nook.documents.OutsideCopies
import solutions.semweb.nook.relaying.LineService
import solutions.semweb.nook.safeRun
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The panels for the backup of a chat, and for bringing it back. They work in every screen of NooK. */
class ChatImportExportManager(private val activity: AppCompatActivity) {

    companion object {
        private const val TAG = "ChatImportExportManager"
        private const val KEY_SAVE = "nook_backup_save"
        private const val KEY_OPEN = "nook_backup_open"
        private const val SERVICE_KEY = "backup"
    }

    // ---------- backup ----------

    fun showExport(conversation: ChatConversation) {
        safeRun(TAG, activity) {
            val application = activity.applicationContext
            val view = activity.layoutInflater.inflate(R.layout.dialog_chat_backup, null)
            val info = view.findViewById<TextView>(R.id.backup_info)
            val withFiles = view.findViewById<RadioButton>(R.id.backup_files)
            val first = view.findViewById<EditText>(R.id.backup_password)
            val second = view.findViewById<EditText>(R.id.backup_password_again)
            val state = view.findViewById<TextView>(R.id.backup_state)
            val generate = view.findViewById<Button>(R.id.backup_generate)
            val save = view.findViewById<Button>(R.id.backup_go)
            val share = view.findViewById<Button>(R.id.backup_share)
            val showPasswords = passwordSwitch(view, first, second)
            val controls = listOf<View>(
                withFiles, view.findViewById(R.id.backup_only_messages), first, second,
                view.findViewById(R.id.backup_show_password), generate, save, share
            )
            val scope = MainScope()
            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.backup_title)
                .setView(view)
                .setNegativeButton(R.string.close_panel, null)
                .setCancelable(false)               // a touch beside the panel must not stop a long backup
                .create()
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            dialog.setOnDismissListener { scope.cancel() }
            fun enable(isOn: Boolean) = controls.forEach { it.isEnabled = isOn }

            val task = ChatExportTask(application, conversation)
            enable(false)
            state.setText(R.string.backup_loading)
            scope.launch {
                val isLoaded = withContext(Dispatchers.IO) { attempt { task.load() } != null }
                if (!isLoaded || task.messageCount == 0) {
                    state.setText(if (isLoaded) R.string.export_no_messages else R.string.export_failed)
                    return@launch
                }
                state.text = ""
                info.text = activity.getString(if (task.hasKey) R.string.backup_info else R.string.backup_info_no_key, task.messageCount)
                view.findViewById<View>(R.id.backup_choice).visibility = if (task.fileCount > 0) View.VISIBLE else View.GONE
                withFiles.isChecked = task.fileCount > 0
                withFiles.text = activity.getString(R.string.backup_files, task.fileCount, sizeText(task.fileBytes))
                enable(true)
            }

            generate.setOnClickListener {
                val password = WordPasswordGenerator.generate(activity, WordPasswordGenerator.ENCRYPTION_WORDS)
                first.setText(password)
                second.setText(password)
                showPasswords(true)                 // they must be written down
                state.setText(R.string.backup_write_down)
            }

            /** Off the main thread, with the progress on the panel. @return what the work returns, null if it has failed */
            suspend fun <T : Any> work(action: (onProgress: (Long) -> Boolean) -> T): T? {
                val total = if (withFiles.isChecked) task.fileBytes else 0L
                val job = currentCoroutineContext()[Job]
                var shownAt = 0L
                enable(false)
                state.setText(R.string.backup_working)
                LineService.hold(application, SERVICE_KEY, activity.getString(R.string.backup_title), isUrgent = true)
                try {
                    return withContext(Dispatchers.IO) {
                        attempt {
                            action { done ->
                                val now = System.currentTimeMillis()
                                if (now - shownAt > 300) {
                                    shownAt = now
                                    state.post { state.text = progressText(R.string.backup_working, done, total) }
                                }
                                job?.isActive != false
                            }
                        }
                    }
                } finally {
                    LineService.release(application, SERVICE_KEY)
                    enable(true)
                }
            }

            fun saveTo(target: Uri, password: String?) {
                scope.launch {
                    val files = withFiles.isChecked
                    val damaged = work { onProgress ->
                        try {
                            val output = application.contentResolver.openOutputStream(target, "wt") ?: throw IOException("No place")
                            val counted = CountedOutput(output)
                            val damaged = task.write(counted, password, files, onProgress)
                            // Read again from where it is now, to the end: only then it is really a backup
                            application.contentResolver.openInputStream(target)!!.use { check(it, password, counted.count) }
                            damaged
                        } catch (e: Exception) {
                            OutsideCopies.deleteDocument(application, target)       // better no file than half a file
                            throw e
                        }
                    }
                    if (damaged == null) state.setText(R.string.save_failed)
                    else {
                        dialog.dismiss()
                        val text = activity.getString(when {
                            password == null -> R.string.backup_saved_open
                            task.hasKey -> R.string.backup_saved
                            else -> R.string.backup_saved_no_key
                        })
                        tell(if (damaged == 0) text else text + "\n\n" + activity.getString(R.string.backup_damaged_files, damaged))
                    }
                }
            }

            fun shareIt(password: String?) {
                scope.launch {
                    val files = withFiles.isChecked
                    val name = task.fileName(password != null)
                    val uri = work { onProgress ->
                        OutsideCopies.forOtherApp(application, name) { task.write(it, password, files, onProgress) }
                    }
                    if (uri == null) state.setText(R.string.export_failed)
                    else {
                        dialog.dismiss()
                        activity.startActivity(Intent.createChooser(
                            OutsideCopies.share(listOf(uri), typeOf(name)), activity.getString(R.string.share_exported_chatfile)))
                    }
                }
            }

            /** Checks the password, and asks if there is none */
            fun withPassword(action: (String?) -> Unit) {
                val password = WordPasswordGenerator.normalize(activity, first.text.toString().trim())
                val again = WordPasswordGenerator.normalize(activity, second.text.toString().trim())
                when {
                    password != again -> state.setText(R.string.backup_not_equal)
                    password.isEmpty() -> AlertDialog.Builder(activity)
                        .setTitle(R.string.backup_title)
                        .setMessage(R.string.backup_no_password)
                        .setPositiveButton(R.string.backup_no_password_yes) { _, _ -> action(null) }
                        .setNegativeButton(R.string.close_panel, null)
                        .show()
                    password.length < ChatBackup.MIN_PASSWORD -> state.setText(R.string.password_for_import_must_have_16)
                    else -> action(password)
                }
            }

            save.setOnClickListener {
                withPassword { password ->
                    val name = task.fileName(password != null)
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(typeOf(name))
                        .putExtra(Intent.EXTRA_TITLE, name)
                    ask(KEY_SAVE, intent) { target -> saveTo(target, password) }
                }
            }
            share.setOnClickListener { withPassword { shareIt(it) } }
            dialog.show()
        }
    }

    /** Every block is authenticated, and in a ZIP without password every entry has its checksum */
    private fun check(source: InputStream, password: String?, size: Long) {
        val counted = CountedInput(source)
        val zip = ChatBackup.open(counted.buffered(64 * 1024), password)
        val buffer = ByteArray(64 * 1024)
        var hasMessages = false
        while (true) {
            val entry = zip.nextEntry ?: break
            if (entry.name == ChatBackup.JSON) hasMessages = true
            while (zip.read(buffer) >= 0) Unit
        }
        while (counted.read(buffer) >= 0) Unit
        if (!hasMessages || counted.count != size) throw IOException("The backup is not complete")
    }

    private class CountedOutput(output: OutputStream) : FilterOutputStream(output) {
        var count = 0L
        override fun write(byte: Int) { out.write(byte); count++ }
        override fun write(data: ByteArray, offset: Int, size: Int) { out.write(data, offset, size); count += size }
    }

    private class CountedInput(input: InputStream) : FilterInputStream(input) {
        var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(buffer: ByteArray, offset: Int, size: Int): Int =
            super.read(buffer, offset, size).also { if (it > 0) count += it }
    }

    /** The padlock beside the field. At first one sees only dots. @return shows or hides from outside */
    private fun passwordSwitch(view: View, vararg fields: EditText): (Boolean) -> Unit {
        val button = view.findViewById<ImageButton>(R.id.backup_show_password)
        var isShown = false
        fun show(isOn: Boolean) {
            isShown = isOn
            for (field in fields) {
                field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        (if (isOn) 0 else InputType.TYPE_TEXT_VARIATION_PASSWORD)
                field.setSelection(field.text.length)
            }
            button.setImageResource(if (isOn) R.drawable.ic_lock_open else R.drawable.ic_lock_closed)
        }
        button.setOnClickListener { show(!isShown) }
        show(false)
        return ::show
    }

    private fun progressText(title: Int, done: Long, total: Long) =
        activity.getString(title) + "\n" + activity.getString(R.string.backup_progress, sizeText(done), sizeText(total))

    private fun typeOf(name: String) = if (name.endsWith(".zip")) "application/zip" else "application/octet-stream"

    private fun sizeText(bytes: Long) = Formatter.formatShortFileSize(activity, bytes)

    /** null if it has failed. What went wrong is in the log. */
    private fun <T : Any> attempt(action: () -> T): T? = try {
        action()
    } catch (e: InterruptedException) {
        null                                        // the user has closed the panel
    } catch (e: Exception) {
        LogUtils.e(activity.applicationContext, TAG, "Backup or restore: ${e.message}", e)
        null
    }

    // ---------- bringing it back ----------

    /** @param onDone messages have come back: the screen must show them */
    fun showImport(onDone: () -> Unit) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        ask(KEY_OPEN, intent) { source ->
            MainScope().launch {
                val head = withContext(Dispatchers.IO) {
                    attempt { activity.contentResolver.openInputStream(source)!!.use { input -> ByteArray(ChatBackup.HEAD).also { input.read(it) } } }
                }
                if (head == null) tell(activity.getString(R.string.backup_not_readable))
                else showImportPanel(source, ChatBackup.needsPassword(head), withContext(Dispatchers.IO) { nameOf(source) }, onDone)
            }
        }
    }

    private fun showImportPanel(source: Uri, needsPassword: Boolean, name: String, onDone: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        safeRun(TAG, activity) {
            val application = activity.applicationContext
            val view = activity.layoutInflater.inflate(R.layout.dialog_chat_backup, null)
            view.findViewById<TextView>(R.id.backup_info).text =
                name + "\n\n" + activity.getString(if (needsPassword) R.string.restore_info else R.string.restore_info_open)
            val input = view.findViewById<EditText>(R.id.backup_password)
            view.findViewById<View>(R.id.backup_password_row).visibility = if (needsPassword) View.VISIBLE else View.GONE
            input.setHint(R.string.restore_password)
            passwordSwitch(view, input)
            for (id in listOf(R.id.backup_choice, R.id.backup_password_again, R.id.backup_generate, R.id.backup_share)) {
                view.findViewById<View>(id).visibility = View.GONE
            }
            val state = view.findViewById<TextView>(R.id.backup_state)
            val go = view.findViewById<Button>(R.id.backup_go)
            go.setText(R.string.restore_go)

            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.restore_title)
                .setView(view)
                .setNegativeButton(R.string.close_panel, null)
                .setCancelable(false)
                .create()
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            fun restore(password: String?): ChatImportTask.Result? = attempt {
                var shownAt = 0L
                ChatImportTask(application).run(
                    application.contentResolver.openInputStream(source)!!.buffered(64 * 1024),
                    password,
                    freeBytes = application.noBackupFilesDir.usableSpace
                ) { done, total ->
                    val now = System.currentTimeMillis()
                    if (now - shownAt > 300) {
                        shownAt = now
                        state.post { state.text = progressText(R.string.restore_working, done, total) }
                    }
                }
            }

            go.setOnClickListener {
                val typed = input.text.toString()
                if (needsPassword && typed.isBlank()) return@setOnClickListener
                go.isEnabled = false
                state.setText(R.string.restore_working)
                LineService.hold(application, SERVICE_KEY, activity.getString(R.string.restore_title), isUrgent = true)
                // To the end, also if the panel is closed: half a chat would be worse
                GlobalScope.launch(Dispatchers.Main) {
                    val result = try {
                        withContext(Dispatchers.IO) {
                            val repaired = WordPasswordGenerator.normalize(application, typed.trim())
                            val first = restore(if (needsPassword) repaired else null)
                            // Older versions took the password exactly as it was typed
                            if (first == ChatImportTask.Result.WrongPassword && typed != repaired) restore(typed) else first
                        }
                    } finally {
                        LineService.release(application, SERVICE_KEY)
                    }
                    application.sendBroadcast(Intent("${Constants.mainpackage}.CHAT_UPDATED").setPackage(application.packageName))
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    when (result) {
                        is ChatImportTask.Result.Done -> {
                            dialog.dismiss()
                            onDone()
                            tell(textOf(result))
                        }
                        is ChatImportTask.Result.NoSpace -> state.text = activity.getString(R.string.restore_no_space, sizeText(result.missingBytes))
                        ChatImportTask.Result.WrongPassword -> state.setText(R.string.restore_wrong_password)
                        ChatImportTask.Result.NotReadable -> state.setText(R.string.backup_not_readable)
                        null -> state.setText(R.string.import_failed)
                    }
                    go.isEnabled = true
                }
            }
            dialog.show()
        }
    }

    private fun textOf(result: ChatImportTask.Result.Done): String {
        val lines = mutableListOf(activity.getString(R.string.restore_done, result.name, result.imported))
        if (result.alreadyThere > 0) lines += activity.getString(R.string.restore_already_there, result.alreadyThere)
        if (result.files > 0) lines += activity.getString(R.string.restore_files, result.files)
        if (result.failed > 0) lines += activity.getString(R.string.restore_failed_some, result.failed)
        if (result.failedFiles > 0) lines += activity.getString(R.string.restore_failed_files, result.failedFiles)
        when (result.key) {
            ChatImportTask.Key.RESTORED -> lines += activity.getString(R.string.restore_key_ok)
            ChatImportTask.Key.OTHER -> lines += activity.getString(R.string.restore_key_other)
            ChatImportTask.Key.NOT_IN_BACKUP -> if (result.isNewChat) lines += activity.getString(R.string.restore_new_chat)
            ChatImportTask.Key.SAME -> Unit
        }
        return lines.joinToString("\n\n")
    }

    // ---------- Android ----------

    /** Asks for a place or a file. With the registry of the activity it works in every screen. */
    private fun ask(key: String, intent: Intent, onNothing: () -> Unit = {}, onUri: (Uri) -> Unit) {
        var launcher: ActivityResultLauncher<Intent>? = null
        launcher = activity.activityResultRegistry.register(key, ActivityResultContracts.StartActivityForResult()) { result ->
            launcher?.unregister()
            val uri = result.data?.data
            if (result.resultCode == Activity.RESULT_OK && uri != null) onUri(uri) else onNothing()
        }
        try {
            launcher.launch(intent)
        } catch (e: ActivityNotFoundException) {
            launcher.unregister()
            tell(activity.getString(R.string.error_filepicker))
        }
    }

    private fun nameOf(uri: Uri): String = safeRun(TAG, activity, defaultValue = "") {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }.orEmpty()
    }.orEmpty()

    private fun tell(message: String, onClosed: () -> Unit = {}) {
        if (activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(activity)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> onClosed() }
            .show()
    }
}

package solutions.semweb.nook.chat

import android.content.Context
import android.text.format.DateFormat
import com.google.gson.Gson
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.Constants
import solutions.semweb.nook.PhoneUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.documents.OutsideCopies
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** What is in chat.json */
data class ChatExportData(
    val myName: String,
    val phoneNumber: String,
    val contactName: String,
    val isYChat: Boolean,
    val yUserId: String?,
    val exportTimestamp: Long,
    val messages: List<ChatMessage>,
    val version: Int = 3,
    val appVersion: String = Constants.VERSION,
    val files: List<ChatExportFile>? = null,
    val key: ChatExportKey? = null
)

/** The passwords of the chat. Only in a backup that is protected with a password itself. */
data class ChatExportKey(val encryptionScheme: String, val encoding: String, val encodingPassword: String, val password: String) {
    /** Never the passwords, not even in a log */
    override fun toString() = "ChatExportKey"
}

/** A document of the backup: to which message it belongs, and where it is in the ZIP */
data class ChatExportFile(val messageId: Long, val entry: String, val name: String, val size: Long)

/** Makes the backup of a chat. Nothing on the main thread. */
class ChatExportTask(private val context: Context, private val conversation: ChatConversation) {

    private val phoneNumber = PhoneUtils.normalizePhoneNumber(conversation.phoneNumber)
    private val contactName = conversation.contactName ?: conversation.phoneNumber

    private class Item(val info: ChatExportFile, val content: ChatFile)

    private var messages: List<ChatMessage> = emptyList()
    private var items: List<Item> = emptyList()
    private var key: ChatExportKey? = null

    val messageCount get() = messages.size
    /** False if one of the two passwords of the chat is missing */
    val hasKey get() = key != null
    val fileCount get() = items.size
    val fileBytes get() = items.sumOf { it.info.size }

    /** First of all: what is there */
    fun load() {
        key = ChatKeys.of(context, conversation)
        messages = ChatManager(context).getAllMessagesForConversation(phoneNumber).sortedBy { it.timestamp }
        val time = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
        items = messages.mapIndexedNotNull { index, message ->
            val view = ChatMessageView(message)
            if (!view.isFile) return@mapIndexedNotNull null
            val content = ReceivedFiles.find(context, view) ?: return@mapIndexedNotNull null
            val name = OutsideCopies.safeName(if (view.fileKey == null && view.photoKey != null) ReceivedFiles.sentPhotoName(view) else view.fileName)
            // The name can be read by people, and the number makes it unique
            val entry = "${ChatBackup.FILES}${time.format(Date(message.timestamp))}_${index}_$name"
            Item(ChatExportFile(message.id, entry, name, content.length), content)
        }
    }

    fun fileName(isEncrypted: Boolean): String {
        val time = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        return "${fileNameOf(contactName, phoneNumber)}_$time" + if (isEncrypted) ".nook" else ".nook.zip"
    }

    /**
     * Closes the target in any case.
     * @param onProgress bytes of the documents, and whether to go on: false stops it with an InterruptedException
     * @return documents that could not be read
     */
    fun write(target: OutputStream, password: String?, withFiles: Boolean, onProgress: (Long) -> Boolean): Int = target.use {
        val chosen = if (withFiles) items else emptyList()
        val myName = SharedPreferencesManager.getInstance(context).appOwnerName
        val json = Gson().toJson(ChatExportData(
            myName = myName,
            phoneNumber = phoneNumber,
            contactName = contactName,
            isYChat = conversation.isYChat,
            yUserId = null,
            exportTimestamp = System.currentTimeMillis(),
            messages = messages,
            files = chosen.map { it.info },
            // Whoever reads a backup without password must not be able to read the future messages too
            key = if (password != null) key else null
        ))
        var damaged = 0
        var done = 0L
        val output = if (password != null) ChatBackup.encrypt(target, password) else target
        // Only at the regular end the ZIP and the last block are written: a backup that was stopped is never a valid one
        val zip = ZipOutputStream(output.buffered(64 * 1024))
        zip.setLevel(Deflater.BEST_SPEED)               // photos and videos are already compressed
        fun entry(name: String, write: () -> Unit) {
            zip.putNextEntry(ZipEntry(name))
            write()
            zip.closeEntry()
        }
        entry(ChatBackup.JSON) { zip.write(json.toByteArray(Charsets.UTF_8)) }
        entry(ChatBackup.HTML) { zip.write(html(myName, chosen.associate { it.info.messageId to it.info }).toByteArray(Charsets.UTF_8)) }

        val buffer = ByteArray(64 * 1024)
        for (item in chosen) entry(item.info.entry) {
            val input = try {
                item.content.input()
            } catch (e: IOException) {
                null
            }
            input.use {
                while (true) {
                    val size = if (input == null) null else readOrNull(input, buffer)
                    if (size == null) damaged++         // the other documents are still good
                    if (size == null || size < 0) break
                    zip.write(buffer, 0, size)
                    done += size
                    if (!onProgress(done)) throw InterruptedException()
                }
            }
        }
        zip.close()
        damaged
    }

    private fun readOrNull(input: InputStream, buffer: ByteArray): Int? = try {
        input.read(buffer)
    } catch (e: IOException) {
        null
    }

    private fun fileNameOf(contactName: String, phoneNumber: String): String =
        if (contactName.isNotBlank() && contactName != phoneNumber) {
            contactName.trim().replace("[^a-zA-Z0-9À-ÿ_-]".toRegex(), "-").take(50)
        } else {
            phoneNumber.replace("[^0-9+]".toRegex(), "")
        }

    // ---------- the page for reading ----------

    private fun html(myName: String, files: Map<Long, ChatExportFile>): String {
        val dateFormat = DateFormat.getDateFormat(context)
        val timeFormat = DateFormat.getTimeFormat(context)
        fun time(date: Date) = "${dateFormat.format(date)} ${timeFormat.format(date)}"
        fun string(id: Int) = context.getString(id)
        val me = escape(myName)
        val partner = escape(contactName)

        val rows = messages.joinToString("\n") { message ->
            val kind = if (message.isOutgoing) "outgoing" else if (message.isDecoded) "incoming" else "warning"
            val arrow = if (message.isOutgoing) "▶" else if (message.isDecoded) "◀" else "⚠️"
            """<div class="message $kind"><div class="timestamp">$arrow ${time(Date(message.timestamp))}</div>""" +
                    """<div>${escape(message.text)}</div>${files[message.id]?.let { fileOf(it) }.orEmpty()}</div>"""
        }
        return """<!DOCTYPE html>
<html>
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>${string(R.string.chatexport_html_title)}: $me - $partner</title>
<style>
body { font-family: sans-serif; max-width: 800px; margin: 0 auto; padding: 20px; background: #f5f5f5; color: #333; }
.header { background: #095508; color: white; padding: 20px; border-radius: 10px; margin-bottom: 20px; }
.message { margin-bottom: 15px; padding: 15px; border-radius: 10px; line-height: 1.5; overflow-wrap: anywhere; }
.message img { max-width: 100%; max-height: 400px; border-radius: 6px; margin-top: 8px; }
.outgoing { background: #DCF8C6; margin-left: 20%; border-left: 5px solid #4CAF50; }
.incoming { background: #FFFFFF; margin-right: 20%; border-left: 5px solid #2196F3; }
.warning { background: #FFF3CD; border-left: 5px solid #FFC107; padding: 10px; margin: 10px 0; border-radius: 5px; }
.timestamp { font-size: 0.8em; color: #666; margin-bottom: 5px; }
</style>
</head>
<body>
<div class="header">
<h1>${string(R.string.chatexport_html_title)}</h1>
<p><strong>${string(R.string.appowner)}:</strong> $me ▶</p>
<p><strong>${string(R.string.interlocutor)}:</strong> $partner ◀</p>
<p><strong>${string(R.string.date_of_esport)}:</strong> ${time(Date())}</p>
<p><strong>${string(R.string.number_or_messages)}:</strong> ${messages.size}</p>
</div>
<div class="warning">⚠️ ${string(R.string.export_security_warning)}</div>
$rows
</body>
</html>
"""
    }

    private fun fileOf(file: ChatExportFile): String {
        // Letters, digits and "/" as they are, all the rest as %XX: the name comes from outside
        val link = file.entry.toByteArray(Charsets.UTF_8).joinToString("") {
            val c = it.toInt().toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "/_-.") c.toString() else "%%%02X".format(Locale.ROOT, it)
        }
        return if (ChatMessageView.isImageName(file.name)) """<a href="$link"><img src="$link" loading="lazy" alt=""></a>"""
        else """<div>📎 <a href="$link">${escape(file.name)}</a></div>"""
    }

    private fun escape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
        .replace("\n", "<br>")
}

package solutions.semweb.nook.relaying

import android.content.Context
import android.net.Uri
import android.os.Environment
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.LogUtils
import java.io.File

/**
 * Compatibility wrapper - delegates all file transfers to FileTransferManager (relay-based).
 */
class FileTransferManagerWRAPPER private constructor(private val context: Context) {

    companion object {
        @Volatile
        private var instance: FileTransferManagerWRAPPER? = null

        fun getInstance(context: Context): FileTransferManagerWRAPPER {
            return instance ?: synchronized(this) {
                instance ?: FileTransferManagerWRAPPER(context.applicationContext).also { instance = it }
            }
        }
    }

    private val fileTransferManager = FileTransferManager.getInstance(context)

    // Track listeners for cleanup
    private val trackedListeners = mutableMapOf<String, WebRTCIncomingFileListener>()

    suspend fun initializeIfNeeded(): Boolean {
        return true  // Relay is always ready
    }

    fun isReadyForTransfer(): Boolean = true

    /**
     * Start listening for incoming file transfers.
     * @param inboxId Identifier for this listener (e.g., conversation phone number)
     * @param listener Callback for incoming file progress/completion
     */
    fun startReceivingFiles(inboxId: String, listener: WebRTCIncomingFileListener) {
        trackedListeners[inboxId] = listener
        fileTransferManager.addIncomingListener(listener)
        fileTransferManager.ensureListeningForFileTransfers()
        LogUtils.d(context, "WebRTCFileTransferManager", "👂 Started receiving files for $inboxId")
    }

    fun handleSignalingMessage(fromPhone: String, message: String, pseudoMessageId: Long = -1L) {
        // No signaling needed for relay mode
        LogUtils.d(context, "WebRTCFileTransferManager", "Signal ignored (relay mode)")
    }

    fun decryptAndOpenFile(fileId: String, fileName: String, conversation: ChatConversation, callback: (Uri) -> Unit) {
        val nookDir = File(Environment.getExternalStorageDirectory(), "Documents/nook")

        LogUtils.d("WebRTCFileTransfer", "========================================")
        LogUtils.d("WebRTCFileTransfer", "📂 decryptAndOpenFile called")
        LogUtils.d("WebRTCFileTransfer", "  fileId: '$fileId'")
        LogUtils.d("WebRTCFileTransfer", "  fileName: '$fileName'")
        LogUtils.d("WebRTCFileTransfer", "  nookDir: ${nookDir.absolutePath}")
        LogUtils.d("WebRTCFileTransfer", "  nookDir exists: ${nookDir.exists()}")

        if (!nookDir.exists()) {
            LogUtils.e("WebRTCFileTransfer", "❌ nookDir does not exist!")
            LogUtils.d("WebRTCFileTransfer", "  Creating nookDir...")
            val created = nookDir.mkdirs()
            LogUtils.d("WebRTCFileTransfer", "  Created: $created")
        }

        // List all files in directory for debugging
        val allFiles = nookDir.listFiles()
        LogUtils.d("WebRTCFileTransfer", "  Files in nookDir: ${allFiles?.size ?: 0}")
        allFiles?.forEach { file ->
            LogUtils.d("WebRTCFileTransfer", "    - ${file.name} (${file.length()} bytes)")
        }

        // First try exact filename match
        val exactMatch = File(nookDir, fileName)
        LogUtils.d("WebRTCFileTransfer", "  Trying exact match: ${exactMatch.absolutePath}")
        LogUtils.d("WebRTCFileTransfer", "  Exact match exists: ${exactMatch.exists()}")

        if (exactMatch.exists()) {
            LogUtils.d("WebRTCFileTransfer", "✅ Found exact match: $fileName")
            val uri = Uri.fromFile(exactMatch)
            LogUtils.d("WebRTCFileTransfer", "  Returning URI: $uri")
            callback(uri)
            return
        }

        // Then try files containing the filename
        LogUtils.d("WebRTCFileTransfer", "  Searching for files containing '$fileName'...")
        val matchingFile = nookDir.listFiles()?.firstOrNull { file ->
            val matches = file.name.contains(fileName)
            if (matches) {
                LogUtils.d("WebRTCFileTransfer", "  Potential match: ${file.name}")
            }
            matches
        }

        if (matchingFile != null) {
            LogUtils.d("WebRTCFileTransfer", "✅ Found partial match: ${matchingFile.name}")
            val uri = Uri.fromFile(matchingFile)
            LogUtils.d("WebRTCFileTransfer", "  Returning URI: $uri")
            callback(uri)
        } else {
            LogUtils.e("WebRTCFileTransfer", "❌ File not found: $fileName")
            LogUtils.e("WebRTCFileTransfer", "  Searched in: ${nookDir.absolutePath}")
            LogUtils.e("WebRTCFileTransfer", "  Available files: ${allFiles?.joinToString(", ") { it.name } ?: "none"}")

            // Also try by fileId pattern
            LogUtils.d("WebRTCFileTransfer", "  Last resort: searching by fileId '$fileId'...")
            val fileIdMatch = nookDir.listFiles()?.firstOrNull { file ->
                file.name.contains(fileId)
            }

            if (fileIdMatch != null) {
                LogUtils.d("WebRTCFileTransfer", "✅ Found by fileId: ${fileIdMatch.name}")
                val uri = Uri.fromFile(fileIdMatch)
                LogUtils.d("WebRTCFileTransfer", "  Returning URI: $uri")
                callback(uri)
            } else {
                LogUtils.e("WebRTCFileTransfer", "❌ Complete failure - no file found by name or ID")
                LogUtils.d("WebRTCFileTransfer", "  Returning Uri.EMPTY")
                callback(Uri.EMPTY)
            }
        }
    }
    fun testTurnServerConnectivity(callback: (Boolean, String) -> Unit) {
        callback(true, "Relay mode active - WebRTC TURN servers not needed")
    }

}
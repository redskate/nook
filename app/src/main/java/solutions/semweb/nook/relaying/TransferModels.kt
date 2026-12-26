package solutions.semweb.nook.relaying


enum class WebRTCTransferStatus {
    PENDING, CONNECTING, ENCRYPTING, TRANSFERRING, COMPLETED, FAILED, CANCELLED
}

data class WebRTCTransferProgress(
    val transferId: String,
    val fileName: String,
    val fileSize: Long,
    val bytesTransferred: Long,
    val status: WebRTCTransferStatus,
    val error: String? = null,
    val progressPercent: Int = 0
)

/**
 * Privacy level for file transfer encoding
 */
enum class FilePrivacyLevel(val displayName: String, val priority: Int) {
    LOW("Low (Standard)", 0),      // Standard Base64 only - no extra encoding
    MIDDLE("Middle (Encoding)", 1),  // Use conversation encoding (Base32/64/256) with password
    HIGH("High (Encryption)", 2)     // Use full SiSa encryption + encoding
}

/**
 * Options selected by user for file transfer
 */
data class FileTransferOptions(
    val privacyLevel: FilePrivacyLevel,
    val comment: String? = null
)

interface WebRTCTransferListener {
    fun onProgress(progress: WebRTCTransferProgress)
    fun onComplete(transferId: String, success: Boolean, error: String?)
}

interface WebRTCIncomingFileListener {
    fun onProgress(transferId: String, chunkIndex: Int, totalChunks: Int, fileName: String, fileSizeFormatted: String)
    fun onComplete(transferId: String, fileName: String)
    fun onError(transferId: String, error: String?)
}
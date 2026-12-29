package solutions.semweb.nook.chat

import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.call.CallLog
import solutions.semweb.nook.relaying.SeenReceipts

/** Reads the metadata of a message once, with names and types */
class ChatMessageView(val message: ChatMessage) {

    private val metadata: Map<String, String> = message.metadata ?: emptyMap()

    val isOutgoing: Boolean get() = message.isOutgoing
    val isDecoded: Boolean get() = message.isDecoded

    val indicator: String = metadata["e_ind"] ?: ""
    val isRelay: Boolean = metadata["crr"] == "R"

    /** Not a message, but a call. See CallLog. */
    val call: CallLog.Kind? = CallLog.Kind.of(metadata[CallLog.KEY])

    /** Not a message, but a line about accompanying somebody, with this sign. See EscortManager. */
    private val lineSign: String? = metadata[KEY_LINE]

    /** A line written by this phone: there is nothing to send again */
    val isLine: Boolean get() = call != null || lineSign != null
    val sign: String get() = lineSign ?: if (call?.isMissed == true) "📵" else "📞"

    val isFile: Boolean = metadata["type"] == "file_transfer"
    val fileId: String = metadata["file_id"] ?: ""
    val fileName: String = metadata["file_name"] ?: ""
    val fileSize: Long = metadata["file_size"]?.toLongOrNull() ?: 0L
    val comment: String = metadata["comment"] ?: ""
    // Older messages have the audio flag also for videos
    val isAudio: Boolean = metadata["is_audio"].toBoolean() && !isVideoName(fileName)
    val isVideo: Boolean = isFile && isVideoName(fileName)
    val isImage: Boolean = isFile && !isAudio && isImageName(fileName)

    /** Where the file has been saved, if known */
    val filePath: String? = (metadata["audio_path"] ?: metadata["file_path"])?.takeIf { it.isNotEmpty() }
    val previewPath: String? = metadata["preview_path"]?.takeIf { it.isNotEmpty() }
    /** Key of a received file, see SecureFiles */
    val fileKey: String? = metadata["file_key"]?.takeIf { it.isNotEmpty() }
    /** Key of our own copy of a photo we have sent, see SentPhotos */
    val photoKey: String? = metadata["photo_key"]?.takeIf { it.isNotEmpty() }
    val previewBase64: String? = metadata["image_base64"]?.takeIf { it.isNotEmpty() }

    /** Written for a partner who was not in the relay: it leaves later, see WaitingFiles */
    val isWaiting: Boolean = metadata[KEY_WAITING] == "true"
    val privacyLevel: Int = metadata["privacy_level"]?.toIntOrNull() ?: 0

    /** "waiting" while a file is arriving, "incomplete" if some blocks are missing at the end; otherwise null */
    val transferStatus: String? = metadata["status"].takeIf { metadata["type"] == "webrtc_pseudo" }
    val missingChunks: Int = metadata["missing_chunks"]?.toIntOrNull() ?: 0
    val totalChunks: Int = metadata["total_chunks"]?.toIntOrNull() ?: 0
    val transferProgress: Int = metadata["progress"]?.toIntOrNull() ?: 0

    val receipt: String? = metadata["rres"]?.takeIf { metadata["rr"] == "true" }
    /** Only for sent messages: the partner has seen it */
    val isSeen: Boolean = metadata[SeenReceipts.KEY_SEEN] == "true"
    /** Only for sent messages: local moment this phone learned the partner had read it */
    val seenTime: Long? = metadata[SeenReceipts.KEY_SEEN_TIME]?.toLongOrNull()
    /** Only for received messages, see SeenReceipts */
    val senderId: String? = metadata[SeenReceipts.KEY_SENDER_ID]?.takeIf { it.isNotEmpty() }
    val isSeenTold: Boolean = metadata[SeenReceipts.KEY_TOLD] == "true"
    val receiptTime: Long? = metadata["rrt"]?.toLongOrNull()

    val unreadable: String? = metadata[ChatMessagesAdapter.UNREADABLE_KEY]
    val isUnprotected: Boolean = metadata[ChatMessagesAdapter.UNPROTECTED_KEY] == "true"

    companion object {
        const val KEY_WAITING = "file_waiting"
        const val KEY_LINE = "line"

        private val IMAGES = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif")

        fun isImageName(fileName: String): Boolean =
            fileName.substringAfterLast('.', "").lowercase() in IMAGES

        private val VIDEOS = setOf("mp4", "m4v", "mkv", "webm", "mov")

        /** The voice messages of NooK are MP4 files too: voice_<date>.mp4 */
        fun isVideoName(fileName: String): Boolean =
            fileName.substringAfterLast('.', "").lowercase() in VIDEOS && !fileName.startsWith("voice_")

        private val AUDIOS = setOf("wav", "mp3", "m4a", "aac", "flac", "ogg", "opus", "amr", "3gp", "wma")

        fun isVoiceName(fileName: String): Boolean {
            val extension = fileName.substringAfterLast('.', "").lowercase()
            return extension in AUDIOS || extension == "mp4" && fileName.startsWith("voice_")
        }

        private val LINK_ID = Regex("🔗\\[[^\\]]*\\]")

        /** The internal id of the file is of no use to the reader */
        fun hideFileId(text: String): String = text.replace(LINK_ID, "🔗")
    }
}

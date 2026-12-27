package solutions.semweb.nook.chat

import android.content.Context
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.crypto.CryptoManager
import solutions.semweb.nook.crypto.EncryptionMapper

/** The complete key of a chat, for the backup: kind of encoding, encoding password and SiSa password */
object ChatKeys {

    /** null if the chat has no complete key of its own */
    fun of(context: Context, conversation: ChatConversation): ChatExportKey? {
        val isSisa = conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA
        val password = if (isSisa) CryptoManager.getSavedPasswordForChat(context, conversation.phoneNumber) else ""
        return ChatExportKey(
            encryptionScheme = if (isSisa) EncryptionMapper.ENCRYPTION_SISA else EncryptionMapper.ENCRYPTION_TEXT,
            encoding = conversation.encoding,
            encodingPassword = conversation.encodingPassword,
            password = password
        ).takeIf { isValid(it) }
    }

    /** Gson fills also fields that cannot be null */
    @Suppress("SENSELESS_COMPARISON")
    fun isValid(key: ChatExportKey): Boolean {
        if (key.encryptionScheme == null || key.encoding == null || key.encodingPassword == null || key.password == null) return false
        if (key.encoding !in EncryptionMapper.encodingValues) return false
        return when (key.encryptionScheme) {
            EncryptionMapper.ENCRYPTION_SISA -> key.password.isNotBlank()
            EncryptionMapper.ENCRYPTION_TEXT -> key.encodingPassword.isNotBlank()       // only encoded, with a password
            else -> false
        }
    }

    /** Not on the main thread */
    fun save(context: Context, conversation: ChatConversation, key: ChatExportKey) {
        val chats = ChatManager(context)
        if (key.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA) {
            CryptoManager.saveEncryptionAndPasswordData(context, conversation.phoneNumber, key.encryptionScheme, key.password)
        }
        chats.setEncryptionSchemeForChat(conversation.phoneNumber, key.encryptionScheme)
        chats.setEncodingSchemeAndPasswordForChat(conversation, key.encoding, key.encodingPassword)
    }
}

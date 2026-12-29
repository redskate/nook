package solutions.semweb.nook.chat

import solutions.semweb.nook.relaying.SeenReceipts
import solutions.semweb.nook.relaying.WaitingFiles
import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationProvider
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import solutions.semweb.nook.AppStateTracker
import solutions.semweb.nook.BuildConfig
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.ChatMessage
import solutions.semweb.nook.call.CallActivity
import solutions.semweb.nook.call.CallManager
import solutions.semweb.nook.photo.PhotoMessageActivity
import solutions.semweb.nook.video.VideoMessageActivity
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.MainActivity
import solutions.semweb.nook.MainActivity.Companion.showToast
import solutions.semweb.nook.MemoryMonitor
import solutions.semweb.nook.PhoneUtils
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.documents.OutsideCopies
import solutions.semweb.nook.crypto.ChatSafeCopyManager
import solutions.semweb.nook.crypto.CryptoManager
import solutions.semweb.nook.crypto.OwnNumber
import solutions.semweb.nook.crypto.OwnNumberDialog
import solutions.semweb.nook.crypto.EncryptionMapper
import solutions.semweb.nook.data.database.DatabaseActor
import solutions.semweb.nook.data.database.DatabaseManager
import solutions.semweb.nook.keyboards.KeyboardManagementActivity
import solutions.semweb.nook.keyboards.KeyboardSafetyManager
import solutions.semweb.nook.escort.EscortBar
import solutions.semweb.nook.escort.EscortManager
import solutions.semweb.nook.relaying.FilePrivacyLevel
import solutions.semweb.nook.relaying.FileTransferManager
import solutions.semweb.nook.relaying.FileTransferManagerWRAPPER
import solutions.semweb.nook.relaying.SignalingManager
import solutions.semweb.nook.relaying.WebRTCTransferListener
import solutions.semweb.nook.relaying.WebRTCTransferProgress
import solutions.semweb.nook.relaying.WebRTCTransferStatus
import solutions.semweb.nook.safeRun
import solutions.semweb.nook.safeRunSuspend
import solutions.semweb.nook.sms.DeletedSmsTombstones
import solutions.semweb.nook.sms.SmsScanner
import java.io.File
import java.io.IOException
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class ChatActivity : AppCompatActivity() {

    companion object {
        /** A text for the input field, not sent */
        const val EXTRA_DRAFT = "draft"
        const val EXTRA_SHARED = "shared"       // files of another app have just been added
        const val EXTRA_VOICE = "voice"         // begins at once with a voice message

        /** Waits here while Android asks where to save it: it remains also if this activity is created again */
        private var toSave: ChatFile? = null

        fun isWebRtcSignal(text: String): Boolean {
            return text.startsWith("#o|") ||
                    text.startsWith("#a|") ||
                    text.startsWith("#i|") ||
                    (text.length >= 2 && text[0] == '#' && (text[1] == 'o' || text[1] == 'a' || text[1] == 'i'))
        }
    }

    private val TAG = "ChatActivity"
    private var mediaRecorder: MediaRecorder? = null
    private var isRecording = false
    private var recordingFile: File? = null
    private var recordingStartTime: Long = 0
    private lateinit var memoryStatusLine: TextView
    private lateinit var memoryMonitor: MemoryMonitor
    // === RELAY SUPPORT ===
    private var webSocketStateMonitorJob: Job? = null
    private var transferBarsJob: Job? = null
    private lateinit var logisticsStatusLine: TextView
    private val relayOwner = Any()   // only the last chat opened can close the room
    private lateinit var signalingManager: SignalingManager
    private lateinit var callManager: CallManager
    private var relayPollingJob: Job? = null
    private lateinit var locationManager: LocationManager
    private var isLocationUpdatePending = AtomicBoolean(false)

    private lateinit var toggleActionsButton: MaterialButton
    private lateinit var sendVocalButton: MaterialButton
    private lateinit var sendPositionButton: MaterialButton
    private lateinit var sendFileButton: MaterialButton
    private lateinit var sendPhotoButton: MaterialButton
    private lateinit var sendVideoButton: MaterialButton
    private lateinit var sendPositionInlineButton: MaterialButton    // the same, beside the text field
    private var isExpanded = false
    private val filePickerLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            LogUtils.d(this, "ChatActivity", "📎 File selected: $it")
            // Pass both the URI and the conversation
            if (conversation != null) {
                handleSelectedFile(it, conversation!!)
            } else {
                Toast.makeText(this, "Error: Conversation not available", Toast.LENGTH_SHORT).show()
            }
        } ?: run {
            LogUtils.d(this, "ChatActivity", "📎 File selection cancelled")
        }
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            showVoiceRecordingDialog()
        } else {
            Toast.makeText(this, "Microphone permission is required to record voice messages", Toast.LENGTH_LONG).show()
        }
    }

    private val videoMessageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val file = result.data?.getStringExtra(VideoMessageActivity.RESULT_PATH)?.let { File(it) }
        val chat = conversation
        if (result.resultCode == RESULT_OK && file != null && file.isFile && chat != null) {
            showOwnFileSendPanel(file, chat, getString(R.string.video_message), "🎥")
        }
    }

    private val photoMessageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val file = result.data?.getStringExtra(PhotoMessageActivity.RESULT_PATH)?.let { File(it) }
        val chat = conversation
        if (result.resultCode == RESULT_OK && file != null && file.isFile && chat != null) {
            showOwnFileSendPanel(file, chat, getString(R.string.photo_message), "📷")
        }
    }

    private val saveAsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val target = result.data?.data
        val file = toSave
        toSave = null
        if (result.resultCode == RESULT_OK && target != null) {
            if (file != null) saveCopy(file, target) else showToast(getString(R.string.save_failed), true)
        }
    }

    private val callPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) startCall()
        else Toast.makeText(this, R.string.call_microphone_needed, Toast.LENGTH_LONG).show()
    }

    // === MAIN VARS ===
    private var fileTransferInitialized = false
    private lateinit var phoneNumber: String
    private lateinit var chatManager: ChatManager
    private lateinit var adapter: ChatMessagesAdapter
    private lateinit var chatTitle: TextView
    private lateinit var messageInput: EditText
    private lateinit var sendButton: MaterialButton
    private lateinit var recyclerView: RecyclerView
    private lateinit var prefs: SharedPreferencesManager
    private lateinit var keyboardSafetyManager: KeyboardSafetyManager
    private lateinit var chatMenuButton: ImageButton

    // === STATUS VARS ===
    var conversation: ChatConversation? = null
    private var isYChat = false
    private var yUserId: String? = null
    private var currentMsgSeq = Constants.MSG_SEQ
    private var conversationId: Long? = null  // ✅ MEMORIZZA L'ID CONVERSAZIONE!
    private var isChatForeground = false // Chat aperta

    // === LOADING VARS ===
    private var isLoadingMessages = false
    private var isLoadingMore = false

    // === PAGING VARS  ===
    private var hasOlderMessages = false
    private var currentMessageOffset = 0
    private var totalMessageCount = 0
    private var remainingMessages = 0
    private lateinit var swipeRefreshLayout: SwipeRefreshLayout

    // === FONT ZOOM VARS ===
    private var currentFontSize = 14f
    private val MIN_FONT_SIZE = 10f
    private val MAX_FONT_SIZE = 24f
    private val FONT_SIZE_STEP = 2f
    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var selection: MessageSelection
    private lateinit var databaseActor: DatabaseActor

    private val chatUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "${Constants.mainpackage}.CHAT_UPDATED" -> {
                    LogUtils.d(this@ChatActivity, "ChatActivity", "📡 Received CHAT_UPDATED broadcast")
                    runOnUiThread {
                        // Always do a full reload for CHAT_UPDATED
                        conversation = getConversationById(conversationId ?: return@runOnUiThread)
                        setChatTitle()
                        loadMessages()
                    }
                }
                "${Constants.mainpackage}.MESSAGE_DELETED" -> {
                    val messageId = intent.getLongExtra("message_id", -1)
                    LogUtils.d(this@ChatActivity, "ChatActivity", "🗑️ Message deleted: $messageId")
                    runOnUiThread {
                        loadMessages()
                    }
                }
                "${Constants.mainpackage}.FILE_SENT" -> adapter.showSent(intent.getLongExtra("message_id", -1))
                "${Constants.mainpackage}.MESSAGE_SEEN" -> adapter.showSeen(intent.getLongExtra("message_id", -1))
                "${Constants.mainpackage}.MESSAGE_RECEIPT_UPDATED" -> {
                    val messageId = intent.getLongExtra("message_id", -1)
                    val response = intent.getStringExtra("receipt_response") ?: ""
                    val timestamp = intent.getLongExtra("receipt_timestamp", 0)

                    LogUtils.d(this@ChatActivity, "ChatActivity",
                        "📡 Receipt update received for message $messageId: $response")

                    if (messageId > 0) {
                        runOnUiThread {
                            // Only update the specific message for receipt
                            val updatedMetadata = mapOf(
                                "rr" to "true",
                                "rres" to response,
                                "rrt" to timestamp.toString()
                            )
                            adapter.updateMessageReceiptStatus(messageId, updatedMetadata)
                        }
                    }
                }
            }
        }
    }


    private val receiptUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val messageId = intent?.getLongExtra("message_id", -1) ?: -1
            val response = intent?.getStringExtra("receipt_response") ?: ""

            if (messageId > 0) {
                LogUtils.d(this@ChatActivity, "ChatActivity",
                    "📡 Receipt update received for message $messageId: $response")

                // Get updated message from database
                GlobalScope.launch(Dispatchers.IO) {
                    val receiptStatus = chatManager.getMessageReceiptStatus(messageId)

                    withContext(Dispatchers.Main) {
                        if (receiptStatus != null) {
                            val (status, timestamp, _) = receiptStatus

                            // Create updated metadata
                            val updatedMetadata = mapOf(
                                "rr" to "true",
                                "rres" to (status ?: ""),
                                "rrt" to (timestamp?.toString() ?: "")
                            )

                            // Update the specific message in the adapter
                            adapter.updateMessageReceiptStatus(messageId, updatedMetadata)

                            LogUtils.d(this@ChatActivity, "ChatActivity",
                                "✅ Receipt status updated in adapter for message $messageId")
                        }
                    }
                }
            }
        }
    }


    // === UI VARS ===
    private var sortOrderButton: ImageView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)
        keyboardSafetyManager = KeyboardSafetyManager(this)

        conversationId = intent.getLongExtra("conversation_id", 0L)

        if (conversationId != null && conversationId!! > 0L) {
            LogUtils.d(this, "ChatActivity", "✅ Conversation Id received: $conversationId")

            conversation = getConversationById(conversationId!!)

            if (conversation != null) {
                phoneNumber = conversation!!.phoneNumber
                LogUtils.d(this, "ChatActivity",
                    "✅ Conversation loaded: ${conversation!!.phoneNumber}")
            } else {
                phoneNumber = intent.getStringExtra("phone_number") ?: run {
                    LogUtils.e(this, "ChatActivity", "❌ No phone number!")
                    finish()
                    return
                }
                LogUtils.w(this, "ChatActivity",
                    "⚠️ Conversation not found by ID - fallback to number: $phoneNumber")
            }
        } else {
            phoneNumber = intent.getStringExtra("phone_number") ?: run {
                LogUtils.e(this, "ChatActivity", "❌ No ID and no phone number!")
                finish()
                return
            }
            LogUtils.w(this, "ChatActivity",
                "⚠️ No valid ID - use phone number: $phoneNumber")
        }

        if (conversation == null) {
            chatManager = ChatManager(this)
            conversation = chatManager.getConversation(phoneNumber)

            if (conversation == null) {
                LogUtils.e(this, "ChatActivity", "💥 ERROR: Conversation not found")
                showErrorDialog()
                return
            }

            conversationId = conversation!!.id
        }

        if (!::chatManager.isInitialized) {
            chatManager = ChatManager(this)
        }
        databaseActor = DatabaseActor.getInstance(this)

        prefs = SharedPreferencesManager.getInstance(this)
        currentMsgSeq = prefs.msgSeq
        isYChat = conversation?.isYChat ?: phoneNumber.startsWith("Y_")
        yUserId = null

        // ✅ INITIALIZE signalingManager BEFORE setChatTitle()
        signalingManager = SignalingManager.getInstance(this)
        signalingManager.setChatManager(chatManager)
        callManager = CallManager.getInstance(this)     // from now on calls can arrive

        // Initialize file transfer manager
        if (!prefs.pureSmsMode) {
            val fileTransferManager = FileTransferManager.getInstance(this)
            fileTransferManager.setChatManager(chatManager)
            fileTransferManager.ensureListeningForFileTransfers()
            LogUtils.d(this, "ChatActivity", "👂 File transfer listening initialized")
        }

        setupUI()
        setupMemoryMonitor()
        setChatTitle()  // Now signalingManager is initialized
        loadMessages()
        silentCatchUpThisChat()
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_VOICE, false)) {
            intent.removeExtra(EXTRA_VOICE)
            // The call must give the microphone back first
            messageInput.postDelayed({ if (!isFinishing && !isDestroyed) startVoiceRecording() }, 1_000)
        }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_SHARED, false)) {
            intent.removeExtra(EXTRA_SHARED)
            // In a moment it is known whether the partner is there: then they leave by themselves
            messageInput.postDelayed({ conversation?.let { askToTellPartner(it) } }, 3_000)
        }
        intent.getStringExtra(EXTRA_DRAFT)?.let { draft ->
            intent.removeExtra(EXTRA_DRAFT)
            if (messageInput.text.isEmpty()) {
                messageInput.setText(draft)
                messageInput.setSelection(draft.length)
            }
        }

        MainActivity.conversation = conversation

        // Join relay room if not in pure SMS mode
        if (!prefs.pureSmsMode) {
            joinRelayRoom()
            updateToolbarColorForRelay()
            //startRelayMessageListening()
        }

        // ALWAYS start listening for file transfers when chat is opened
        // ALWAYS start listening for file transfers when chat is opened
        if (!prefs.pureSmsMode) {
            val fileTransferManager = FileTransferManager.getInstance(this)
            fileTransferManager.setChatManager(chatManager)
            fileTransferManager.ensureListeningForFileTransfers()
        }

        LogUtils.d(this, "ChatActivity",
            "📱 Chat opened: ID=$conversationId, " +
                    "Phone=$phoneNumber, " +
                    "YChat=$isYChat")
    }


    private fun startWebSocketStateMonitor() {
        if (webSocketStateMonitorJob?.isActive == true) return

        // Every change of the relay: the state itself is always read from signalingManager
        webSocketStateMonitorJob = GlobalScope.launch(Dispatchers.Main) {
            signalingManager.webSocketMessages.collect { refreshRelayState() }
        }
    }

    /** The bars of the arriving files move only while the chat is visible */
    private fun startTransferBars() {
        transferBarsJob?.cancel()
        transferBarsJob = GlobalScope.launch(Dispatchers.Main) {
            while (isActive) {
                adapter.refreshTransfers()
                delay(300)
            }
        }
    }

    private var seenJob: Job? = null

    /**
     * Seen = at least one second on the screen, without scrolling, and without something else in front.
     * It is told to the partner through the relay, or with one SMS after a short pause.
     */
    private fun watchSeenMessages() {
        seenJob?.cancel()
        seenJob = GlobalScope.launch(Dispatchers.Main) {
            var before = emptySet<Long>()
            while (isActive) {
                delay(1000)
                val chat = conversation
                val visible = if (chat != null && prefs.tellSeen && hasWindowFocus()) visibleMessages() else emptyList()
                visible.filter { it.id in before }.forEach { SeenReceipts.tell(this@ChatActivity, ChatMessageView(it)) }
                before = visible.map { it.id }.toSet()
                WaitingFiles.getInstance(this@ChatActivity).keepLines(openChat = chat?.id)
                if (chat != null) launch(Dispatchers.IO) {
                    safeRunSuspend(TAG, this@ChatActivity) {
                        SeenReceipts.getInstance(this@ChatActivity).sendWaiting(chat.id, phoneNumber)
                    }
                }
            }
        }
    }

    /** At least half of the message, or half of the screen if the message is longer */
    private fun visibleMessages(): List<ChatMessage> {
        val rows = recyclerView.layoutManager as? LinearLayoutManager ?: return emptyList()
        if (!recyclerView.isShown || recyclerView.scrollState != RecyclerView.SCROLL_STATE_IDLE) return emptyList()
        return (0 until rows.childCount).mapNotNull { index ->
            val row = rows.getChildAt(index) ?: return@mapNotNull null
            val height = minOf(row.bottom, recyclerView.height) - maxOf(row.top, 0)
            if (row.height == 0 || height * 2 < minOf(row.height, recyclerView.height)) return@mapNotNull null
            adapter.messageAt(recyclerView.getChildAdapterPosition(row))
        }
    }

    private fun refreshRelayState() {
        if (isDestroyed) return
        updateToolbarColorForRelay()
        setChatTitle()
        // Partner just became reachable on the relay → flush any queued retract/edit for this chat.
        if (!prefs.pureSmsMode && signalingManager.isPeerInRoom(phoneNumber)) {
            conversation?.let { conv ->
                GlobalScope.launch(Dispatchers.IO) { chatManager.flushPendingOps(conv) }
            }
        }
    }

    /** Without it there is no relay and no call. The status line says it, and a tap on it helps. */
    private var isOwnNumberMissing = false

    private fun askOwnNumber() = OwnNumberDialog.show(this) { restartRelayForCurrentChat() }

    /**
     * Join the relay room for this conversation
     */
    private fun joinRelayRoom() {
        val myPhone = safeRun(
            tag = "ChatActivity",
            context = this,
            defaultValue = "",
            onError = { e ->
                LogUtils.e(this, TAG, "❌ CryptoManager.getOwnPhoneNumber threw exception: ${e.message}", e)
            }
        ) {
            CryptoManager.getOwnPhoneNumber(this)
        }

        isOwnNumberMissing = myPhone.isEmpty()
        if (myPhone.isEmpty()) {
            LogUtils.w(this, TAG, "⚠️ Own phone number not available, skipping relay")
            runOnUiThread {
                updateLogisticsStatusLine()
            }
            return
        }

        startWebSocketStateMonitor()

        GlobalScope.launch(Dispatchers.IO) {
            val connected = signalingManager.joinRoom(myPhone, phoneNumber, relayOwner)
            LogUtils.d(this@ChatActivity, "ChatActivity", "📡 Relay connected: $connected")
            withContext(Dispatchers.Main) { refreshRelayState() }
        }
    }

    /**
     * Update toolbar color based on relay room presence
     */
    private fun updateToolbarColorForRelay() {
        val isActuallyConnected = signalingManager.isWebSocketConnected()
        val isPeerInRoom = signalingManager.isPeerInRoom(phoneNumber)

        LogUtils.d(this, "ChatActivity",
            "🎨 updateToolbarColorForRelay: connected=$isActuallyConnected, peerInRoom=$isPeerInRoom")

        val toolbarColorRes = when {
            !prefs.pureSmsMode && isPeerInRoom && isActuallyConnected -> {
                LogUtils.d(this, "ChatActivity", "🎨 Toolbar: BOTH IN RELAY (blue)")
                R.color.blue_relay_both_present
            }
            !prefs.pureSmsMode && isActuallyConnected -> {
                LogUtils.d(this, "ChatActivity", "🎨 Toolbar: RELAY CONNECTED, WAITING FOR PEER (teal)")
                R.color.green_blue_relay_registered
            }
            else -> {
                LogUtils.d(this, "ChatActivity", "🎨 Toolbar: DEFAULT (green)")
                getEncryptionBasedColor()
            }
        }

        val toolbar = findViewById<LinearLayout>(R.id.chat_toolbar)
        val gradient = GradientDrawable().apply {
            setColor(ContextCompat.getColor(this@ChatActivity, toolbarColorRes))
        }
        toolbar?.background = gradient
        toolbar?.invalidate()

        // ALWAYS update the status line with current state
        updateLogisticsStatusLine()
    }

    // ========== CALL ==========

    /**
     * Blue bar: the partner can be called now. Otherwise, with the envelope: an SMS makes his phone ring.
     * During a call it leads back to it. With "only SMS" there is nothing.
     */
    private fun updateCallButton() {
        val button = findViewById<ImageButton>(R.id.call_button) ?: return
        val canCall = callManager.isAllowed && !isYChat
        val direct = signalingManager.isPeerInRoom(phoneNumber) || callManager.isInCall
        button.visibility = if (canCall) View.VISIBLE else View.GONE
        button.setImageResource(if (direct) R.drawable.ic_call else R.drawable.ic_call_sms)
        button.contentDescription = getString(if (direct) R.string.call_start else R.string.call_start_sms)
        button.setOnClickListener { startCall() }
    }

    private fun startCall() {
        if (!callManager.isAllowed) return
        if (callManager.isInCall) {
            startActivity(CallActivity.intent(this, answer = false))        // back to the call
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            callPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (signalingManager.isPeerInRoom(phoneNumber)) {
            callManager.call(phoneNumber)
            startActivity(CallActivity.intent(this, answer = false))
        } else {
            askCallBySms()
        }
    }

    private fun askCallBySms() {
        val chat = conversation ?: return
        if (isOwnNumberMissing) {
            askOwnNumber()
            return
        }
        val problem = when {
            chat.encryptionScheme != EncryptionMapper.ENCRYPTION_SCHEME_SISA -> R.string.call_sisa_required
            // Without relay the call could not start: no SMS for nothing
            !signalingManager.isWebSocketConnected() -> R.string.call_relay_required
            else -> null
        }
        if (problem != null) {
            Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.call_start_sms)
            .setMessage(R.string.call_sms_question)
            .setPositiveButton(R.string.call_sms_send) { _, _ ->
                // He may have come in the meantime
                if (signalingManager.isPeerInRoom(phoneNumber)) callManager.call(phoneNumber)
                else callManager.callBySms(chat)
                startActivity(CallActivity.intent(this, answer = false))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Get the color based on encryption settings (existing logic)
     */
    private fun getEncryptionBasedColor(): Int {
        return when {
            // Case 1: Default encryption parameters detected
            (conversation?.encryptionScheme.isNullOrEmpty() || conversation?.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) &&
                    (conversation?.encoding == EncryptionMapper.ENCODING_BASE256 || conversation?.encoding.isNullOrEmpty()) &&
                    conversation?.encodingPassword.isNullOrEmpty() ->
                R.color.default_encryption_outgoing

            // Case 2: PlainText configuration
            (conversation?.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) &&
                    (conversation?.encoding == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) &&
                    conversation?.encodingPassword.isNullOrEmpty() ->
                R.color.plaintext_incoming

            // Case 3: All other configurations
            else -> R.color.middle_green
        }
    }



    /**
     * Leave the relay room when exiting chat
     */
    fun leaveRelayRoom() {
        signalingManager.leaveRoom(relayOwner)
        LogUtils.d(this, "ChatActivity", "🚪 Left relay room")
    }

    private fun showErrorDialog() {
        AlertDialog.Builder(this)
            .setTitle("Errore")
            .setMessage("Impossibile aprire la chat. Conversazione non trovata.")
            .setPositiveButton("OK") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun setupActionsToggle() {
        toggleActionsButton = findViewById(R.id.toggle_actions_button)
        sendPositionButton = findViewById(R.id.send_position)
        sendPositionInlineButton = findViewById(R.id.send_position_inline)
        sendVocalButton = findViewById(R.id.send_vocalm)
        sendFileButton = findViewById(R.id.send_file)
        sendPhotoButton = findViewById(R.id.send_photo)
        sendVideoButton = findViewById(R.id.send_video)

        toggleActionsButton.setOnClickListener {
            isExpanded = !isExpanded
            keepLastMessageVisible()

            if (isExpanded) {
                // Check RELAY MODE!!
                val isRelayActive = !prefs.pureSmsMode && signalingManager.isWebSocketAvailable()

                // Check if BOTH parties are in relay (blue color state)
                val isBothInRelay = isRelayActive && signalingManager.isPeerInRoom(phoneNumber)

                // Without the partner the files wait for him, see WaitingFiles
                val canSendFiles = !prefs.pureSmsMode && signalingManager.isConfigured

                // Expand: show action buttons, change button to "-"
                // NO VOCAL FOR NOW:
                // sendVocalButton.visibility = View.VISIBLE
                if (canSendFiles) {
                    sendFileButton.visibility = View.VISIBLE
                    sendVocalButton.visibility = View.VISIBLE
                    sendPhotoButton.visibility = View.VISIBLE
                    sendVideoButton.visibility = View.VISIBLE
                    sendPositionButton.visibility = View.VISIBLE
                } else {
                    // Only one button: there is room for it beside the text field
                    sendPositionInlineButton.visibility = View.VISIBLE
                }
                toggleActionsButton.text = "－"
                LogUtils.d(this, "ChatActivity", "➕ Actions expanded (relay: $isRelayActive, bothInRelay: $isBothInRelay)")
            } else {
                // Collapse: hide action buttons, change button back to "+"
                sendVocalButton.visibility = View.GONE
                sendPositionButton.visibility = View.GONE
                sendPositionInlineButton.visibility = View.GONE
                sendFileButton.visibility = View.GONE
                sendPhotoButton.visibility = View.GONE
                sendVideoButton.visibility = View.GONE
                toggleActionsButton.text = "＋"
                LogUtils.d(this, "ChatActivity", "➖ Actions collapsed")
            }
        }
    }

    /** The row of the buttons makes the list shorter: if we are at the end, we stay there */
    private fun keepLastMessageVisible() {
        if (recyclerView.canScrollVertically(1)) return
        recyclerView.postDelayed({
            val last = adapter.itemCount - 1
            if (!isDestroyed && last >= 0) recyclerView.scrollToPosition(last)
        }, 50)
    }

    private fun setupActionButtons() {
        sendVocalButton.setOnClickListener {
            LogUtils.d(this, "ChatActivity", "🎤 Voice message button clicked")
            startVoiceRecording()
            collapseActions()
        }

        sendPhotoButton.setOnClickListener {
            startPhotoMessage()
        }
        sendVideoButton.setOnClickListener {
            startVideoMessage()
            collapseActions()
        }

        val sendPosition = View.OnClickListener {
            LogUtils.d(this, "ChatActivity", "📎 Send location button clicked")
            escortBar.choose(sendPosition = { sendCurrentLocation() })
            collapseActions()
        }
        sendPositionButton.setOnClickListener(sendPosition)
        sendPositionInlineButton.setOnClickListener(sendPosition)

        sendFileButton.setOnClickListener {
            LogUtils.d(this, "ChatActivity", "📍 Attach file button clicked")
            openFilePicker()
            collapseActions()
        }
    }


    // Location permission launcher
    private lateinit var escortBar: EscortBar

    private val escortPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.values.any { it }) escortBar.prepare()
        else showToast(getString(R.string.location_permission_required), true)
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        when {
            permissions.getOrDefault(Manifest.permission.ACCESS_FINE_LOCATION, false) ||
                    permissions.getOrDefault(Manifest.permission.ACCESS_COARSE_LOCATION, false) -> {
                LogUtils.d(this, "ChatActivity", "📍 Location permission granted")
                getCurrentLocation()
            }
            else -> {
                LogUtils.d(this, "ChatActivity", "📍 Location permission denied")
                Toast.makeText(this, "Location permission required to send position", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Add this method to ChatActivity.kt
    private fun startVoiceRecording() {
        LogUtils.d(this, "ChatActivity", "🎤 Voice message button clicked")

        if (prefs.pureSmsMode) {
            Toast.makeText(this, getString(R.string.voice_relay_required), Toast.LENGTH_SHORT).show()
            return
        }

        // Check for RECORD_AUDIO permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                // Mostra un messaggio che spiega perché serve il permesso
                if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    AlertDialog.Builder(this)
                        .setTitle("Microphone Permission")
                        .setMessage("This app needs microphone access to record voice messages.")
                        .setPositiveButton("OK") { _, _ ->
                            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
                return
            }
        }

        showVoiceRecordingDialog()
    }

    private fun showVoiceRecordingDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_voice_recording, null)

        // HIDE THE STOP BUTTON - we don't need it
        val stopButton = dialogView.findViewById<MaterialButton>(R.id.stop_button)
        stopButton.visibility = View.GONE

        val sendButton = dialogView.findViewById<MaterialButton>(R.id.send_audio_button)
        val discardButton = dialogView.findViewById<MaterialButton>(R.id.discard_audio_button)
        val statusText = dialogView.findViewById<TextView>(R.id.recording_status_text)
        val timerText = dialogView.findViewById<TextView>(R.id.recording_timer)
        val progressBar = dialogView.findViewById<ProgressBar>(R.id.recording_progress)

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(false)
            .create()

        var recordingDuration = 0
        var timerHandler: Handler? = null
        var timerRunnable: Runnable? = null

        isRecording = false
        recordingFile = null
        mediaRecorder = null

        timerRunnable = object : Runnable {
            override fun run() {
                if (isRecording) {
                    recordingDuration = ((System.currentTimeMillis() - recordingStartTime) / 1000).toInt()
                    updateTimerDisplay(timerText, recordingDuration)
                    progressBar.progress = recordingDuration

                    if (recordingDuration >= 300) {
                        statusText.text = getString(R.string.recording_time_limit_reached)
                        stopRecording()
                        Toast.makeText(this@ChatActivity, getString(R.string.recording_time_limit_reached), Toast.LENGTH_LONG).show()
                        sendButton.performClick()
                        return
                    }

                    timerHandler?.postDelayed(this, 1000)
                }
            }
        }

        sendButton.setOnClickListener {
            if (isRecording) {
                stopRecording()
                timerHandler?.removeCallbacks(timerRunnable!!)

                val file = recordingFile
                if (file != null && file.exists() && file.length() > 0) {
                    dialog.dismiss()
                    showFileTransferOptionsDialogForAudio(file, conversation!!)
                } else {
                    Toast.makeText(this, getString(R.string.voice_record_empty), Toast.LENGTH_SHORT).show()
                }
            }
        }

        discardButton.setOnClickListener {
            stopRecording()
            timerHandler?.removeCallbacks(timerRunnable!!)
            recordingFile?.delete()
            Toast.makeText(this, getString(R.string.voice_record_cancelled), Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            timerHandler?.removeCallbacks(timerRunnable!!)
            if (isRecording) {
                stopRecording()
                recordingFile?.delete()
            }
            mediaRecorder?.release()
            mediaRecorder = null
        }

        dialog.show()

        Handler(Looper.getMainLooper()).postDelayed({
            startRecording()
            if (isRecording) {
                recordingDuration = 0
                statusText.text = getString(R.string.recording_in_progress)

                sendButton.visibility = View.VISIBLE
                discardButton.visibility = View.VISIBLE

                progressBar.max = 300
                progressBar.progress = 0
                timerText.text = "00:00"

                recordingStartTime = System.currentTimeMillis()
                timerHandler = Handler(Looper.getMainLooper())
                timerRunnable?.let { timerHandler?.postDelayed(it, 1000) }

                Toast.makeText(this, getString(R.string.recording_started), Toast.LENGTH_SHORT).show()
                LogUtils.d(this, "ChatActivity", "🎤 Recording started automatically: ${recordingFile?.absolutePath}")
            } else {
                statusText.text = getString(R.string.recording_stopped)
                sendButton.visibility = View.VISIBLE
                sendButton.isEnabled = false
                discardButton.visibility = View.VISIBLE
                Toast.makeText(this, getString(R.string.recording_stopped), Toast.LENGTH_SHORT).show()
            }
        }, 300)
    }

    private fun showFileTransferOptionsDialogForAudio(file: File, conversation: ChatConversation) {
        val uri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            file
        )

        val dialogView = layoutInflater.inflate(R.layout.dialog_file_transfer_options, null)

        val fileNameText = dialogView.findViewById<TextView>(R.id.options_file_name)
        val recipientText = dialogView.findViewById<TextView>(R.id.options_recipient)
        val middleRadio = dialogView.findViewById<RadioButton>(R.id.radio_middle)
        val highRadio = dialogView.findViewById<RadioButton>(R.id.radio_high)
        val commentInput = dialogView.findViewById<EditText>(R.id.options_comment)

        // Show audio icon and file name
        val fileName = file.name
        fileNameText.text = "🎵 $fileName"
        recipientText.text = conversation.contactName ?: conversation.phoneNumber

        // Set default selection based on conversation settings
        val hasEncodingPassword = conversation.encodingPassword?.isNotEmpty() == true
        val hasEncryption = conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA

        when {
            hasEncryption -> highRadio.isChecked = true
            else -> middleRadio.isChecked = true
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.send_file_privacy_level))
            .setView(dialogView)
            .setPositiveButton(getString(R.string.send_file)) { _, _ ->
                val privacyLevel = when {
                    middleRadio.isChecked -> FilePrivacyLevel.MIDDLE
                    else -> FilePrivacyLevel.HIGH
                }
                val comment = commentInput.text.toString().trim().takeIf { it.isNotEmpty() }
                // Send with the comment
                sendVoiceFileWithOptions(uri, conversation, privacyLevel, comment)
            }
            .setNegativeButton(getString(R.string.cancel)) { _, _ ->
                // Clean up the recording file if cancelled
                file.delete()
            }
            // A touch beside the panel must not throw it away
            .setCancelable(false)
            .create()

        dialog.show()
    }

    private fun sendVoiceFileWithOptions(
        uri: Uri,
        conversation: ChatConversation,
        privacyLevel: FilePrivacyLevel,
        comment: String?
    ) {
        LogUtils.d(this, "ChatActivity", "🎤 Sending voice file with options: privacy=$privacyLevel, comment=$comment")

        val fileTransferManager = FileTransferManager.getInstance(this)
        fileTransferManager.setChatManager(chatManager)

        // Pass isAudio = true and include the comment
        proceedWithFileSendWithOptions(uri, conversation, privacyLevel, comment, isAudio = true)
    }


    private fun startRecording() {
        try {
            // Verifica che il microfono non sia già in uso
            if (isRecording) {
                LogUtils.d(this, "ChatActivity", "⚠️ Already recording")
                return
            }

            // Crea il file
            recordingFile = OwnRecordings.newFile(this, "voice", "mp4")

            mediaRecorder?.release()
            mediaRecorder = null

            mediaRecorder = MediaRecorder().apply {
                try {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioSamplingRate(44100)
                    //setAudioBitRate(128000)
                    setOutputFile(recordingFile?.absolutePath)

                    prepare()
                    start()
                    isRecording = true
                    recordingStartTime = System.currentTimeMillis()

                    LogUtils.d(this@ChatActivity, "ChatActivity", "✅ Recording started successfully: ${recordingFile?.absolutePath}")
                } catch (e: IllegalStateException) {
                    LogUtils.e(this@ChatActivity, "ChatActivity", "❌ IllegalStateException: ${e.message}", e)
                    isRecording = false
                    recordingFile = null
                    release()
                    mediaRecorder = null
                    Toast.makeText(this@ChatActivity, "Microphone is busy or unavailable", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Failed to start recording: ${e.message}", e)
                    isRecording = false
                    recordingFile = null
                    release()
                    mediaRecorder = null
                    Toast.makeText(this@ChatActivity, "Failed to start recording: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Error setting up recorder: ${e.message}", e)
            isRecording = false
            recordingFile = null
            Toast.makeText(this, "Error setting up recorder", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecording() {
        try {
            if (isRecording && mediaRecorder != null) {
                try {
                    mediaRecorder?.apply {
                        try {
                            stop()
                        } catch (e: Exception) {
                            LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Error stopping recorder: ${e.message}", e)
                            // Ignora l'errore di stop, procedi con il rilascio
                        }
                        try {
                            release()
                        } catch (e: Exception) {
                            LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Error releasing recorder: ${e.message}", e)
                        }
                    }
                } catch (e: Exception) {
                    LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Error in stop: ${e.message}", e)
                } finally {
                    isRecording = false
                    mediaRecorder = null
                    LogUtils.d(this@ChatActivity, "ChatActivity", "✅ Recording stopped: ${recordingFile?.absolutePath}")
                }
            }
        } catch (e: Exception) {
            LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Error in stopRecording: ${e.message}", e)
            isRecording = false
            mediaRecorder = null
        }
    }

    // ========== VIDEO MESSAGE ==========

    private fun startVideoMessage() {
        val problem = when {
            prefs.pureSmsMode -> R.string.video_relay_required
            callManager.isInCall -> R.string.video_not_in_call       // the microphone is in use
            else -> null
        }
        if (problem != null) {
            Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
        } else {
            videoMessageLauncher.launch(VideoMessageActivity.intent(this))
        }
    }

    /** The same panel and the same choice as for voice messages and files */
    // ========== PHOTO MESSAGE ==========

    private fun startPhotoMessage() {
        if (prefs.pureSmsMode) {
            showToast(getString(R.string.photo_relay_required), true)
        } else {
            photoMessageLauncher.launch(PhotoMessageActivity.intent(this))
        }
    }

    /** For what has just been recorded or photographed */
    private fun showOwnFileSendPanel(file: File, chat: ChatConversation, title: String, symbol: String) {
        val panel = layoutInflater.inflate(R.layout.dialog_file_transfer_options, null)
        panel.findViewById<TextView>(R.id.options_file_name).text = "$symbol ${file.name}"
        panel.findViewById<TextView>(R.id.options_recipient).text = chat.contactName ?: chat.phoneNumber
        val highRadio = panel.findViewById<RadioButton>(R.id.radio_high)
        val middleRadio = panel.findViewById<RadioButton>(R.id.radio_middle)
        val hasEncryption = chat.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_SISA
        (if (hasEncryption) highRadio else middleRadio).isChecked = true
        val commentInput = panel.findViewById<EditText>(R.id.options_comment)

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(panel)
            .setPositiveButton(R.string.send_file) { _, _ ->
                val privacyLevel = if (middleRadio.isChecked) FilePrivacyLevel.MIDDLE else FilePrivacyLevel.HIGH
                sendOwnFile(file, chat, privacyLevel, commentInput.text.toString().trim().takeIf { it.isNotEmpty() })
            }
            .setNegativeButton(R.string.cancel) { _, _ -> file.delete() }
            // A touch beside the panel must not throw it away
            .setCancelable(false)
            .show()
    }

    private fun sendOwnFile(
        file: File, chat: ChatConversation, privacyLevel: FilePrivacyLevel, comment: String?
    ) {
        val transferManager = FileTransferManager.getInstance(this)
        transferManager.setChatManager(chatManager)
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        proceedWithFileSendWithOptions(uri, chat, privacyLevel, comment)
    }

    private fun sendVoiceFile(file: File, conversation: ChatConversation) {
        LogUtils.d(this, "ChatActivity", "🎤 Sending voice file: ${file.name}")

        val fileTransferManager = FileTransferManager.getInstance(this)
        fileTransferManager.setChatManager(chatManager)

        val uri = FileProvider.getUriForFile(
            this,
            "${packageName}.fileprovider",
            file
        )

        val privacyLevel = FilePrivacyLevel.MIDDLE
        val comment = "🎵 Voice Message"

        // Pass isAudio = true
        proceedWithFileSendWithOptions(uri, conversation, privacyLevel, comment, isAudio = true)
    }

    private fun openFilePicker() {
        filePickerLauncher.launch("*/*")
    }

    // Add these properties at the top of ChatActivity class
    private var currentFileTransferId: String? = null
    private var currentTransferDialog: AlertDialog? = null
    private var isSignalingInProgress = AtomicBoolean(false)

    private fun handleSelectedFile(uri: Uri, conversation: ChatConversation) {
        if (prefs.pureSmsMode) {
            showToast("File transfer disabled in Pure SMS mode", true)
            return
        }

        val transferManager = FileTransferManager.getInstance(this)

        // Check file size
        val fileSize = getFileSize(uri)
        if (fileSize > transferManager.getMaxFileSize()) {
            showToast(getString(R.string.file_too_large, transferManager.getMaxFileSize() / 1024 / 1024), true)
            return
        }

        // Set chat manager if available
        if (::chatManager.isInitialized) {
            transferManager.setChatManager(chatManager)
        }

        val fileName = getFileNameFromUri(uri)

        // Show options dialog instead of sending immediately
        showFileTransferOptionsDialog(uri, fileName, fileSize, conversation)
    }



    private fun cancelCurrentFileTransfer() {
        currentFileTransferId?.takeIf { it.isNotEmpty() }?.let { transferId ->
            val isCancelled = FileTransferManager.getInstance(this).cancelTransfer(transferId)
            showToast(getString(if (isCancelled) R.string.transfer_cancelled else R.string.transfer_too_late), !isCancelled)
        }
        isSignalingInProgress.set(false)
        currentFileTransferId = null
    }


    /**
     * Get file size from URI
     */
    private fun getFileSize(uri: Uri): Long {
        var cursor = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0) {
                    return it.getLong(sizeIndex)
                }
            }
        }
        return 0L
    }


    private fun getFileNameFromUri(uri: Uri): String {
        var fileName = "unknown"
        val cursor = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) {
                    fileName = it.getString(nameIndex)
                }
            }
        }
        return fileName
    }



    private fun sendCurrentLocation() {
        LogUtils.d(this, "ChatActivity", "📍 Attempting to get current location")

        // Check if location services are enabled
        if (!isLocationEnabled()) {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.location_services_disabled))
                .setMessage(getString(R.string.location_services_disabled_message))
                .setPositiveButton(getString(R.string.open_settings)) { _, _ ->
                    startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
                .setNegativeButton(getString(R.string.cancel), null)
                .show()
            return
        }

        // Check permissions
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                // Request permissions
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
                return
            }
        }

        // Get location
        getCurrentLocation()
    }

    private fun isLocationEnabled(): Boolean {
        val locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        return safeRun(TAG, this, defaultValue = false) {
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    private fun getCurrentLocation() {
        safeRun(
            tag = "ChatActivity",
            context = this,
            onError = { e ->
                LogUtils.e(this, "ChatActivity", "❌ Error in getCurrentLocation", e)
                when (e) {
                    is SecurityException -> {
                        Toast.makeText(this, getString(R.string.location_permission_required), Toast.LENGTH_LONG).show()
                    }
                    else -> {
                        Toast.makeText(this, getString(R.string.location_error), Toast.LENGTH_LONG).show()
                    }
                }
            }
        ) {
            // ✅ VERIFICA ESPLICITA DEI PERMESSI PRIMA DI PROCEDERE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val hasFineLocation = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                val hasCoarseLocation = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

                if (!hasFineLocation && !hasCoarseLocation) {
                    LogUtils.w(this, "ChatActivity", "⚠️ Location permissions not granted")
                    Toast.makeText(this, getString(R.string.location_permission_required), Toast.LENGTH_LONG).show()
                    return@safeRun
                }
            }

            // Main logic wrapped in safeRun
            locationManager = getSystemService(LOCATION_SERVICE) as LocationManager

            // Show progress dialog
            val progressDialog = AlertDialog.Builder(this)
                .setTitle(getString(R.string.getting_location))
                .setMessage(getString(R.string.waiting_for_gps))
                .setCancelable(false)
                .create()
            progressDialog.show()

            // Check which providers are available
            val gpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            val networkEnabled = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)

            if (!gpsEnabled && !networkEnabled) {
                progressDialog.dismiss()
                showLocationSettingsDialog()
                return@safeRun
            }

            // Try to get last known location first (fast)
            val provider = if (gpsEnabled) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER

            // ✅ Questa chiamata ora è protetta dal controllo dei permessi sopra
            val lastLocation = locationManager.getLastKnownLocation(provider)
            if (lastLocation != null && System.currentTimeMillis() - lastLocation.time < 30000) {
                // Location is recent (less than 30 seconds old)
                progressDialog.dismiss()
                sendLocationMessage(lastLocation)
                return@safeRun
            }

            // Request new location update
            isLocationUpdatePending.set(true)

            // Create location listener
            val locationListener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    safeRun(
                        tag = "ChatActivity",
                        context = this@ChatActivity,
                        onError = { e ->
                            LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Error in location change", e)
                            if (isLocationUpdatePending.getAndSet(false)) {
                                progressDialog.dismiss()
                                Toast.makeText(this@ChatActivity,
                                    getString(R.string.location_error),
                                    Toast.LENGTH_LONG).show()
                            }
                        }
                    ) {
                        if (isLocationUpdatePending.getAndSet(false)) {
                            progressDialog.dismiss()
                            locationManager.removeUpdates(this)
                            sendLocationMessage(location)
                        }
                    }
                }

                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}

                override fun onStatusChanged(provider: String, status: Int, extras: Bundle) {
                    safeRun(
                        tag = "ChatActivity",
                        context = this@ChatActivity,
                        onError = { e ->
                            LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Error in status change", e)
                        }
                    ) {
                        if (status == LocationProvider.OUT_OF_SERVICE) {
                            if (isLocationUpdatePending.getAndSet(false)) {
                                progressDialog.dismiss()
                                Toast.makeText(this@ChatActivity,
                                    getString(R.string.location_not_available),
                                    Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }

            // Request single location update
            val activeProvider = if (gpsEnabled) LocationManager.GPS_PROVIDER
            else LocationManager.NETWORK_PROVIDER

            // ✅ Questa chiamata ora è protetta dal controllo dei permessi sopra
            locationManager.requestSingleUpdate(activeProvider, locationListener, Looper.getMainLooper())

            // Set timeout (10 seconds)
            Handler(Looper.getMainLooper()).postDelayed({
                safeRun(
                    tag = "ChatActivity",
                    context = this@ChatActivity,
                    onError = { e ->
                        LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Error in timeout handler", e)
                        progressDialog.dismiss()
                        Toast.makeText(this@ChatActivity,
                            getString(R.string.location_timeout),
                            Toast.LENGTH_LONG).show()
                    }
                ) {
                    if (isLocationUpdatePending.getAndSet(false)) {
                        progressDialog.dismiss()
                        locationManager.removeUpdates(locationListener)
                        Toast.makeText(this@ChatActivity,
                            getString(R.string.location_timeout),
                            Toast.LENGTH_LONG).show()
                    }
                }
            }, 10000)
        }
    }

    private fun sendLocationMessage(location: Location) {
        val latitude = location.latitude
        val longitude = location.longitude

        // With a link to OpenStreetMap (privacy-friendly). As an SMS only the coordinates leave.
        val messageText = PositionText.complete(getString(R.string.i_am_here), latitude, longitude)

        LogUtils.d(this, "ChatActivity", "📍 Sending location message: $messageText")

        // Set the message in the input field and send it
        messageInput.setText(messageText)
        chatActSendMessage()

        Toast.makeText(this,
            getString(R.string.location_sent, latitude, longitude),
            Toast.LENGTH_SHORT).show()
    }

    private fun showLocationSettingsDialog() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.location_services_disabled))
            .setMessage(getString(R.string.location_services_disabled_message))
            .setPositiveButton(getString(R.string.open_settings)) { _, _ ->
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }
    private fun collapseActions() {
        if (isExpanded) {
            isExpanded = false
            sendVocalButton.visibility = View.GONE
            sendPositionButton.visibility = View.GONE
            sendPositionInlineButton.visibility = View.GONE
            sendFileButton.visibility = View.GONE
            sendPhotoButton.visibility = View.GONE
            sendVideoButton.visibility = View.GONE
            toggleActionsButton.text = "+"
            LogUtils.d(this, "ChatActivity", "➖ Actions auto-collapsed after selection")
        }
    }

    fun restartRelayForCurrentChat() {
        if (prefs.pureSmsMode) {
            LogUtils.d(this, "ChatActivity", "⏭️ Pure SMS mode active, skipping relay restart")
            return
        }

        // Same as onCreate
        joinRelayRoom()
        updateToolbarColorForRelay()
        //startRelayMessageListening()

        LogUtils.d(this, "ChatActivity", "🔄 Relay restarted for current chat")
    }

    fun updateToolbarColor() {
        // Reload conversation data to ensure we have the latest
        conversation = getConversationById(conversationId ?: return)

        // Update the toolbar color based on current encryption settings
        val toolbarColorRes = when {
            // Case 1: Default encryption parameters detected
            (conversation?.encryptionScheme.isNullOrEmpty() || conversation?.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) &&
                    (conversation?.encoding == EncryptionMapper.ENCODING_BASE256 || conversation?.encoding.isNullOrEmpty()) &&
                    conversation?.encodingPassword.isNullOrEmpty() ->
                R.color.default_encryption_outgoing

            // Case 2: PlainText configuration
            (conversation?.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) &&
                    (conversation?.encoding == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) &&
                    conversation?.encodingPassword.isNullOrEmpty() ->
                R.color.plaintext_incoming

            // Case 3: All other configurations
            else -> R.color.middle_green
        }

        val toolbar = findViewById<LinearLayout>(R.id.chat_toolbar)
        val gradient = GradientDrawable().apply {
            setColor(ContextCompat.getColor(this@ChatActivity, toolbarColorRes))
        }
        toolbar?.background = gradient

        // Update the reset button icon based on new configuration
        onChatMenuButton()  // This should work since it's in the same class

        LogUtils.d(this, "ChatActivity", "🎨 Toolbar color updated to: $toolbarColorRes")
    }


    // this normally called when the user changes to default
    // actually we want always the gear (settings)
    // because in the settings panel we have already resetConversationToDefault

    /**
     * Duplication of same code in MainActivity (for easyness of use in ChatActivity)
     */
    fun onChatMenuButton() {
        chatMenuButton.setImageResource(R.drawable.ic_settings)
        chatMenuButton.contentDescription = getString(R.string.set_encryption)
        chatMenuButton.setOnClickListener { view ->
            conversation?.let { conv ->
                ChatContextMenuHelper.show(
                    activity = this,
                    conversation = conv,
                    anchorView = view,
                    prefs = prefs,
                    chatManager = chatManager,
                    onConversationModified = {
                        conversation = getConversationById(conversationId ?: return@show)
                        updateToolbarColor()
                        setChatTitle()
                        loadMessages()
                    },
                    onChatDeleted = {
                        finish()
                    }
                )
            }
        }
    }

    // Helper methods to ChatActivity
    private fun deleteChatConversation(conversation: ChatConversation) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete_chat_question))
            .setMessage(getString(R.string.delete_chat_message, conversation.contactName ?: conversation.phoneNumber))
            .setPositiveButton(getString(R.string.yes)) { _, _ ->
                DatabaseActor.getInstance(this).deleteChatConversationWithCallback(
                    phoneNumber = conversation.phoneNumber,
                    conversation.contactName,
                    onSuccess = {
                        showToast(getString(R.string.chat_deleted))
                        finish()
                    },
                    onError = { error ->
                        LogUtils.e("ChatActivity", "❌ Error deleting chat: $error")
                        showToast(getString(R.string.errorwhilechatdeleting), true)
                    }
                )
            }
            .setNegativeButton(getString(R.string.no), null)
            .show()
    }

    private fun getConversationById(conversationId: Long): ChatConversation? {
        LogUtils.d(this, "ChatActivity", "🔍 getConversationById called with ID: $conversationId")

        var result: ChatConversation? = null

        val thread = Thread {
            safeRun(TAG, this,
                onError = { e ->
                    LogUtils.e(this@ChatActivity, "ChatActivity", "❌ Error in thread", e)
                }
            ) {
                LogUtils.d(this@ChatActivity, "ChatActivity", "🧵 Thread query database started")

                // 1. Query database
                val databaseManager = DatabaseManager.getInstance(this@ChatActivity)
                val entity = databaseManager.database.chatConversationDao()
                    .findById(conversationId)

                LogUtils.d(this@ChatActivity, "ChatActivity", "📊 Query result: ${entity != null}")

                if (entity == null) {
                    LogUtils.w(this@ChatActivity, "ChatActivity", "⚠️ Entity NULL for ID: $conversationId")
                    return@Thread
                }

                // 2. Use the existing toDomain() method which handles all fields correctly
                result = entity.toDomain(this@ChatActivity)

                LogUtils.d(this@ChatActivity, "ChatActivity", "✅ Conversation created via toDomain()")

            }
        }

        thread.start()
        thread.join()

        LogUtils.d(this, "ChatActivity", "🏁 getConversationById ended, result=${result != null}")
        return result
    }


    private fun debugSwipeConfiguration() {
        LogUtils.d(this, "ChatActivity", "🔍 DEBUG SWIPE CONFIGURATION:")
        LogUtils.d(this, "ChatActivity", "  MSG_SEQ: $currentMsgSeq")
        LogUtils.d(this, "ChatActivity", "  hasOlderMessages: $hasOlderMessages")
        LogUtils.d(this, "ChatActivity", "  isLoadingMore: $isLoadingMore")
        LogUtils.d(this, "ChatActivity", "  swipeRefreshLayout.isEnabled: ${swipeRefreshLayout.isEnabled}")
        LogUtils.d(this, "ChatActivity", "  swipeRefreshLayout.isRefreshing: ${swipeRefreshLayout.isRefreshing}")
    }

    @SuppressLint("ClickableViewAccessibility", "UnspecifiedRegisterReceiverFlag")
    private fun setupUI() {
        LogUtils.d(this, "ChatActivity", "🔧 setupUI() chiamato")

        syncMsgSeqFromPrefs()
        LogUtils.d(this, "ChatActivity", "✅ MSG_SEQ synchronized: $currentMsgSeq")

        chatTitle = findViewById(R.id.chat_title)
        messageInput = findViewById(R.id.message_input)
        sendButton = findViewById<MaterialButton>(R.id.send_button)
        recyclerView = findViewById(R.id.chat_recycler_view)
        swipeRefreshLayout = findViewById(R.id.swipe_refresh_layout)
        logisticsStatusLine = findViewById(R.id.logistics_status_line)

        // Initialize the reset button
        chatMenuButton = findViewById(R.id.chat_menu_button)

        // forces swipe indicator repositioning:
        swipeRefreshLayout.setProgressViewEndTarget(true, 200)

        // Call updateResetButton after initializing the button
        onChatMenuButton()

        configureSwipeRefreshLayout()
        setupTouchDebugging()


        LogUtils.d(this, "ChatActivity", "✅ SwipeRefreshLayout configured for MSG_SEQ: $currentMsgSeq")

        recyclerView.layoutManager = LinearLayoutManager(this)
        LogUtils.d(this, "ChatActivity", "✅ LayoutManager configured")

        LogUtils.d(this, "ChatActivity", "=== DEBUG UI COMPONENTS ===")
        LogUtils.d(this, "ChatActivity", "recyclerView found: ${recyclerView != null}")
        LogUtils.d(this, "ChatActivity", "swipeRefreshLayout found: ${swipeRefreshLayout != null}")

        // DEBUG: Verifica visibilità SwipeRefreshLayout
        LogUtils.d(this, "ChatActivity", "swipeRefreshLayout visibility: ${swipeRefreshLayout.visibility}")
        LogUtils.d(this, "ChatActivity", "swipeRefreshLayout height: ${swipeRefreshLayout.height}")

        // DEBUG: Verifica layout hierarchy
        val parent = swipeRefreshLayout.parent
        LogUtils.d(this, "ChatActivity", "SwipeRefreshLayout parent: ${parent?.javaClass?.simpleName}")

        LogUtils.d(this, "ChatActivity", "✅ SwipeRefreshLayout configured for MSG_SEQ: $currentMsgSeq")
        debugSwipeConfiguration()

        adapter = ChatMessagesAdapter(
            emptyList(),
            this,
            onMessageLongClick = { message ->
                if (adapter.isSelecting) adapter.toggle(message.id) else showMessageOptions(message)
            },
            onLoadMoreClick = {
                handleSwipeToLoadMore()
            }
        )

        conversation?.let { adapter.setConversation(it) }
        adapter.onSaveAs = { name, file -> askWhereToSave(name, file) }
        OutsideCopies.deleteOld(this)

        adapter.onReceiptStatusUpdated = { position ->
            // Check if this is the last message (or close to it)
            val lastVisiblePosition = (recyclerView.layoutManager as? LinearLayoutManager)?.findLastVisibleItemPosition() ?: -1
            val totalItems = adapter.itemCount

            // Only scroll if the updated message is near the bottom
            if (position >= lastVisiblePosition - 1 || position >= totalItems - 3) {
                recyclerView.smoothScrollToPosition(position)
                LogUtils.d(this@ChatActivity, "ChatActivity", "📜 Scrolled to show receipt at position $position")
            }
        }
        adapter.setMsgSeq(currentMsgSeq)
        LogUtils.d(this, "ChatActivity", "✅ Adapter configured with MSG_SEQ: $currentMsgSeq")

        recyclerView.adapter = adapter
        escortBar = EscortBar(this, { conversation }, escortPermissionLauncher)
        selection = MessageSelection(this, recyclerView, adapter, chatManager,
            chat = { conversation }, reload = { loadMessages() }, filesAreWaiting = { askToTellPartner(it) })

        val isDefaultEncr = isDefaultEncryptionChat()
        adapter.setDefaultEncryptionMode(isDefaultEncr)

        adapter.onContinuationStateChanged = { show, loading ->
            runOnUiThread {
                LogUtils.d(this, "ChatActivity",
                    "🔄 Continuation state changed: show=$show, loading=$loading")
                updateSwipeRefreshVisibility()
            }
        }

        currentFontSize = prefs.getChatFontSize() ?: 14f
        adapter.setFontSize(currentFontSize)
        LogUtils.d(this, "ChatActivity", "✅ Font size loaded: $currentFontSize")

        messageInput.setOnLongClickListener {
            LogUtils.d(this, "ChatActivity", "📋 Show pase options")
            showPasteOptions()
            true
        }

        findViewById<View>(R.id.chat_title)?.setOnClickListener {
            LogUtils.d(this, "ChatActivity", "ℹ️ Show chat info")
            showChatInfo()
        }

        sendButton.setOnClickListener {
            LogUtils.d(this, "ChatActivity", "📤 Start button clicked")
            chatActSendMessage()
        }
        // Setup toggle and action buttons
        setupActionsToggle()
        setupActionButtons()

        findViewById<View>(R.id.back_button).setOnClickListener {
            LogUtils.d(this, "ChatActivity", "⬅️ Back button clicked")
            onBackPressed()
        }

        findViewById<ImageView>(R.id.zoom_in_button).setOnClickListener {
            LogUtils.d(this, "ChatActivity", "🔍 Zoom in clicked")
            increaseFontSize()
        }

        findViewById<ImageView>(R.id.zoom_out_button).setOnClickListener {
            LogUtils.d(this, "ChatActivity", "🔎 Zoom out clicked")
            decreaseFontSize()
        }

        sortOrderButton = findViewById(R.id.sort_order_button)
        if (sortOrderButton != null) {
            setupSortOrderButton()
            LogUtils.d(this, "ChatActivity", "✅ Ordering button configured")
        } else {
            LogUtils.w(this, "ChatActivity", "⚠️ Ordering button not found")
        }

        setupPinchToZoom()
        LogUtils.d(this, "ChatActivity", "✅ Pinch-to-zoom configured")

        val scanSmsButton: ImageButton = findViewById(R.id.scan_sms_button)
        scanSmsButton.setOnClickListener {
            LogUtils.d(this, "ChatActivity", "🔍 SMS Scan button clicked")
            showScanOptionsDialogForThisChat()
        }

        messageInput.setOnFocusChangeListener { view, hasFocus ->
            if (hasFocus && view is EditText) {
                LogUtils.d(this, "ChatActivity", "⌨️ Message input has focus")
                Handler(Looper.getMainLooper()).postDelayed({
                    val status = keyboardSafetyManager.checkKeyboardSafety()
                    LogUtils.d(this, "ChatActivity", "🔐 Keyboard state: $status")
                    if (status == KeyboardSafetyManager.KeyboardSafetyStatus.REJECTED ||
                        status == KeyboardSafetyManager.KeyboardSafetyStatus.IGNORED) {
                        LogUtils.w(this, "ChatActivity", "⚠️ Unsafe keyboard detected")
                        showKeyboardWarning()
                    }
                }, 300)
            } else if (!hasFocus) {
                LogUtils.d(this, "ChatActivity", "⌨️ Message input loose focus")
            }
        }

        // Register broadcast receivers
        val filter = IntentFilter().apply {
            addAction("${Constants.mainpackage}.CHAT_UPDATED")
            addAction("${Constants.mainpackage}.MESSAGE_RECEIPT_UPDATED")
            addAction("${Constants.mainpackage}.MESSAGE_DELETED")
            addAction("${Constants.mainpackage}.MESSAGE_SEEN")
            addAction("${Constants.mainpackage}.FILE_SENT")
        }

        safeRun(TAG, this,
            onError = { e ->
                LogUtils.e(this, "ChatActivity", "❌ Error registering receiver", e)
            }
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(
                        chatUpdateReceiver,
                        filter,
                        RECEIVER_NOT_EXPORTED  // Use NOT_EXPORTED since it's only for internal broadcasts
                    )
                    LogUtils.d(this, "ChatActivity", "✅ Broadcast receiver registered (API >= TIRAMISU)")
                } else {
                    @Suppress("DEPRECATION")
                    registerReceiver(chatUpdateReceiver, filter)
                    LogUtils.d(this, "ChatActivity", "✅ Broadcast receiver registered (API < TIRAMISU)")
                }
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(chatUpdateReceiver, filter)
                LogUtils.d(this, "ChatActivity", "✅ Broadcast receiver registered (API < O)")
            }
        }

        runOnUiThread {
            updateSwipeRefreshVisibility()
            LogUtils.d(this, "ChatActivity", "🔄 Visibility swipe updated")
        }

        LogUtils.d(this, "ChatActivity", "🎉 setupUI() finished with success!")
    }

    private fun setupSortOrderButton() {
        val button = sortOrderButton ?: return
        currentMsgSeq = prefs.msgSeq
        updateSortOrderButton()

        button.setOnClickListener {
            toggleSortOrder()
        }
    }

    private fun toggleSortOrder() {
        val newMsgSeq = if (prefs.msgSeq == 1) 0 else 1
        prefs.msgSeq = newMsgSeq

        currentMsgSeq = newMsgSeq

        updateSortOrderButton()

        Toast.makeText(this,
            if (currentMsgSeq == 1) getString(R.string.sort_order_on)
            else getString(R.string.sort_order_off),
            Toast.LENGTH_SHORT).show()

        loadMessages()
        updateSwipeRefreshVisibility()
    }

    private fun updateSortOrderButton() {
        val button = sortOrderButton ?: return
        val iconRes = if (currentMsgSeq == 1) {
            R.drawable.ic_arrow_downward
        } else {
            R.drawable.ic_arrow_upward
        }
        button.setImageResource(iconRes)
    }

    private fun setupPinchToZoom() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val scaleFactor = detector.scaleFactor
                if (scaleFactor > 1.1f) {
                    increaseFontSize()
                    return true
                } else if (scaleFactor < 0.9f) {
                    decreaseFontSize()
                    return true
                }
                return false
            }
        })

        recyclerView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            false
        }
    }

    private fun loadMessages() {
        if (isLoadingMessages) return
        if (::selection.isInitialized && selection.postponesLoading()) return

        if (conversationId == null) {
            LogUtils.e(this, "ChatActivity", "❌ conversationId is null, messageloading impossible")
            return
        }

        isLoadingMessages = true
        currentMessageOffset = 0
        hasOlderMessages = false
        totalMessageCount = 0
        remainingMessages = 0

        Thread {
            safeRun(TAG, this,
                onError = { e ->
                    LogUtils.e(this, "ChatActivity", "❌ Error loadMessages", e)
                    runOnUiThread {
                        isLoadingMessages = false
                        showToast(this.getString(R.string.errorloadingmessages) )
                    }
                }
            ) {
                LogUtils.d(this, "ChatActivity", "📥 Initial message loading...")
                LogUtils.d(this, "ChatActivity", "🔍 ConversationId: $conversationId")

                val latestMessages = chatManager.getLatestMessagesByConversationId(
                    conversationId!!,
                    Constants.MESSAGES_LIMIT
                )

                totalMessageCount = chatManager.getTotalMessageCountByConversationId(conversationId!!)

                LogUtils.d(this, "ChatActivity",
                    "📊 Loaded messages: ${latestMessages.size}, Total: $totalMessageCount")

                currentMessageOffset = latestMessages.size
                remainingMessages = maxOf(0, totalMessageCount - currentMessageOffset)
                hasOlderMessages = remainingMessages > 0

                runOnUiThread {
                    adapter.updateMessages(latestMessages)
                    adapter.setShowContinuation(
                        show = hasOlderMessages,
                        loading = false,
                        allLoaded = !hasOlderMessages,
                        remainingCount = remainingMessages
                    )

                    if (latestMessages.isNotEmpty()) {
                        scrollToAppropriatePosition()
                    }

                    isLoadingMessages = false

                    LogUtils.d(this, "ChatActivity",
                        "✅ Loaded ${latestMessages.size} messages, " +
                                "total in DB: $totalMessageCount, " +
                                "offset: $currentMessageOffset, " +
                                "remaining: $remainingMessages")
                }

            }
        }.start()
    }

    private fun loadMoreMessages() {
        if (!hasOlderMessages || isLoadingMore) {
            LogUtils.d(this, "ChatActivity",
                "⚠️ loadMoreMessages SKIP: hasOlderMessages=$hasOlderMessages, isLoadingMore=$isLoadingMore")
            swipeRefreshLayout.isRefreshing = false
            return
        }

        isLoadingMore = true
        swipeRefreshLayout.isEnabled = false

        LogUtils.d(this, "ChatActivity", "🔄 loadMoreMessages chiamato")

        adapter.setShowContinuation(
            show = true,
            loading = true,
            allLoaded = false,
            remainingCount = remainingMessages
        )

        Thread {
            safeRun(TAG, this,
                onError = { e ->
                    LogUtils.e(this, "ChatActivity", "❌ Error loadMoreMessages", e)
                    runOnUiThread {
                        adapter.setShowContinuation(
                            show = true,
                            loading = false,
                            allLoaded = false,
                            remainingCount = remainingMessages
                        )
                        adapter.setLoadingState(false)
                        isLoadingMore = false

                        updateSwipeRefreshVisibility()
                        swipeRefreshLayout.isRefreshing = false

                        showToast(this.getString(R.string.errorloadingmessages))
                    }
                }
            ) {
                if (conversationId == null) {
                    LogUtils.e(this, "ChatActivity", "❌ No Conversation ID!")
                    conversationId = conversation?.id
                    if (conversationId == null) {
                        LogUtils.e(this, "ChatActivity", "❌ Impossible to get Conversation ID!")
                        runOnUiThread {
                            adapter.setShowContinuation(
                                show = false,
                                loading = false,
                                allLoaded = true,
                                remainingCount = 0
                            )
                            adapter.setLoadingState(false)
                            isLoadingMore = false
                            swipeRefreshLayout.isRefreshing = false
                            updateSwipeRefreshVisibility()
                        }
                        return@Thread
                    }
                }

                val offsetForQuery = currentMessageOffset

                LogUtils.d(this, "ChatActivity",
                    "📜 Loading more old messages for ID: $conversationId\n" +
                            "📊 Already loaded messages: $currentMessageOffset\n" +
                            "📊 Total in DB: $totalMessageCount\n" +
                            "📊 Remaining: $remainingMessages\n" +
                            "📊 Offset for query: $offsetForQuery")

                val olderMessages = chatManager.getOlderMessagesByConversationId(
                    conversationId!!,
                    Constants.MESSAGES_LIMIT,
                    offsetForQuery
                )

                LogUtils.d(this, "ChatActivity",
                    "✅ Messages loaded by query: ${olderMessages.size}")

                runOnUiThread {
                    if (olderMessages.isEmpty()) {
                        hasOlderMessages = false
                        remainingMessages = 0

                        adapter.setShowContinuation(
                            show = false,
                            loading = false,
                            allLoaded = true,
                            remainingCount = 0
                        )
                        adapter.setLoadingState(false)

                        Toast.makeText(this@ChatActivity,
                            getString(R.string.no_more_messages_to_load),
                            Toast.LENGTH_SHORT).show()

                        LogUtils.d(this, "ChatActivity",
                            "📭 No further message to load")
                    } else {
                        val messagesLoaded = olderMessages.size
                        currentMessageOffset += messagesLoaded
                        remainingMessages = maxOf(0, totalMessageCount - currentMessageOffset)
                        hasOlderMessages = remainingMessages > 0

                        LogUtils.d(this, "ChatActivity",
                            "📈 After loading:\n" +
                                    "  Messages now loaded: $messagesLoaded\n" +
                                    "  New total loaded ones: $currentMessageOffset\n" +
                                    "  New remaining ones: $remainingMessages")

                        adapter.addMoreMessages(olderMessages, currentMsgSeq)
                        adapter.setLoadingState(false)

                        adapter.setShowContinuation(
                            show = hasOlderMessages,
                            loading = false,
                            allLoaded = !hasOlderMessages,
                            remainingCount = remainingMessages
                        )

                        LogUtils.d(this, "ChatActivity",
                            "✅ ${messagesLoaded} older messages added with success")
                    }

                    isLoadingMore = false
                    updateSwipeRefreshVisibility()
                    swipeRefreshLayout.isRefreshing = false
                }

            }
        }.start()
    }


    private fun scrollToAppropriatePosition() {
        val itemCount = adapter.itemCount
        if (itemCount > 0) {
            when (currentMsgSeq) {
                1 -> {
                    recyclerView.smoothScrollToPosition(itemCount - 1)
                    LogUtils.d(this, "ChatActivity",
                        "📜 Scroll at bottom at position: ${itemCount - 1} (MSG_SEQ=1)")
                }
                0 -> {
                    recyclerView.smoothScrollToPosition(0)
                    LogUtils.d(this, "ChatActivity",
                        "📜 Scroll at top at: 0 (MSG_SEQ=0)")
                }
                else -> {
                    recyclerView.smoothScrollToPosition(itemCount - 1)
                }
            }
        }
    }

    private fun increaseFontSize() {
        if (currentFontSize < MAX_FONT_SIZE) {
            currentFontSize += FONT_SIZE_STEP
            applyFontSize()
        } else {
            Toast.makeText(this, getString(R.string.max_font_size_reached), Toast.LENGTH_SHORT).show()
        }
    }

    private fun decreaseFontSize() {
        if (currentFontSize > MIN_FONT_SIZE) {
            currentFontSize -= FONT_SIZE_STEP
            applyFontSize()
        } else {
            Toast.makeText(this, getString(R.string.min_font_size_reached), Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyFontSize() {
        adapter.setFontSize(currentFontSize)
        prefs.setChatFontSize(currentFontSize)

        Toast.makeText(this,
            getString(R.string.font_size_set_to, currentFontSize.toInt()),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showKeyboardWarning() {
        val keyboardManager = KeyboardSafetyManager(this)
        val currentKeyboardId = keyboardManager.getCurrentKeyboardId()
        val keyboardName = keyboardManager.getKeyboardDisplayName()
        val displayKeyboardId = currentKeyboardId ?: getString(R.string.keyboard_unknown)

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.keyboard_warning_title))
            .setMessage(getString(R.string.keyboard_warning_message, keyboardName, displayKeyboardId))
            .setPositiveButton(getString(R.string.keyboard_warning_open_settings)) { dialog, _ ->
                openKeyboardSettings()
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.keyboard_warning_ignore)) { dialog, _ ->
                Toast.makeText(this,
                    getString(R.string.keyboard_warning_ignored),
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
            .setNeutralButton(getString(R.string.keyboard_warning_manage)) { dialog, _ ->
                openKeyboardManagement()
                dialog.dismiss()
            }
            .setCancelable(false)
            .show()
    }

    private fun showPasteOptions() {
        val popup = PopupMenu(this, messageInput)
        val clipboard = getSystemService(ClipboardManager::class.java)

        if (clipboard.hasPrimaryClip()) {
            popup.menu.add(getString(R.string.paste)).setOnMenuItemClickListener {
                messageInput.onTextContextMenuItem(android.R.id.paste)
                true
            }
        }

        if (ChatSafeCopyManager.hasValidSafeCopy(this)) {
            val preview = ChatSafeCopyManager.getPreviewText(this)
            val menuText = if (preview != null) {
                "${getString(R.string.paste_safe)}: \"$preview\""
            } else {
                getString(R.string.paste_safe)
            }

            popup.menu.add(menuText).setOnMenuItemClickListener {
                pasteSafeText()
                true
            }
        }

        if (popup.menu.size() > 0) {
            popup.show()
        }
    }

    private fun pasteSafeText(decodedText: String? = null) {
        safeRun(TAG,this, onError = { e ->
                Toast.makeText(this, getString(R.string.safe_copy_error), Toast.LENGTH_SHORT).show()
                LogUtils.e(this, "ChatActivity", "Error safe paste", e)
                prefs.clearSafeCopyText()
            }) {
            val pastedText = ChatSafeCopyManager.pasteTextSafely(this)
            if (pastedText != null) {
                val start = messageInput.selectionStart
                val end = messageInput.selectionEnd
                val editable = messageInput.text
                editable.replace(start, end, pastedText)
                messageInput.setSelection(start + pastedText.length)
            }
        }
    }

    private fun openKeyboardSettings() {
        safeRun(TAG,this, onError = { e ->
            showToast(getString(R.string.cannot_open_settings), true)
        }) {
            val intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
            startActivity(intent)
        }
    }

    private fun openKeyboardManagement() {
        val intent = Intent(this, KeyboardManagementActivity::class.java)
        startActivity(intent)
    }

    @SuppressLint("WrongViewCast")
    private fun setChatTitle() {
        val titleText = conversation?.contactName ?: PhoneUtils.normalizePhoneNumber(phoneNumber)
        chatTitle.text = titleText
        val toolbar = findViewById<LinearLayout>(R.id.chat_toolbar)
        chatTitle.setTextColor(ContextCompat.getColor(this, android.R.color.white))

        // Color priority: Encryption settings > Relay presence > Default
        val toolbarColorRes = getChatToolbarColor()

        val gradient = GradientDrawable().apply {
            setColor(ContextCompat.getColor(this@ChatActivity, toolbarColorRes))
        }
        toolbar?.background = gradient
        updateLogisticsStatusLine()
    }

    /**
     * Get the appropriate toolbar color based on priority:
     * 1. Encryption parameters (plaintext warning, etc.)
     * 2. Relay room presence (both users in room)
     * 3. Relay registered but peer not present
     * 4. Default encryption or normal mode
     */
    private fun getChatToolbarColor(): Int {
        val conv = conversation ?: return R.color.middle_green
        var color = R.color.middle_green

        // === PRIORITY 1: ENCRYPTION-BASED COLORS ===

        // PlainText configuration - highest priority warning
        if (conv.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_TEXT &&
            conv.encoding == EncryptionMapper.ENCRYPTION_SCHEME_TEXT &&
            conv.encodingPassword.isNullOrEmpty()) {
            LogUtils.d(this, "ChatActivity", "🎨 Toolbar color: PLAINTEXT (orange)")
            return R.color.plaintext_incoming
        }

        // Default encryption parameters detected
        if ((conv.encryptionScheme.isNullOrEmpty() || conv.encryptionScheme == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) &&
            (conv.encoding == EncryptionMapper.ENCODING_BASE256 || conv.encoding.isNullOrEmpty()) &&
            conv.encodingPassword.isNullOrEmpty()) {
            LogUtils.d(this, "ChatActivity", "🎨 Toolbar color: DEFAULT ENCRYPTION (pink)")
            return R.color.default_encryption_outgoing
        }

        // Custom encryption scheme active
        if (!conv.encryptionScheme.isNullOrEmpty() &&
            conv.encryptionScheme != EncryptionMapper.ENCRYPTION_SCHEME_TEXT) {
            LogUtils.d(this, "ChatActivity", "🎨 Toolbar color: CUSTOM ENCRYPTION (green)")
            color = R.color.middle_green
        }

        // === PRIORITY 2: RELAY ROOM PRESENCE ===

        // Check pure SMS mode first
        if (prefs.pureSmsMode) {
            LogUtils.d(this, "ChatActivity", "🎨 Toolbar color: PURE SMS MODE (green)")
            return R.color.middle_green
        }

        if (color == R.color.middle_green) {
            // Check if WebSocket is available (connected to relay server)
            val isWebSocketAvailable = signalingManager.isWebSocketAvailable()

            if (isWebSocketAvailable) {
                // Check if peer is in the same room
                val isPeerInRoom = signalingManager.isPeerInRoom(phoneNumber)
                val roomSize = signalingManager.getRoomSize(phoneNumber)

                LogUtils.d(this, "ChatActivity",
                    "🎨 Relay status - WebSocket: $isWebSocketAvailable, " +
                            "Peer in room: $isPeerInRoom, Room size: $roomSize")

                if (isPeerInRoom) {
                    // Both users in relay room - BLUE
                    LogUtils.d(this, "ChatActivity", "🎨 Toolbar color: BOTH IN RELAY ROOM (blue)")
                    return R.color.blue_relay_both_present
                } else {
                    // Only us in relay room, waiting for peer - GREEN-BLUE/TEAL
                    LogUtils.d(this, "ChatActivity", "🎨 Toolbar color: WAITING FOR PEER (teal)")
                    return R.color.green_blue_relay_registered
                }
            } else {
                LogUtils.d(this, "ChatActivity",
                    "🎨 Relay not available - WebSocket: $isWebSocketAvailable")
            }
        }

        // === PRIORITY 3: DEFAULT ===
        LogUtils.d(this, "ChatActivity", "🎨 Toolbar color: DEFAULT (green)")
        return R.color.middle_green
    }


    private fun chatActSendMessage() {
        val text = messageInput.text.toString().trim()
        if (text.isEmpty()) {
            Toast.makeText(this, getString(R.string.write_message_before_sending), Toast.LENGTH_SHORT).show()
            return
        }

        // Without SIM there is no SMS. The text stays here, instead of getting lost.
        if (!signalingManager.isPeerInRoom(phoneNumber) && !(BuildConfig.DEBUG && prefs.isSmsLoopbackMode()) && !OwnNumber.hasSim(this)) {
            val reason = if (signalingManager.isOnOtherPhone(phoneNumber)) getString(R.string.logistics_other_phone)
                else getString(R.string.no_sim_no_sms, conversation?.contactName ?: phoneNumber)
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
            return
        }

        LogUtils.d(this, "ChatActivity", "✈️ Sending message: '$text', YChat: $isYChat")

        val mid = chatActAddOutgoingMessageToChat(text)
        messageInput.text.clear()
        hideKeyboard()
        checkIfPlaintextAndSendmessageInCurrentChat(text,mid)
    }

    private fun chatActAddOutgoingMessageToChat(text: String): Long {
        LogUtils.d(this, "ChatActivity", "✈️ Creation of outgoing message: '$text'")

        // ✅ CHECK IF THIS IS A WEBRTC SIGNAL - don't show in chat
        if (isWebRtcSignal(text)) {
            LogUtils.d(this, "ChatActivity", "📡 WebRTC signal detected - not showing in chat")
            return -1L // Return invalid ID, don't add to UI
        }

        val messageId = chatManager.generateMessageId()
        val message = ChatMessage(
            id = messageId,
            conversationId = conversation?.id ?: -1,
            text = text,
            sender = phoneNumber,
            senderName = conversation?.contactName,
            isOutgoing = true,
            // The same look as after saving: nothing changes under the eyes
            metadata = conversation?.let { chatManager.outgoingMetadata(it) }
        )

        runOnUiThread {
            adapter.addMessages(listOf(message))
            recyclerView.postDelayed({
                scrollToAppropriatePosition()
            }, 100)
        }

        LogUtils.d(this, "ChatActivity", "✅ Message shown in UI, DB will save it after sending SMS")
        return messageId
    }



    private fun isDefaultEncryptionChat(): Boolean {
        return (conversation?.encryptionScheme == EncryptionMapper.ENCRYPTION_TEXT || conversation?.encryptionScheme?.isEmpty() == true)
                && conversation?.encoding == EncryptionMapper.ENCODING_BASE256
                && conversation?.encodingPassword.isNullOrEmpty()
    }


    private fun checkIfPlaintextAndSendmessageInCurrentChat(text: String, messageid: Long) {
        val conversation =
            this.conversation?:
                runBlocking {
                databaseActor.getChatConversation(phoneNumber)
            }
        val encryptionScheme = conversation?.encryptionScheme
        val encodingScheme = conversation?.encoding
        val schemeToUse = encryptionScheme?.isNotEmpty() ?: prefs.decodingScheme

        if (schemeToUse == EncryptionMapper.ENCRYPTION_SCHEME_TEXT
            && encodingScheme == EncryptionMapper.ENCRYPTION_SCHEME_TEXT) {
            showPlaintextWarningDialog(text,conversation,messageid)
        } else {
            Thread {
                if (conversation!=null)
                    chatManager.sendMessage(this, conversation, text, messageid)
            }.start()
        }
    }

    private fun showPlaintextWarningDialog(text: String, conversation: ChatConversation, messageid:Long) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.plaintext_warning_title))
            .setMessage(getString(R.string.plaintext_warning_message))
            .setPositiveButton(getString(R.string.send_anyway)) { dialog, _ ->
                sendSmsMessage(text,conversation,messageid)
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.cancel)) { dialog, _ ->
                //showEncryptionOptionsDialog(text)
                dialog.dismiss()
            }
            .setNeutralButton(getString(R.string.cancel)) { dialog, _ ->
                dialog.dismiss()
            }
            .show()
    }



    private fun sendSmsMessage(text: String, conversation: ChatConversation, messageId: Long) {
        val chatManager = ChatManager(this)
        val result = chatManager.sendMessage(this, conversation, text, messageId)

        if (result.isSent) {
            showToast(getString(R.string.message_sent), false)
        } else {
            showToast(getString(R.string.sms_send_failed), true)
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm.hideSoftInputFromWindow(messageInput.windowToken, 0)
    }

    private fun showMessageOptions(message: ChatMessage) {
        val popup = PopupMenu(this, findViewById(R.id.chat_title))

        popup.menu.add(getString(R.string.selection_start)).setOnMenuItemClickListener {
            hideKeyboard()
            selection.start(message)
            true
        }

        popup.menu.add(getString(R.string.zoom_in)).setOnMenuItemClickListener {
            increaseFontSize()
            true
        }

        popup.menu.add(getString(R.string.zoom_out)).setOnMenuItemClickListener {
            decreaseFontSize()
            true
        }

        popup.menu.add(getString(R.string.separator)).isEnabled = false

        // A call: there is nothing to send or to decrypt
        if (ChatMessageView(message).isLine) {
            popup.menu.add(getString(R.string.copy_text)).setOnMenuItemClickListener {
                copyToClipboard(message.text)
                true
            }
            popup.menu.add(getString(R.string.delete_message)).setOnMenuItemClickListener {
                deleteMessage(message)
                true
            }
            popup.show()
            return
        }

        val isFileTransfer = message.metadata?.get("type")=="file_transfer"
        if (isFileTransfer) {
            //popup.menu.add(getString(R.string.separator)).isEnabled = false

            popup.menu.add(getString(R.string.change_file_encryption)).setOnMenuItemClickListener {
                showFileEncryptionOptions(message)
                true
            }

            popup.menu.add(getString(R.string.save_as)).setOnMenuItemClickListener {
                adapter.saveAs(message)
                true
            }
        }
        if (ChatMessageView(message).isWaiting) {
            popup.menu.add(getString(R.string.file_tell_send)).setOnMenuItemClickListener {
                conversation?.let { askToTellPartner(it, isWanted = true) }
                true
            }
        }
        if (!isFileTransfer) {  // resend only for normal messages (for the moment)
            popup.menu.add(getString(R.string.menu_resend_msg)).setOnMenuItemClickListener {
                resendMessage(message.text, message.id)
                true
            }
        }

        popup.menu.add(getString(R.string.copy_text)).setOnMenuItemClickListener {
            copyToClipboard(message.text)
            true
        }

        popup.menu.add(getString(R.string.menu_copy_safe)).setOnMenuItemClickListener {
            copyMessageSafely(message.text)
            true
        }

        // Retract (unsend) for the partner — relay messages only, sent OR received.
        // Relay-delivered content leaves no SMS on the partner's phone, so this is a true removal.
        // A document/voice/video is matched by its shared file_id; a text message by its shared id
        // (our own id if we sent it, the stored tx_id if we received it).
        // The 50-window limit only matters when the partner must SCAN: that's for a message WE sent
        // (the partner looks up its received copy by tx_id among its latest 50). For a message we
        // received, the partner finds its own sent copy by id directly (fast path), so no limit there.
        val withinScanWindow = !message.isOutgoing || adapter.countNewer(message) < 50
        val retractFileId: String? =
            if (message.metadata?.get("type") == "file_transfer" || message.metadata?.get("is_FT") == "true")
                message.metadata?.get("file_id") else null
        val retractMuid: Long? = if (message.isOutgoing) message.id
            else message.metadata?.get(SeenReceipts.KEY_SENDER_ID)?.toLongOrNull()
        val isRelayText = message.metadata?.get("crr") == "R" && retractMuid != null
        if (withinScanWindow && (retractFileId != null || isRelayText)) {
            popup.menu.add(getString(R.string.menu_retract)).setOnMenuItemClickListener {
                val conv = conversation ?: return@setOnMenuItemClickListener true
                GlobalScope.launch(Dispatchers.IO) {
                    // Send (or queue if the partner is offline); the local copy is removed either way.
                    val sent = if (retractFileId != null)
                        chatManager.sendOrQueueRetract(conv, -1L, retractFileId)
                    else
                        chatManager.sendOrQueueRetract(conv, retractMuid ?: -1L, null)
                    chatManager.deleteMessage(message.id)
                    runOnUiThread {
                        loadMessages()
                        showToast(getString(if (sent) R.string.message_retracted else R.string.op_queued), !sent)
                    }
                }
                true
            }
        }

        // Edit (modifica) — only our own relay messages: the text body, or an object's comment.
        val editFileId: String? =
            if (message.metadata?.get("type") == "file_transfer" || message.metadata?.get("is_FT") == "true")
                message.metadata?.get("file_id") else null
        val canEditText = message.isOutgoing && editFileId == null && message.metadata?.get("crr") == "R"
        val canEditComment = message.isOutgoing && editFileId != null
        if (withinScanWindow && (canEditText || canEditComment)) {
            popup.menu.add(getString(R.string.menu_edit)).setOnMenuItemClickListener {
                val conv = conversation ?: return@setOnMenuItemClickListener true
                val current = if (canEditComment) (message.metadata?.get("comment") ?: "") else message.text
                showEditMessageDialog(current) { newText ->
                    GlobalScope.launch(Dispatchers.IO) {
                        val sent = if (canEditComment)
                            chatManager.editCommentAndSend(conv, message.id, editFileId!!, newText)
                        else
                            chatManager.editTextAndSend(conv, message.id, newText)
                        runOnUiThread {
                            loadMessages()
                            showToast(if (sent) getString(R.string.message_edited) else getString(R.string.op_queued), !sent)
                        }
                    }
                }
                true
            }
        }

        popup.menu.add(getString(R.string.delete_message)).setOnMenuItemClickListener {
            deleteMessage(message)
            true
        }


        popup.show()
    }

    /** Small dialog to edit a message's text (or an object's comment), pre-filled with the current value. */
    private fun showEditMessageDialog(current: String, onConfirm: (String) -> Unit) {
        val input = EditText(this)
        input.setText(current)
        input.setSelection(current.length)
        val pad = dpToPx(16)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.menu_edit))
            .setView(layout)
            .setPositiveButton(getString(R.string.save)) { _, _ ->
                val t = input.text.toString().trim()
                if (t.isNotEmpty()) onConfirm(t)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun copyMessageSafely(text: String) {
        safeRun(TAG,this@ChatActivity, onError = { e ->
            showToast(getString(R.string.safe_copy_error), false)
            LogUtils.e(this, "ChatActivity", "Error safe copy", e)
        }) {
            val success = ChatSafeCopyManager.copyTextSafely(this, text)
            if (success) {
                showToast(getString(R.string.safe_copy_success), false)
            } else {
                showToast(getString(R.string.safe_copy_error), false)
            }
        }
    }

    private fun showFileEncryptionOptions(message: ChatMessage) {
        // TODO: Implement file encryption options dialog
        Toast.makeText(this, "Change File Encryption - Coming soon", Toast.LENGTH_SHORT).show()
    }

    private fun askWhereToSave(name: String, file: ChatFile) {
        toSave = file
        try {
            saveAsLauncher.launch(OutsideCopies.askWhere(name))
        } catch (e: ActivityNotFoundException) {
            toSave = null
            showToast(getString(R.string.save_failed), true)
        }
    }

    private fun saveCopy(file: ChatFile, target: Uri) {
        val application = applicationContext
        GlobalScope.launch(Dispatchers.IO) {
            val isSaved = OutsideCopies.write(application, file, target)
            withContext(Dispatchers.Main) {
                showToast(getString(if (isSaved) R.string.saved_outside_nook else R.string.save_failed), !isSaved)
            }
        }
    }

    private fun resendMessage(text: String, messageId: Long) {
        if (this.conversation != null) {
            //text containst prolog - cleanup text / avoid duplicating prolog
            val cleantext = withoutIndicator(text)
            chatManager.sendMessage(this, this.conversation!!, cleantext, messageId)
        }
    }


    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText(getString(R.string.message), text)
        clipboard.setPrimaryClip(clip)
        showToast(getString(R.string.text_copied))
    }

    private fun deleteMessage(message: ChatMessage) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete_message_question))
            .setMessage(getString(R.string.do_you_really_want_to_delete_this_message))
            .setPositiveButton(getString(R.string.yes)) { dialog, _ ->
                // Remember the deletion so the SMS catch-up won't re-import it later
                if (!message.isOutgoing) {
                    conversation?.let { DeletedSmsTombstones.add(this, it.phoneNumber, message.timestamp) }
                }
                val success = chatManager.deleteMessage(message.id.toLong())
                if (success) {
                    loadMessages()
                    showToast("Message deleted")
                } else {
                    showToast( "Error deleting message", true)
                }
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.no), null)
            .show()
    }

    private fun showChatInfo() {
        val info = """
            📱 ${getString(R.string.chat)}: ${if (isYChat) "Y-Chat" else "SMS"}
            ${getString(R.string.number_id)}: $phoneNumber
            ${getString(R.string.messages)}: ${conversation?.messages?.size ?: 0}
            ${getString(R.string.unread)}: ${conversation?.unreadCount ?: 0}
            ${getString(R.string.sort_order_button)}: ${if (currentMsgSeq == 1) getString(R.string.sort_order_on) else getString(R.string.sort_order_off)}
        """.trimIndent()

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.chat_info))
            .setMessage(info)
            .setPositiveButton(getString(R.string.ok), null)
            .show()
    }

    private fun showScanOptionsDialogForThisChat() {
        if (!::phoneNumber.isInitialized) {
            Toast.makeText(this, "Errore: chat invalid", Toast.LENGTH_SHORT).show()
            return
        }

        val contactName = conversation?.contactName ?: phoneNumber
        // Durate <= 48h tolte: le copre già il catch-up automatico (finestra fissa di 2 giorni).
        val options = arrayOf(
            this.getString(R.string.lasthours_scan_days, 3),
            this.getString(R.string.lasthours_scan_days, 7),
            // riga vuota davanti per staccarlo da "7 giorni"
            "\n" + this.getString(R.string.smsscanduration_personalized)
        )

        // Crea una view semplice programmaticamente
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dpToPx(16)
            setPadding(padding, padding, padding, padding)
        }

        val explanation = TextView(this).apply {
            text = context.getString(R.string.import_explanation)
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.gray_3))
            setPadding(0, 0, 0, dpToPx(16))
        }

        layout.addView(explanation)

        AlertDialog.Builder(this)
            .setTitle("Scansione SMS da $contactName")
            .setView(layout)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startSmsScanForThisChat(72, rangeLabel = options[0])    // 3 giorni
                    1 -> startSmsScanForThisChat(168, rangeLabel = options[1])   // 7 giorni
                    2 -> showCustomScanDialogForThisChat()
                }
            }
            .setNegativeButton("Annulla", null)
            .show()
    }

    // Helper function
    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    private fun showCustomScanDialogForThisChat() {
        if (!::phoneNumber.isInitialized) return

        val contactName = conversation?.contactName ?: phoneNumber
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_NUMBER
        input.hint = "3"   // giorni
        // Same padding as the main scan-options panel, so it looks consistent
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dpToPx(16)
            setPadding(padding, padding, padding, padding)
            addView(input)
        }

        AlertDialog.Builder(this)
            .setTitle(this.getString(R.string.personalized_sms_scanning, contactName))
            .setMessage(this.getString(R.string.howmanydaysbackcheck))
            .setView(layout)
            .setPositiveButton(this.getString(R.string.start)) { _, _ ->
                val daysText = input.text.toString()
                if (daysText.isNotEmpty()) {
                    val days = daysText.toIntOrNull()
                    if (days != null && days > 0) {
                        // Long periods are expressed in days; convert to hours for the scanner.
                        startSmsScanForThisChat(days * 24, rangeLabel = this.getString(R.string.lasthours_scan_days, days))
                    } else {
                        showToast(this.getString(R.string.insert_a_valid_number))
                    }
                }
            }
            .setNegativeButton(this.getString(R.string.cancel), null)
            .show()
    }

    /** On opening a chat, quietly re-import any SMS of this contact the live receiver missed. */
    private fun silentCatchUpThisChat() {
        if (!::phoneNumber.isInitialized) return
        Thread {
            safeRun(TAG, this@ChatActivity) {
                val result = SmsScanner(this@ChatActivity).scanMissingSmsForContact(phoneNumber, SmsScanner.CATCHUP_HOURS)
                if (result.processed > 0) runOnUiThread {
                    if (!isFinishing && !isDestroyed) loadMessages()
                }
            }
        }.start()
    }

    private fun startSmsScanForThisChat(hoursBack: Int, dummymessageid: Long = -1L, multipartMsgTimestamp: Long = 0, multipartcount: Int = 1, skipWarning: Boolean = false, rangeLabel: String? = null) {
        if (!::phoneNumber.isInitialized) {
            LogUtils.e(this, "ChatActivity", "❌ phoneNumber not initialized")
            showToast(this.getString(R.string.error_chat_invalid))
            return
        }

        // A deep manual scan can re-surface received SMS deleted from NooK+ more than 48h ago
        // (tombstones beyond that window are pruned). Warn once before going further back.
        if (hoursBack > SmsScanner.CATCHUP_HOURS && !skipWarning) {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.deep_scan_warning_title))
                .setMessage(getString(R.string.deep_scan_warning_message))
                .setPositiveButton(getString(R.string.start)) { _, _ ->
                    startSmsScanForThisChat(hoursBack, dummymessageid, multipartMsgTimestamp, multipartcount, skipWarning = true, rangeLabel = rangeLabel)
                }
                .setNegativeButton(getString(R.string.cancel), null)
                .show()
            return
        }

        val contactName = conversation?.contactName ?: phoneNumber
        // Shown to the user in the same unit they picked (e.g. "3 days"); falls back to hours.
        val label = rangeLabel ?: this.getString(R.string.lasthours_scan_hours, hoursBack)
        LogUtils.d(this, "ChatActivity",
            "🎯 Start scanning for: $contactName ($phoneNumber) - last $hoursBack hours")

        val progressDialog = AlertDialog.Builder(this)
            .setTitle(this.getString(R.string.scanning))
            .setMessage("$contactName · $label")
            .setCancelable(false)
            .create()

        progressDialog.show()

        Thread {
            safeRun(TAG,this@ChatActivity, onError = { e ->
                LogUtils.e(this, "ChatActivity", "❌ Error scanning", e)
                runOnUiThread {
                    progressDialog.dismiss()
                    showErrorForThisChat(e, contactName)
                }
            }) {
                LogUtils.d(this, "ChatActivity", "🧵 Scanning Thread started")
                val scanner = SmsScanner(this@ChatActivity)
                val result = scanner.scanMissingSmsForContact(
                    phoneNumber,
                    hoursBack
                )

                LogUtils.d(this, "ChatActivity",
                    "📊 Results for $phoneNumber: ${result.processed} new SMS's")

                runOnUiThread {
                    progressDialog.dismiss()
                    showResultsForThisChat(result, label, contactName)
                }
            }
        }.start()
    }

    private fun showResultsForThisChat(
        result: SmsScanner.ScanResult,
        rangeLabel: String,
        contactName: String
    ) {
        val builder = AlertDialog.Builder(this)

        when {
            result.error != null -> {
                builder.setTitle(this.getString(R.string.error))
                    .setMessage(this.getString(R.string.errorscaningfor, contactName, result.error))
                    .setPositiveButton(this.getString(R.string.ok), null)
            }
            result.processed > 0 -> {
                builder.setTitle(this.getString(R.string.scanning_completed))
                    .setMessage(
                                this.getString(R.string.scanning_results_for, contactName)+"\n\n" +
                                this.getString(R.string.sms_total_scanned, result.totalScanned) + "\n" +
                                this.getString(R.string.sms_processed, result.processed) + "\n" +
                                this.getString(R.string.scanning_sms_decrypted, result.decrypted) + "\n" +
                                this.getString(R.string.scanning_sms_plaintext, result.plaintext) + "\n" +
                                this.getString(R.string.scanning_sms_present, result.alreadyExist) + "\n" +
                                this.getString(R.string.scanning_sms_errors, result.errors)
                    )
                    .setPositiveButton(this.getString(R.string.ok)) { dialog, _ ->
                        dialog.dismiss()
                    }
            }
            else -> {
                builder.setTitle(this.getString(R.string.scanning_sms_no_sms_found))
                    .setMessage("$contactName · $rangeLabel")
                    .setPositiveButton(this.getString(R.string.ok), null )
            }
        }

        builder.show()
    }

    private fun showErrorForThisChat(e: Exception, contactName: String) {
        AlertDialog.Builder(this)
            .setTitle(this.getString(R.string.scanning_error))
            .setMessage(this.getString(R.string.scanning_error_for,contactName,e.message))
            .setPositiveButton(this.getString(R.string.ok), null)
            .show()
    }



    override fun onResume() {
        super.onResume()
        isChatForeground = true
        markAsRead()
        loadMessages()
        EscortManager.getInstance(this).onScreen()
        if (::escortBar.isInitialized) escortBar.show()
        startTransferBars()
        watchSeenMessages()

        if (!prefs.pureSmsMode) {
            // If the connection is alive this only asks who is in the room
            joinRelayRoom()
            signalingManager.requestRoomMembers()
        }
    }

    override fun onPause() {
        super.onPause()
        AppStateTracker.onActivityPaused(this)
        transferBarsJob?.cancel()
        seenJob?.cancel()
        // Without the relay: what has just been read, now and not at the next opening
        conversation?.let { chat ->
            GlobalScope.launch(Dispatchers.IO) {
                safeRunSuspend(TAG, applicationContext) {
                    SeenReceipts.getInstance(applicationContext).sendWaiting(chat.id, chat.phoneNumber, isLeaving = true)
                }
            }
        }

        isChatForeground = false
    }

    override fun onStop() {
        super.onStop()
        adapter.stopAudio()
        AppStateTracker.onActivityStopped(this)
        AppStateTracker.clearCurrentActivity(this)
    }

    override fun onDestroy() {
        markAsRead()
        MainActivity.conversation = null

        // Unregister receivers to prevent memory leaks
        safeRun(TAG,this@ChatActivity) {
            unregisterReceiver(chatUpdateReceiver)
        }

        // Stop WebSocket state monitor
        webSocketStateMonitorJob?.cancel()
        webSocketStateMonitorJob = null

        // Leave relay room
        if (this::signalingManager.isInitialized) {
            leaveRelayRoom()
            relayPollingJob?.cancel()
        }

        // Stop memory monitor
        if (BuildConfig.DEBUG && this::memoryMonitor.isInitialized) {
            memoryMonitor.stopMonitoring()
            LogUtils.d(this, "ChatActivity", "📊 Memory monitor stopped")
        }

        super.onDestroy()
    }

    private fun markAsRead() {
        LogUtils.d(this, "ChatActivity", "📱 markAsRead for chat: $phoneNumber")
        chatManager.resetUnreadCount(phoneNumber)
    }

    private fun syncMsgSeqFromPrefs() {
        currentMsgSeq = prefs.msgSeq
        LogUtils.d(this, "ChatActivity", "🔄 MSG_SEQ synchronized: $currentMsgSeq")
    }


    private fun configureSwipeRefreshLayout() {
        LogUtils.d(this, "ChatActivity", "🔄 Configuration SwipeRefreshLayout for MSG_SEQ: $currentMsgSeq")

        debugSwipeConfiguration()

        // ⭐⭐ FORZA L'ABILITAZIONE INIZIALE ⭐⭐
        swipeRefreshLayout.isEnabled = true

        // Configura l'offset del progresso in base a MSG_SEQ
        when (currentMsgSeq) {
            1 -> {
                // MSG_SEQ=1: Ordinamento normale (ultimo in fondo)
                // Swipe verso il BASSO per caricare messaggi più vecchi
                swipeRefreshLayout.setProgressViewOffset(false, 0, 100)
                LogUtils.d(this, "ChatActivity", "⬇️ Swipe enabled (MSG_SEQ=1)")
            }
            0 -> {
                // MSG_SEQ=0:  No swipe!!! It does not function towards top
                swipeRefreshLayout.setProgressViewOffset(true, 0, 100)
                // Alternativa: prova con setDistanceToTriggerSync
                swipeRefreshLayout.setDistanceToTriggerSync(100)
            }
        }

        swipeRefreshLayout.setColorSchemeResources(
            android.R.color.holo_blue_bright,
            android.R.color.holo_green_light,
            android.R.color.holo_orange_light,
            android.R.color.holo_red_light
        )

        swipeRefreshLayout.setOnRefreshListener {
            LogUtils.d(this, "ChatActivity", "👆 OnRefreshListener called for MSG_SEQ: $currentMsgSeq")
            handleSwipeToLoadMore()
        }

        // ⭐⭐ FORZA IL CALCOLO DELLE DIMENSIONI ⭐⭐
        swipeRefreshLayout.post {
            LogUtils.d(this, "ChatActivity", "📏 Initial dimensions SwipeRefreshLayout: ${swipeRefreshLayout.width}x${swipeRefreshLayout.height}")

            if (swipeRefreshLayout.height == 0) {
                LogUtils.w(this, "ChatActivity", "⚠️ Hight 0, enforce measuring!")
                swipeRefreshLayout.layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
                swipeRefreshLayout.requestLayout()
            }
        }

        updateSwipeRefreshVisibility()

        LogUtils.d(this, "ChatActivity", "✅ SwipeRefreshLayout configured for MSG_SEQ: $currentMsgSeq")
    }

    private fun setupTouchDebugging() {
        // Aggiungi un touch listener per debug
        swipeRefreshLayout.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    LogUtils.d(this, "ChatActivity", "🖐️ ACTION_DOWN - Y: ${event.y}")
                    LogUtils.d(this, "ChatActivity", "📏 View height: ${view.height}, Enabled: ${view.isEnabled}")
                }
                MotionEvent.ACTION_MOVE -> {
                    LogUtils.d(this, "ChatActivity", "🔄 ACTION_MOVE - Y: ${event.y}, DeltaY: ${event.y - view.height/2}")
                }
                MotionEvent.ACTION_UP -> {
                    LogUtils.d(this, "ChatActivity", "👆 ACTION_UP - Y: ${event.y}")
                }
            }
            false // Non consumiamo l'evento
        }

        // Aggiungi anche al RecyclerView per debug
        recyclerView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                LogUtils.d(this, "ChatActivity", "🖐️ RecyclerView TOUCH - Y: ${event.y}")
            }
            false
        }
    }


    private fun updateSwipeRefreshVisibility() {
        runOnUiThread {
            LogUtils.d(this, "ChatActivity", "🔄 updateSwipeRefreshVisibility chiamato")

            val shouldEnable = hasOlderMessages && !isLoadingMore

            LogUtils.d(this, "ChatActivity",
                "📊 State for enabling swipe: hasOlderMessages=$hasOlderMessages, " +
                        "isLoadingMore=$isLoadingMore, shouldEnable=$shouldEnable")

            swipeRefreshLayout.isEnabled = shouldEnable

            if (!shouldEnable) {
                swipeRefreshLayout.isRefreshing = false
                LogUtils.d(this, "ChatActivity", "⏹️ SwipeRefreshLayout disabled")
            } else {
                LogUtils.d(this, "ChatActivity", "✅ SwipeRefreshLayout enabled")
            }

            // ⭐⭐ ENFORCE LAYOUT REDESIGN ⭐⭐
            swipeRefreshLayout.post {
                // Verifica le dimensioni dopo il layout
                if (swipeRefreshLayout.height == 0) {
                    LogUtils.w(this, "ChatActivity", "⚠️ SwipeRefreshLayout has still height 0!")
                    // Forza il calcolo delle dimensioni
                    swipeRefreshLayout.measure(
                        View.MeasureSpec.makeMeasureSpec(swipeRefreshLayout.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                    )
                }
                LogUtils.d(this, "ChatActivity",
                    "📏 Dimensions SwipeRefreshLayout: ${swipeRefreshLayout.width}x${swipeRefreshLayout.height}")
            }

            debugSwipeConfiguration()
        }
    }


    private fun handleSwipeToLoadMore() {
        LogUtils.d(this, "ChatActivity", "👆 handleSwipeToLoadMore called, MSG_SEQ: $currentMsgSeq")

        if (isLoadingMore) {
            LogUtils.d(this, "ChatActivity", "⚠️ Already loading, ignore swipe")
            swipeRefreshLayout.isRefreshing = false
            return
        }

        if (!hasOlderMessages) {
            LogUtils.d(this, "ChatActivity", "📭 No older message to load")
            swipeRefreshLayout.isRefreshing = false

            runOnUiThread {
                Toast.makeText(
                    this,
                    getString(R.string.no_more_messages_to_load),
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }

        LogUtils.d(this, "ChatActivity", "🎯 Swipe gesture triggers loadMoreMessages")
        loadMoreMessages()
    }



    private fun testTurnServers() {
        val transferManager = FileTransferManagerWRAPPER.getInstance(this)

        // Check if WebRTC is initialized
        if (!transferManager.isReadyForTransfer()) {
            // Show dialog asking to initialize
            AlertDialog.Builder(this)
                .setTitle("Initialize WebRTC?")
                .setMessage("TURN server test requires WebRTC initialization. Continue?")
                .setPositiveButton("Yes") { _, _ ->
                    showToast("Initializing WebRTC...", false)
                    GlobalScope.launch(Dispatchers.IO) {
                        val initialized = transferManager.initializeIfNeeded()
                        withContext(Dispatchers.Main) {
                            if (initialized) {
                                performTurnServerTest(transferManager)
                            } else {
                                showToast("Failed to initialize WebRTC", true)
                            }
                        }
                    }
                }
                .setNegativeButton("No", null)
                .show()
            return
        }

        performTurnServerTest(transferManager)
    }

    private fun performTurnServerTest(transferManager: FileTransferManagerWRAPPER) {
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Testing TURN Servers")
            .setMessage("Checking connectivity to TURN servers...")
            .setCancelable(false)
            .create()
        progressDialog.show()

        // Call the WebRTCFileTransferManager's method
        transferManager.testTurnServerConnectivity { success, message ->
            runOnUiThread {
                progressDialog.dismiss()

                AlertDialog.Builder(this)
                    .setTitle(if (success) "✅ TURN Test Results" else "❌ TURN Test Results")
                    .setMessage(message)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

     private fun updateLogisticsStatusLine() {
        val statusText: String
        val backgroundColor: Int

        val needsOwnNumber = isOwnNumberMissing && !prefs.pureSmsMode && signalingManager.isConfigured
        val isElsewhere = !needsOwnNumber && !prefs.pureSmsMode && signalingManager.isOnOtherPhone(phoneNumber)
        logisticsStatusLine.textSize = if (needsOwnNumber || isElsewhere) 14f else 8f      // these must be read
        if (needsOwnNumber) logisticsStatusLine.setOnClickListener { askOwnNumber() }
        else if (isElsewhere) logisticsStatusLine.setOnClickListener { restartRelayForCurrentChat() }
        else {
            logisticsStatusLine.setOnClickListener(null)
            logisticsStatusLine.isClickable = false
        }

        when {
            needsOwnNumber -> {
                statusText = getString(R.string.logistics_own_number)
                backgroundColor = ContextCompat.getColor(this, getEncryptionBasedColor())
            }
            isElsewhere -> {
                statusText = getString(R.string.logistics_other_phone)
                backgroundColor = ContextCompat.getColor(this, getEncryptionBasedColor())
            }
            // Pure SMS mode or WebSocket not available
            prefs.pureSmsMode || !signalingManager.isWebSocketAvailable() -> {
                statusText = getString(R.string.logistics_sms)
                backgroundColor = ContextCompat.getColor(this, getEncryptionBasedColor())
            }
            // Peer is in relay room
            signalingManager.isPeerInRoom(phoneNumber) -> {
                statusText = if (solutions.semweb.nook.relaying.RelayConfig.isCustomEnabled(this))
                    getString(R.string.logistics_relay_active_custom)
                else
                    getString(R.string.logistics_relay_active)
                backgroundColor = ContextCompat.getColor(this, R.color.blue_relay_both_present)
            }
            // Connected to relay but peer not in room
            else -> {
                statusText = getString(R.string.logistics_relay_registered)
                backgroundColor = ContextCompat.getColor(this, R.color.green_blue_relay_registered)
            }
        }

        logisticsStatusLine.text = statusText
        logisticsStatusLine.visibility = View.VISIBLE
        logisticsStatusLine.setBackgroundColor(backgroundColor)
        updateCallButton()

        LogUtils.d(this, "ChatActivity",
            "📊 Status line updated: $statusText")
    }

    private fun showFileTransferOptionsDialog(uri: Uri, fileName: String, fileSize: Long, conversation: ChatConversation) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_file_transfer_options, null)

        val fileNameText = dialogView.findViewById<TextView>(R.id.options_file_name)
        val recipientText = dialogView.findViewById<TextView>(R.id.options_recipient)
        val middleRadio = dialogView.findViewById<RadioButton>(R.id.radio_middle)
        val highRadio = dialogView.findViewById<RadioButton>(R.id.radio_high)
        val commentInput = dialogView.findViewById<EditText>(R.id.options_comment)

        fileNameText.text = fileName
        recipientText.text = conversation.contactName ?: conversation.phoneNumber

        // Set default selection based on conversation settings
        val hasEncodingPassword = conversation.encodingPassword?.isNotEmpty() == true
        val hasEncryption = conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA

        when {
            hasEncryption -> highRadio.isChecked = true
            else -> middleRadio.isChecked = true
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle( getString(R.string.send_file_privacy_level) )
            .setView(dialogView)
            .setPositiveButton(getString(R.string.send_file)) { _, _ ->
                val privacyLevel = when {
                    middleRadio.isChecked -> FilePrivacyLevel.MIDDLE
                    else -> FilePrivacyLevel.HIGH
                }
                val comment = commentInput.text.toString().trim().takeIf { it.isNotEmpty() }
                proceedWithFileSendWithOptions(uri, conversation, privacyLevel, comment)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()

        dialog.show()
    }


    /**
     * Offers the SMS for the partner, or says why not.
     * @param isWanted the user has asked for it: also if the partner seems to be connected, or has just been told
     */
    private fun askToTellPartner(chat: ChatConversation, isWanted: Boolean = false) {
        if (isFinishing || isDestroyed || prefs.pureSmsMode) return
        val waiting = WaitingFiles.getInstance(this)
        val reason = when {
            // Without SiSa everybody could wake the phone of the partner
            chat.encryptionScheme != EncryptionMapper.ENCRYPTION_SCHEME_SISA -> R.string.file_tell_needs_sisa
            isWanted -> null
            signalingManager.isPeerInRoom(chat.phoneNumber) -> R.string.file_waiting_info
            waiting.hasJustBeenTold(chat.id) -> R.string.file_tell_done
            else -> null
        }
        if (reason != null) {
            showToast(getString(reason), true)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.file_tell_title)
            .setMessage(R.string.file_tell_question)
            .setPositiveButton(R.string.file_tell_send) { _, _ ->
                // He may have come in the meantime
                if (isWanted || !signalingManager.isPeerInRoom(chat.phoneNumber)) waiting.tellPartner(this, chat)
            }
            .setNegativeButton(R.string.file_tell_wait, null)
            .show()
    }

    /** The partner is not in the relay: the file waits in the chat and leaves by itself */
    private fun keepFileForLater(
        uri: Uri, chat: ChatConversation, privacyLevel: FilePrivacyLevel, comment: String?, isAudio: Boolean
    ) {
        val transfers = FileTransferManager.getInstance(this)
        transfers.setChatManager(chatManager)
        val waiting = WaitingFiles.getInstance(this)
        GlobalScope.launch(Dispatchers.IO) {
            val isKept = try {
                waiting.add(chat.id, transfers.keepForLater(uri, chat, privacyLevel, comment, isAudio))
                true
            } catch (e: IOException) {
                LogUtils.w(applicationContext, TAG, "File not kept: ${e.message}")
                false
            } catch (e: SecurityException) {
                false
            }
            withContext(Dispatchers.Main) {
                if (!isKept) showToast(getString(R.string.file_waiting_failed), true)
                else askToTellPartner(chat)
            }
        }
    }

    private fun proceedWithFileSendWithOptions(
        uri: Uri,
        conversation: ChatConversation,
        privacyLevel: FilePrivacyLevel,
        comment: String?,
        isAudio: Boolean = false
    ) {
        safeRun(TAG,this@ChatActivity, onError = { e ->
            LogUtils.e("ChatActivity", "Error sending file", e)
            isSignalingInProgress.set(false)
            currentTransferDialog?.dismiss()
            currentTransferDialog = null
            showToast(getString(R.string.file_transfer_error, e.message ?: getString(R.string.unknown_error)), true)
        }) {
            if (!signalingManager.isPeerInRoom(conversation.phoneNumber)) {
                keepFileForLater(uri, conversation, privacyLevel, comment, isAudio)
                return
            }

            if (isSignalingInProgress.get()) {
                showToast("File transfer already in progress", true)
                return
            }

            val fileName = getFileNameFromUri(uri)
            val transferManager = FileTransferManager.getInstance(this)

            // Create progress dialog
            val dialogView = layoutInflater.inflate(R.layout.dialog_progress, null)
            val titleText = dialogView.findViewById<TextView>(R.id.dialog_title)
            val fileNameText = dialogView.findViewById<TextView>(R.id.dialog_file_name)
            val progressBar = dialogView.findViewById<ProgressBar>(R.id.dialog_progress_bar)
            val progressText = dialogView.findViewById<TextView>(R.id.dialog_progress_text)
            val cancelButton = dialogView.findViewById<Button>(R.id.dialog_cancel_button)

            val privacyText = when (privacyLevel) {
                FilePrivacyLevel.LOW -> "Standard"
                FilePrivacyLevel.MIDDLE -> getString(R.string.encoded_x, conversation.encoding)
                FilePrivacyLevel.HIGH -> getString(R.string.encrypted_x,  "${conversation.encryptionScheme}+${conversation.encoding}" )
            }

            titleText.text = getString(R.string.sending_file_via_relay ,privacyText)
            fileNameText.text = fileName + (comment?.let { "\n\n"+getString(R.string.comment_optional)+": $it" } ?: "")
            progressBar.progress = 0
            progressText.text = getString(R.string.waiting_4_acceptance )

            val dialog = AlertDialog.Builder(this)
                .setView(dialogView)
                .setCancelable(false)
                .create()

            cancelButton.setOnClickListener {
                cancelCurrentFileTransfer()
                dialog.dismiss()
            }

            currentTransferDialog = dialog
            dialog.show()
            isSignalingInProgress.set(true)

            currentFileTransferId = transferManager.startFileTransferWithPrivacy(
                uri = uri,
                conversation = conversation,
                privacyLevel = privacyLevel,
                comment = comment,
                isAudio = isAudio,
                listener = object : WebRTCTransferListener {
                    override fun onProgress(progress: WebRTCTransferProgress) {
                        runOnUiThread {
                            // Update dialog
                            val statusText = when (progress.status) {
                                WebRTCTransferStatus.CONNECTING -> getString(R.string.waiting_4_acceptance )
                                WebRTCTransferStatus.TRANSFERRING -> {
                                    val fileSizeFormatted = when {
                                        progress.fileSize >= 1024 * 1024 ->
                                            String.format("%.1f MB", progress.fileSize / (1024.0 * 1024.0))
                                        progress.fileSize >= 1024 ->
                                            "${progress.fileSize / 1024} KB"
                                        else ->
                                            "${progress.fileSize} B"
                                    }
                                    val transferredFormatted = when {
                                        progress.bytesTransferred >= 1024 * 1024 ->
                                            String.format("%.1f MB", progress.bytesTransferred / (1024.0 * 1024.0))
                                        progress.bytesTransferred >= 1024 ->
                                            "${progress.bytesTransferred / 1024} KB"
                                        else ->
                                            "${progress.bytesTransferred} B"
                                    }

                                    "${progress.progressPercent}% - ${getString(R.string.sending_file )} ($transferredFormatted/$fileSizeFormatted)"
                                }
                                WebRTCTransferStatus.COMPLETED -> "100% - ${getString(R.string.file_transfer_success )}"
                                else -> "${progress.progressPercent}%"
                            }

                            progressText.text = statusText
                            progressBar.progress = progress.progressPercent

                            // 🔥 ADD THIS - Update the chat message UI
                            if (progress.status == WebRTCTransferStatus.TRANSFERRING) {
                                updateFileTransferProgressInMessage(currentFileTransferId ?: "", progress.progressPercent)
                            }

                            titleText.text = when (progress.status) {
                                WebRTCTransferStatus.CONNECTING -> getString(R.string.connecting )
                                WebRTCTransferStatus.TRANSFERRING -> getString(R.string.sending_file )
                                WebRTCTransferStatus.COMPLETED -> getString(R.string.file_transfer_success )
                                else -> getString(R.string.sending_file )
                            }
                        }
                    }

                    override fun onComplete(transferId: String, success: Boolean, error: String?) {
                        runOnUiThread {
                            isSignalingInProgress.set(false)
                            currentFileTransferId = null
                            dialog.dismiss()
                            currentTransferDialog = null

                            // 🔥 Update to 100% when complete
                            if (success) {
                                updateFileTransferProgressInMessage(transferId, 100)
                                showToast(getString(R.string.file_transfer_success))
                            } else {
                                showToast(getString(R.string.file_transfer_error,
                                    error ?: getString(R.string.unknown_error)), true)
                            }
                        }
                    }
                }
            )

        }
    }


    private fun updateFileTransferProgressInMessage(transferId: String, progressPercent: Int) {
        // Find the message associated with this transfer
        // You need to store the mapping between transferId and messageId
        // For now, let's find the most recent outgoing message that is a file transfer

        GlobalScope.launch(Dispatchers.IO) {
            // Get the latest outgoing message that is a file transfer
            val latestMessages = chatManager.getLatestMessagesByConversationId(
                conversationId ?: return@launch,
                10
            )

            val fileTransferMessage = latestMessages.firstOrNull { message ->
                message.isOutgoing &&
                        message.metadata?.get("type") == "webrtc_pseudo" &&
                        message.metadata?.get("status") == "transferring"
            }

            fileTransferMessage?.let { message ->
                withContext(Dispatchers.Main) {
                    // Update the message in the adapter
                    adapter.updateMessageProgress(message.id, progressPercent)

                    // Also update the metadata in the message list
                    val updatedMetadata = message.metadata?.toMutableMap()?.apply {
                        put("progress", progressPercent.toString())
                    } ?: mapOf("progress" to progressPercent.toString())

                    // Update in database
                    chatManager.updateMessageMetadata(message.id, updatedMetadata)
                }
            }
        }
    }



    private fun setupMemoryMonitor() {
        memoryStatusLine = findViewById(R.id.memory_status_line)

        if (BuildConfig.DEBUG) {
            memoryStatusLine.visibility = View.VISIBLE
            memoryMonitor = MemoryMonitor(this)
            memoryMonitor.setListener(object : MemoryMonitor.MemoryUpdateListener {
                override fun onMemoryUpdate(stats: MemoryMonitor.MemoryStats) {
                    runOnUiThread {
                        memoryStatusLine.text = memoryMonitor.getFormattedStats(stats)
                        // Set color based on memory pressure
                        val colorRes = when {
                            stats.heapPercent > 85 -> R.color.holo_red_dark
                            stats.heapPercent > 70 -> R.color.holo_orange_dark
                            stats.systemAvailMB < 300 -> R.color.holo_red_dark
                            else -> R.color.light_green
                        }
                        memoryStatusLine.setBackgroundColor(
                            ContextCompat.getColor(this@ChatActivity, colorRes)
                        )
                    }
                }
            })
            memoryMonitor.startMonitoring()
            LogUtils.d(this, "ChatActivity", "📊 Memory monitor started (DEBUG mode)")
        } else {
            memoryStatusLine.visibility = View.GONE
        }
    }

    private fun updateTimerDisplay(timerText: TextView, seconds: Int) {
        val minutes = seconds / 60
        val secs = seconds % 60
        timerText.text = String.format("%02d:%02d", minutes, secs)

        // Change color based on time remaining
        val colorRes = when {
            seconds >= 270 -> android.R.color.holo_red_dark  // Last 30 seconds - red
            seconds >= 240 -> android.R.color.holo_orange_dark  // Last 1 minute - orange
            else -> R.color.intensive_green
        }
        timerText.setTextColor(ContextCompat.getColor(this, colorRes))
    }


}


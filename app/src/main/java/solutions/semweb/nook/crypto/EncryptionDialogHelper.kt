package solutions.semweb.nook.crypto

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import solutions.semweb.nook.ChatConversation
import solutions.semweb.nook.Constants
import solutions.semweb.nook.LogUtils
import solutions.semweb.nook.MainActivity
import solutions.semweb.nook.R
import solutions.semweb.nook.SharedPreferencesManager
import solutions.semweb.nook.chat.ChatActivity
import solutions.semweb.nook.chat.ChatManager
import solutions.semweb.nook.crypto.qr.QrKey
import solutions.semweb.nook.crypto.qr.QrKeyActivity
import solutions.semweb.nook.safeRun

/**
 * This is use from both MainActivityUtils and ChatActivity
 * that is the reason we refactored out here
 */
object EncryptionDialogHelper {

    private const val TAG = "EncryptionDialogHelper"

    fun showEncryptionCodingSchemesDialogForChat(
        conversation: ChatConversation,
        view: View,
        prefs: SharedPreferencesManager,
        chatManager: ChatManager,
        activity: AppCompatActivity
    ) {
        safeRun(TAG, activity) {
            LogUtils.d(activity, "ChatManager",
                "🔄 Conversation reloaded for dialog: " +
                        "Encoding: ${conversation.encoding}, " +
                        "Encryption: ${conversation.encryptionScheme}")
        }

        safeRun(TAG, activity) {
            if (!checkAndRequestPhonePermissionIfNeeded(conversation, prefs, activity)) {
                return@safeRun
            }

            val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_encryption_encoding, null)
            val dialog = initializeEncryptEncodingDialogUI(conversation, dialogView, activity)

            val uiElements = initializeUIElements(dialogView, activity)

            setupSpinners(conversation, uiElements, activity)
            setupPasswordFields(conversation, uiElements, activity)

            setupListeners(uiElements, conversation, dialog, chatManager, prefs, activity)

            // With the keyboard open the panel gets smaller and scrolls, instead of ending up behind it
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            dialog.show()
            focusOnPasswordIfNeeded(uiElements, activity)
        }
    }

    private fun checkAndRequestPhonePermissionIfNeeded(
        conversation: ChatConversation,
        prefs: SharedPreferencesManager,
        activity: AppCompatActivity
    ): Boolean {
        return safeRun(TAG, activity, defaultValue = false) {
            if (conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA ||
                prefs.decodingScheme == EncryptionMapper.ENCRYPTION_SISA) {

                // On Android 16+, no permission needed - just return true
                if (Build.VERSION.SDK_INT >= 36) { // Android 16 API level
                    return@safeRun true
                }

                // For older Android versions, check permission
                if (ContextCompat.checkSelfPermission(
                        activity,
                        Manifest.permission.READ_PHONE_STATE
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    AlertDialog.Builder(activity)
                        .setTitle(activity.getString(R.string.phone_state_permission_title))
                        .setMessage(activity.getString(R.string.phone_state_permission_message))
                        .setPositiveButton(activity.getString(R.string.grant_permission_button)) { _, _ ->
                            safeRun(TAG, activity) {
                                CryptoManager.requestPhoneStatePermission(activity)
                                Handler(Looper.getMainLooper()).postDelayed({
                                    // Reload dialog after having asked for permissions
                                }, 1000)
                            }
                        }
                        .setNegativeButton(activity.getString(R.string.cancel)) { dialog, _ ->
                            dialog.dismiss()
                        }
                        .show()
                    return@safeRun false
                }
            }
            return@safeRun true
        }
    }

    private fun initializeEncryptEncodingDialogUI(
        conversation: ChatConversation,
        dialogView: View,
        activity: AppCompatActivity
    ): AlertDialog {
        return safeRun(TAG, activity, defaultValue=null) {
            AlertDialog.Builder(activity)
                .setTitle(activity.getString(
                    R.string.encryption_for_contact,
                    conversation.contactName ?: conversation.phoneNumber))
                .setView(dialogView)
                .setPositiveButton(activity.getString(R.string.save), null)  // null listener, we'll set it later
                .setNegativeButton(activity.getString(R.string.close_panel)) { dialog, _ ->
                    dialog.dismiss()
                }
                .setNeutralButton(activity.getString(R.string.default_button)) { dialog, _ ->
                    // Use the activity as Context
                    safeRun(TAG, activity) {
                        MainActivity.Companion.resetConversationToDefault(activity, conversation) {
                            // Refresh UI after reset
                            // We need to refresh the dialog or close it
                            dialog.dismiss()
                            // Optionally show the dialog again with default values
                            /* do not show it - values set!
                            showEncryptionCodingSchemesDialogForChat(
                                conversation = conversation,
                                view = dialogView,
                                prefs = SharedPreferencesManager.Companion.getInstance(activity),
                                chatManager = ChatManager(activity),
                                activity = activity
                            )
                                */
                        }
                    }
                }
                .create()
        } ?: AlertDialog.Builder(activity).create()
    }

    private data class EncryptionDialogUIElements(
        val dialogView: View,
        val qrKeyBtn: ImageButton,
        val encodingSpinner: Spinner,
        val encryptionSpinner: Spinner,
        val encodingPasswordContainer: LinearLayout,
        val encodingPasswordInput: EditText,
        val encodingPasswordInfo: TextView,
        val encodingTogglePasswordBtn: ImageButton,
        val encodingGenerateAutoBtn: ImageButton,
        val encryptionPasswordContainer: LinearLayout,
        val encryptionPasswordInput: EditText,
        val encryptionPasswordInfo: TextView,
        val encryptionTogglePasswordBtn: ImageButton,
        val encryptionGenerateAutoBtn: ImageButton
    )

    private fun initializeUIElements(dialogView: View, activity: AppCompatActivity): EncryptionDialogUIElements {
        return safeRun(TAG, activity, defaultValue=null) {
            EncryptionDialogUIElements(
                dialogView = dialogView,
                qrKeyBtn = dialogView.findViewById(R.id.qr_key_btn),
                encodingSpinner = dialogView.findViewById(R.id.encoding_spinner),
                encryptionSpinner = dialogView.findViewById(R.id.encryption_spinner),
                encodingPasswordContainer = dialogView.findViewById(R.id.encoding_password_container),
                encodingPasswordInput = dialogView.findViewById(R.id.encoding_password_input),
                encodingPasswordInfo = dialogView.findViewById(R.id.encoding_password_info),
                encodingTogglePasswordBtn = dialogView.findViewById(R.id.encoding_toggle_password_btn),
                encodingGenerateAutoBtn = dialogView.findViewById(R.id.encoding_generate_auto_btn),
                encryptionPasswordContainer = dialogView.findViewById(R.id.encryption_password_container),
                encryptionPasswordInput = dialogView.findViewById(R.id.encryption_password_input),
                encryptionPasswordInfo = dialogView.findViewById(R.id.encryption_password_info),
                encryptionTogglePasswordBtn = dialogView.findViewById(R.id.encryption_toggle_password_btn),
                encryptionGenerateAutoBtn = dialogView.findViewById(R.id.encryption_generate_auto_btn)
            )
        } ?: throw IllegalStateException("Failed to initialize UI elements")
    }

    private fun setupSpinners(
        conversation: ChatConversation,
        ui: EncryptionDialogUIElements,
        activity: AppCompatActivity
    ) {
        safeRun(TAG, activity) {
            val encodingAdapter = ArrayAdapter(
                activity, android.R.layout.simple_spinner_item,
                EncryptionMapper.encodingSchemes
            )
            encodingAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            ui.encodingSpinner.adapter = encodingAdapter

            val encryptionAdapter = ArrayAdapter(
                activity, android.R.layout.simple_spinner_item,
                EncryptionMapper.encryptionSchemes
            )
            encryptionAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            ui.encryptionSpinner.adapter = encryptionAdapter

            val encodingIndex = EncryptionMapper.encodingValues.indexOfFirst { it == conversation.encoding }
                .coerceAtLeast(0)
            val encryptionIndex = EncryptionMapper.encryptionValues.indexOfFirst { it == conversation.encryptionScheme }
                .coerceAtLeast(0)

            ui.encodingSpinner.setSelection(encodingIndex)
            ui.encryptionSpinner.setSelection(encryptionIndex)

            updateEncodingPasswordVisibility(encodingIndex, ui, activity)
        }
    }

    private fun setupPasswordFields(
        conversation: ChatConversation,
        ui: EncryptionDialogUIElements,
        activity: AppCompatActivity
    ) {
        safeRun(TAG, activity) {
            LogUtils.d(activity, "ChatManager",
                "📝 Setup password fields per conversazione:" +
                        "\n  Phone: ${conversation.phoneNumber}" +
                        "\n  Encoding: ${conversation.encoding}" +
                        "\n  EncodingPassword: ${if (conversation.encodingPassword.isNullOrEmpty()) "EMPTY" else "SET"}" +
                        "\n  EncryptionScheme: ${conversation.encryptionScheme}")

            val savedPassword = CryptoManager.getSavedPasswordForChat(activity, conversation.phoneNumber)

            if (savedPassword.isEmpty() && conversation.encryptionScheme == EncryptionMapper.ENCRYPTION_SISA) {
                // Never propose the guessable phone-number password by itself: the user must choose
                ui.encryptionPasswordInput.setText("")
            } else if (savedPassword.isNotEmpty()) {
                ui.encryptionPasswordInput.setText(savedPassword)
                LogUtils.d(activity, "ChatManager", "🔑 SiSa Password recovered")
            } else {
                ui.encryptionPasswordInput.setText("")
            }

            val savedEncoding = conversation.encoding
            val savedEncodingPassword = conversation.encodingPassword

            val encodingIndex = EncryptionMapper.encodingValues.indexOfFirst { it == savedEncoding }
                .coerceAtLeast(0)
            ui.encodingSpinner.setSelection(encodingIndex)

            ui.encodingPasswordInput.setText(savedEncodingPassword)

            LogUtils.d(activity, "ChatManager",
                "📊 Selected Encoding: $savedEncoding (index: $encodingIndex)" +
                        "\n  Password encoding: ${if (savedEncodingPassword.isEmpty()) "empty" else "set"}")

            updateEncodingPasswordVisibility(encodingIndex, ui, activity)
            updateEncryptionPasswordVisibility(ui.encryptionSpinner.selectedItemPosition, ui)
        }
    }

    private fun setupListeners(
        ui: EncryptionDialogUIElements,
        conversation: ChatConversation,
        dialog: AlertDialog,
        chatManager: ChatManager,
        prefs: SharedPreferencesManager,
        activity: AppCompatActivity
    ) {
        var permessitelefonomancanti = false

        safeRun(TAG, activity) {
            ui.encodingSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    safeRun(TAG, activity) {
                        updateEncodingPasswordVisibility(position, ui, activity)
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

            ui.encryptionSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    safeRun(TAG, activity) {
                        updateEncryptionPasswordVisibility(position, ui)
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

            setupPasswordToggleListener(
                ui.encodingPasswordInput,
                ui.encodingTogglePasswordBtn,
                activity
            )

            setupPasswordToggleListener(
                ui.encryptionPasswordInput,
                ui.encryptionTogglePasswordBtn,
                activity
            )

            ui.encodingGenerateAutoBtn.setOnClickListener {
                safeRun(TAG, activity) {
                    onEncodingGeneratePasswordClicked(ui, activity)
                }
            }

            // How to exchange the key: on request, because the panel has no room to spare with big fonts
            ui.encryptionPasswordInfo.setOnClickListener {
                safeRun(TAG, activity) {
                    AlertDialog.Builder(activity)
                        .setTitle(R.string.key_advice_title)
                        .setMessage(R.string.key_advice_text)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }

            ui.qrKeyBtn.setOnClickListener {
                safeRun(TAG, activity) { chooseQrKey(ui, conversation, dialog, activity) }
            }

            ui.encryptionGenerateAutoBtn.setOnClickListener {
                safeRun(TAG, activity) {
                    onEncryptionGeneratePasswordClicked(ui, conversation, dialog, activity) {
                        permessitelefonomancanti = true
                    }
                }
            }

            dialog.setOnShowListener {
                safeRun(TAG, activity) {
                    setupSaveButton(
                        dialog,
                        ui,
                        conversation,
                        chatManager,
                        activity,
                        permessitelefonomancanti
                    )
                }
            }
        }
    }

    private fun updateEncodingPasswordVisibility(
        encodingPosition: Int,
        ui: EncryptionDialogUIElements,
        activity: AppCompatActivity
    ) {
        safeRun(TAG, activity) {
            val isTextEncoding = EncryptionMapper.encodingValues[encodingPosition] == EncryptionMapper.ENCODING_PLAIN

            val visibility = if (isTextEncoding) View.GONE else View.VISIBLE
            ui.encodingPasswordContainer.visibility = visibility
            ui.encodingPasswordInfo.visibility = visibility
            ui.encodingTogglePasswordBtn.visibility = visibility
            ui.encodingGenerateAutoBtn.visibility = visibility

            if (!isTextEncoding) {
                val selectedEncoding = EncryptionMapper.encodingValues[encodingPosition]
                ui.encodingPasswordInfo.text = activity.getString(
                    R.string.encoding_password_info,
                    selectedEncoding,
                    EncryptionMapper.MINENCODINGPWLEN
                )
            }
        }
    }

    private fun updateEncryptionPasswordVisibility(
        encryptionPosition: Int,
        ui: EncryptionDialogUIElements
    ) {
        safeRun(TAG) {
            val isSisa = encryptionPosition == 0
            val visibility = if (isSisa) View.VISIBLE else View.GONE
            ui.encryptionPasswordContainer.visibility = visibility
            ui.encryptionPasswordInfo.visibility = visibility
            ui.encryptionTogglePasswordBtn.visibility = visibility
            ui.encryptionGenerateAutoBtn.visibility = visibility
        }
    }

    private fun setupPasswordToggleListener(
        passwordInput: EditText,
        toggleButton: ImageButton,
        activity: AppCompatActivity
    ) {
        safeRun(TAG, activity) {
            var isPasswordVisible = false

            passwordInput.inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE

            // Start with closed lock
            toggleButton.setImageResource(R.drawable.ic_lock_closed)

            toggleButton.setOnClickListener {
                safeRun(TAG, activity) {
                    isPasswordVisible = !isPasswordVisible

                    passwordInput.inputType = if (isPasswordVisible) {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    } else {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or
                                InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    }

                    passwordInput.setSelection(passwordInput.text.length)

                    // Closed lock when hidden, open lock when visible
                    val iconRes = if (isPasswordVisible)
                        R.drawable.ic_lock_open
                    else
                        R.drawable.ic_lock_closed

                    toggleButton.setImageResource(iconRes)
                }
            }
        }
    }

    private fun onEncodingGeneratePasswordClicked(
        ui: EncryptionDialogUIElements,
        activity: AppCompatActivity
    ) {
        safeRun(TAG, activity) {
            val generatedPassword = WordPasswordGenerator.generate(activity, WordPasswordGenerator.ENCODING_WORDS)
            ui.encodingPasswordInput.setText(generatedPassword)
            ui.encodingPasswordInput.setSelection(generatedPassword.length)
            revealPassword(ui.encodingPasswordInput, ui.encodingTogglePasswordBtn)

            MainActivity.Companion.showToast(activity.getString(R.string.encoding_password_generated), false, activity)

            ui.encodingPasswordInput.requestFocus()
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(ui.encodingPasswordInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** Shows a generated password, so that it can be read out to the partner */
    private fun revealPassword(input: EditText, toggleButton: ImageButton) {
        if (input.inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD != 0) {
            toggleButton.performClick()
        }
    }

    private fun onEncryptionGeneratePasswordClicked(
        ui: EncryptionDialogUIElements,
        conversation: ChatConversation,
        panel: AlertDialog,
        activity: AppCompatActivity,
        onPermissionMissing: () -> Unit
    ) {
        safeRun(TAG, activity) {
            val options = arrayOf(
                activity.getString(R.string.password_generator_qr),
                activity.getString(R.string.password_generator_words),
                activity.getString(R.string.password_generator_phone_numbers)
            )
            AlertDialog.Builder(activity)
                .setTitle(R.string.password_generator_title)
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> chooseQrKey(ui, conversation, panel, activity)
                        1 -> generateWordPassword(ui, activity)
                        else -> generatePhoneNumberPassword(ui, conversation, activity, onPermissionMissing)
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /** Both passwords made by the phone, and handed over with a QR code. Confirmed there, they are saved at once. */
    private fun chooseQrKey(
        ui: EncryptionDialogUIElements,
        conversation: ChatConversation,
        panel: AlertDialog,
        activity: AppCompatActivity
    ) {
        safeRun(TAG, activity) {
            val buttons = activity.layoutInflater.inflate(R.layout.dialog_qr_choice, null)
            val question = AlertDialog.Builder(activity)
                .setTitle(R.string.qr_key_choose)
                .setView(buttons)
                .setNegativeButton(R.string.close_panel, null)
                .show()

            fun open(show: Boolean) = safeRun(TAG, activity) {
                question.dismiss()
                QrKeyActivity.start(
                    activity,
                    conversation.contactName ?: conversation.phoneNumber,
                    show = show,
                    encoding = EncryptionMapper.encodingValues[ui.encodingSpinner.selectedItemPosition]
                ) { key ->
                    fun save() = safeRun(TAG, activity) {
                        ui.encryptionSpinner.setSelection(EncryptionMapper.encryptionValues.indexOf(EncryptionMapper.ENCRYPTION_SISA))
                        ui.encodingSpinner.setSelection(EncryptionMapper.encodingValues.indexOf(key.encoding))
                        ui.encodingPasswordInput.setText(key.encodingPassword)
                        ui.encryptionPasswordInput.setText(key.password)
                        panel.getButton(AlertDialog.BUTTON_POSITIVE)?.performClick()
                    }
                    if (key.isForSpare) becomeSpare(key, conversation, panel, activity) { save() }
                    else {
                        save()
                        if (SparePhone.needsNumber(activity)) SparePhone.tell(activity, activity.getString(R.string.spare_key_without_number))
                    }
                }
            }
            buttons.findViewById<View>(R.id.qr_choice_show).setOnClickListener { open(show = true) }
            buttons.findViewById<View>(R.id.qr_choice_scan).setOnClickListener { open(show = false) }

            // The saved key, not what is written in the fields: only that one works in the chat
            buttons.findViewById<View>(R.id.qr_choice_current).setOnClickListener {
                safeRun(TAG, activity) {
                    val saved = savedKey(conversation, activity)
                    if (saved != null) {
                        question.dismiss()
                        chooseReceiver(saved, conversation, activity)
                    } else AlertDialog.Builder(activity)        // say why, instead of hiding the button
                        .setTitle(R.string.qr_key_current)
                        .setMessage(R.string.qr_key_current_none)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    /** The key in use: for a phone of the partner, or for another own one. Without SIM it takes over the number, too. */
    private fun chooseReceiver(key: QrKey, conversation: ChatConversation, activity: AppCompatActivity) {
        val partner = conversation.contactName ?: conversation.phoneNumber
        val buttons = activity.layoutInflater.inflate(R.layout.dialog_qr_current, null)
        val question = AlertDialog.Builder(activity)
            .setTitle(R.string.qr_current_title)
            .setView(buttons)
            .setNegativeButton(R.string.close_panel, null)
            .show()

        fun show(forOwnPhone: Boolean) = safeRun(TAG, activity) {
            question.dismiss()
            val own = CryptoManager.getOwnPhoneNumber(activity.applicationContext)
            if (own.isEmpty()) {
                OwnNumberDialog.show(activity) { relayAgain(activity) }
                return@safeRun
            }
            val code = if (forOwnPhone) {
                key.forSpare(own, conversation.phoneNumber, conversation.contactName.orEmpty())
            } else {
                // For a phone of the partner everything is the other way round: there I am the partner
                val myName = SharedPreferencesManager.getInstance(activity).appOwnerName
                key.forSpare(conversation.phoneNumber, own, if (myName == activity.getString(R.string.appowner)) "" else myName)
            }
            QrKeyActivity.showExisting(activity, partner, code, forOwnPhone)
        }
        buttons.findViewById<Button>(R.id.qr_current_partner).apply {
            text = activity.getString(R.string.qr_current_partner, partner)
            setOnClickListener { show(forOwnPhone = false) }
        }
        buttons.findViewById<View>(R.id.qr_current_spare).setOnClickListener { show(forOwnPhone = true) }
    }

    private fun relayAgain(activity: AppCompatActivity) {
        (activity as? ChatActivity)?.restartRelayForCurrentChat()
    }

    /** This phone has scanned the code for a spare phone. Its number is taken over only without SIM, and after a question. */
    private fun becomeSpare(
        key: QrKey,
        conversation: ChatConversation,
        panel: AlertDialog,
        activity: AppCompatActivity,
        save: () -> Unit
    ) {
        fun digits(number: String) = number.filter { it.isDigit() }
        val chat = digits(conversation.phoneNumber)
        val own = CryptoManager.getOwnPhoneNumber(activity.applicationContext)
        fun isOwn(number: String) = own.isEmpty() || OwnNumber.isSame(number, own.removePrefix("+"))
        when {
            // The code knows the partner: it does not matter which chat is open
            !OwnNumber.hasSim(activity) -> {
                panel.dismiss()
                SparePhone.takeOver(activity, key)
            }
            // With a SIM only the key counts. The phone that has this number already needs no questions,
            // and a SIM that does not tell its number is believed.
            chat == digits(key.partner) && isOwn(key.owner) -> save()
            chat == digits(key.owner) && isOwn(key.partner) -> save()
            chat != digits(key.partner) -> SparePhone.tell(activity, activity.getString(R.string.spare_other_chat, key.partner))
            else -> AlertDialog.Builder(activity)
                .setTitle(R.string.spare_title)
                .setMessage(R.string.spare_has_sim)
                .setPositiveButton(R.string.spare_only_key) { _, _ -> save() }
                .setNegativeButton(R.string.close_panel, null)
                .show()
        }
    }

    /** null if the chat has no SiSa key yet */
    private fun savedKey(conversation: ChatConversation, activity: AppCompatActivity): QrKey? {
        if (conversation.encryptionScheme != EncryptionMapper.ENCRYPTION_SISA) return null
        val password = CryptoManager.getSavedPasswordForChat(activity, conversation.phoneNumber)
        return QrKey.of(conversation.encoding, conversation.encodingPassword, password)
    }

    private fun generateWordPassword(ui: EncryptionDialogUIElements, activity: AppCompatActivity) {
        safeRun(TAG, activity) {
            val password = WordPasswordGenerator.generate(activity, WordPasswordGenerator.ENCRYPTION_WORDS)
            ui.encryptionPasswordInput.setText(password)
            ui.encryptionPasswordInput.setSelection(password.length)
            revealPassword(ui.encryptionPasswordInput, ui.encryptionTogglePasswordBtn)
            MainActivity.Companion.showToast(activity.getString(R.string.password_words_generated), false, activity)
        }
    }

    private fun generatePhoneNumberPassword(
        ui: EncryptionDialogUIElements,
        conversation: ChatConversation,
        activity: AppCompatActivity,
        onPermissionMissing: () -> Unit
    ) {
        safeRun(TAG, activity) {
            CryptoManager.showPasswordWarningDialog(activity) {
                safeRun(TAG, activity) {
                    val autoPassword = CryptoManager.generateAutoPassword(activity, conversation.phoneNumber)
                    ui.encryptionPasswordInput.setText(autoPassword)
                    ui.encryptionPasswordInput.setSelection(autoPassword.length)

                    if (autoPassword.isEmpty()) {
                        onPermissionMissing()
                    } else {
                        MainActivity.Companion.showToast(activity.getString(R.string.auto_password_generated), false, activity)
                    }

                    ui.encryptionPasswordInput.requestFocus()
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(ui.encryptionPasswordInput, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    private fun setupSaveButton(
        dialog: AlertDialog,
        ui: EncryptionDialogUIElements,
        conversation: ChatConversation,
        chatManager: ChatManager,
        activity: AppCompatActivity,
        missingTelephonePermissions: Boolean
    ) {
        safeRun(TAG, activity) {
            val positiveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positiveButton.text = activity.getString(R.string.save)

            val validationTextWatcher = object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    safeRun(TAG, activity) {
                        validateInputs(positiveButton, ui)
                    }
                }
            }

            ui.encodingPasswordInput.addTextChangedListener(validationTextWatcher)
            ui.encryptionPasswordInput.addTextChangedListener(validationTextWatcher)

            ui.encodingSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    safeRun(TAG, activity) {
                        updateEncodingPasswordVisibility(position, ui, activity)
                        validateInputs(positiveButton, ui)
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

            ui.encryptionSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    safeRun(TAG, activity) {
                        updateEncryptionPasswordVisibility(position, ui)
                        validateInputs(positiveButton, ui)
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }

            positiveButton.setOnClickListener {
                safeRun(TAG, activity) {
                    onEncSaveButtonClicked(
                        ui,
                        conversation,
                        chatManager,
                        activity,
                        missingTelephonePermissions,
                        dialog
                    )
                }
            }

            validateInputs(positiveButton, ui)
        }
    }

    private fun onEncSaveButtonClicked(
        ui: EncryptionDialogUIElements,
        conversation: ChatConversation,
        chatManager: ChatManager,
        activity: AppCompatActivity,
        missingTelephonePermissions: Boolean,
        dialog: AlertDialog
    ) {
        safeRun(TAG, activity) {
            val selectedEncoding = EncryptionMapper.encodingValues[ui.encodingSpinner.selectedItemPosition]
            val selectedEncryption = EncryptionMapper.encryptionValues[ui.encryptionSpinner.selectedItemPosition]

            var encryptionPassword = ""
            var encodingPassword = ""

            if (selectedEncryption == EncryptionMapper.ENCRYPTION_SISA) {
                encryptionPassword = WordPasswordGenerator.normalize(activity, ui.encryptionPasswordInput.text.toString().trim())

                if (!missingTelephonePermissions && encryptionPassword.isEmpty()) {
                    encryptionPassword = CryptoManager.generateAutoPassword(activity, conversation.phoneNumber)
                    LogUtils.d(activity, "MainActivity",
                        "SiSa password automatically generated")
                }
            }

            val isTextEncoding = selectedEncoding == EncryptionMapper.ENCODING_PLAIN
            if (!isTextEncoding) {
                encodingPassword = WordPasswordGenerator.normalize(activity, ui.encodingPasswordInput.text.toString().trim())
                val minLength = EncryptionMapper.MINENCODINGPWLEN

                if (encodingPassword.length < minLength) {
                    MainActivity.Companion.showToast(
                        activity.getString(R.string.encoding_password_too_short, minLength),
                        true,
                        activity
                    )
                    return@safeRun
                }
            }

            saveEncryptionEncodingConfiguration(
                selectedEncryption,
                selectedEncoding,
                encryptionPassword,
                encodingPassword,
                conversation,
                chatManager,
                activity
            )

            dialog.dismiss()
        }
    }

    internal fun saveEncryptionEncodingConfiguration(
        selectedEncryption: String,
        selectedEncoding: String,
        encryptionPassword: String,
        encodingPassword: String,
        conversation: ChatConversation,
        chatManager: ChatManager,
        activity: AppCompatActivity
    ) {
        safeRun(TAG, activity) {
            if (selectedEncryption == EncryptionMapper.ENCRYPTION_SISA) {
                CryptoManager.saveEncryptionAndPasswordData(
                    activity,
                    conversation.phoneNumber,
                    EncryptionMapper.ENCRYPTION_SISA,
                    encryptionPassword
                )
                val isAutoPassword = encryptionPassword == CryptoManager.generateAutoPassword(activity, conversation.phoneNumber)
                val message = if (isAutoPassword) {
                    activity.getString(R.string.sisa_encryption_configured_auto)
                } else {
                    activity.getString(R.string.sisa_encryption_configured_custom)
                }
                MainActivity.Companion.showToast(message, false, activity)
            } else {
                val message = getEncodingMessage(selectedEncoding, activity)
                MainActivity.Companion.showToast(message)
            }

            chatManager.setEncryptionSchemeForChat(conversation.phoneNumber, selectedEncryption)
            chatManager.setEncodingSchemeAndPasswordForChat(
                conversation,
                selectedEncoding,
                encodingPassword
            )

            // Update the conversation object with new values
            conversation.encryptionScheme = selectedEncryption
            conversation.encoding = selectedEncoding
            conversation.encodingPassword = encodingPassword

            // Directly update the ChatActivity's toolbar if it's the current activity
            if (activity is ChatActivity) {
                activity.runOnUiThread {
                    safeRun(TAG, activity) {
                        activity.updateToolbarColor()
                        LogUtils.d(activity, "EncryptionDialogHelper", "🎨 Toolbar color updated directly")
                    }
                }
            } else {
                // Fallback to broadcast if not ChatActivity
                val intent = Intent("${Constants.mainpackage}.CHAT_UPDATED")
                activity.sendBroadcast(intent)
            }
        }
    }

    private fun getEncodingMessage(encoding: String, activity: AppCompatActivity): String {
        return safeRun(TAG, activity, defaultValue=null) {
            when (encoding) {
                EncryptionMapper.ENCODING_BASE32 -> activity.getString(R.string.base32_encoding_configured)
                EncryptionMapper.ENCODING_BASE64 -> activity.getString(R.string.base64_encoding_configured)
                EncryptionMapper.ENCODING_BASE256 -> activity.getString(R.string.base256_encoding_configured)
                EncryptionMapper.ENCODING_PLAIN -> activity.getString(R.string.plain_text_set)
                else -> activity.getString(R.string.encoding_set, encoding)
            }
        } ?: ""
    }

    private fun validateInputs(
        positiveButton: Button,
        ui: EncryptionDialogUIElements
    ) {
        safeRun(TAG) {
            val selectedEncoding = EncryptionMapper.encodingValues[ui.encodingSpinner.selectedItemPosition]
            val selectedEncryption = EncryptionMapper.encryptionValues[ui.encryptionSpinner.selectedItemPosition]

            val encodingPassword = ui.encodingPasswordInput.text.toString().trim()
            val encryptionPassword = ui.encryptionPasswordInput.text.toString().trim()

            val isTextEncoding = selectedEncoding == EncryptionMapper.ENCODING_PLAIN
            val isSisaSelected = selectedEncryption == EncryptionMapper.ENCRYPTION_SISA

            var isValid = false

            if (isSisaSelected) {
                isValid = encryptionPassword.length >= 16
            } else if (!isTextEncoding) {
                val minLength = EncryptionMapper.MINENCODINGPWLEN
                isValid = encodingPassword.length >= minLength
            } else {
                isValid = false
            }

            positiveButton.isEnabled = isValid

            if (isValid) {
                positiveButton.alpha = 1.0f
            } else {
                positiveButton.alpha = 0.5f
            }
        }
    }

    private fun focusOnPasswordIfNeeded(
        ui: EncryptionDialogUIElements,
        activity: AppCompatActivity
    ) {
        safeRun(TAG, activity) {
            // The keyboard covers half of the panel: only if there is really something to type
            if (ui.encryptionSpinner.selectedItemPosition == 0 && ui.encryptionPasswordInput.text.isEmpty()) {
                ui.encryptionPasswordInput.requestFocus()
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(ui.encryptionPasswordInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }
}
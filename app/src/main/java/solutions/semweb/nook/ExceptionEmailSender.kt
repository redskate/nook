package solutions.semweb.nook

import android.content.Context
import android.os.Build
import android.util.Log
import solutions.semweb.nook.Constants.VERSION_NAME
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Properties
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

/**
 * Utility class for sending exceptions via email in DEBUG mode only
 * IMPORTANT!  DO NOT TREAT WITH safeRun here!!!
 */
class ExceptionEmailSender(private val context: Context) {

    companion object {
        private const val TAG = "ExceptionEmailSender"
        private var isEnabled = false

        fun initialize(
            emailFrom: String,
            emailTo: String,
            smtpHost: String,
            smtpPort: Int,
            username: String,
            password: String,
            useTls: Boolean = true,
            useAuth: Boolean = true
        ) {
            Companion.emailFrom = emailFrom
            Companion.emailTo = emailTo
            Companion.smtpHost = smtpHost
            Companion.smtpPort = smtpPort
            Companion.username = username
            Companion.password = password
            Companion.useTls = useTls
            Companion.useAuth = useAuth

            isEnabled = BuildConfig.DEBUG &&
                    emailFrom.isNotEmpty() &&
                    emailTo.isNotEmpty() &&
                    smtpHost.isNotEmpty() &&
                    username.isNotEmpty() &&
                    password.isNotEmpty()

            if (isEnabled) {
                Log.d(TAG, "✅ ExceptionEmailSender initialized (DEBUG mode)")
            } else {
                Log.w(TAG, "⚠️ ExceptionEmailSender disabled")
            }
        }

        private var emailFrom = ""
        private var emailTo = ""
        private var smtpHost = ""
        private var smtpPort = 587
        private var username = ""
        private var password = ""
        private var useTls = true
        private var useAuth = true

        fun isEnabled(): Boolean = isEnabled
    }

    /**
     * Send an exception via email in background thread
     */
    fun sendException(
        throwable: Throwable?,
        tag: String = "Exception",
        message: String? = null,
        extraInfo: Map<String, String> = emptyMap()
    ): Boolean {
        if (!isEnabled) {
            Log.d(TAG, "ExceptionEmailSender not enabled, skipping email")
            return false
        }

        if (throwable == null && message == null) {
            Log.w(TAG, "No exception or message provided")
            return false
        }

        // 🔥 send in background thread
        Thread {
            safeRun(
                tag = TAG,
                context = null
            ) {
                val subject = "[NooK $VERSION_NAME] $tag"
                val body = buildEmailBody(
                    throwable = throwable,
                    message = message,
                    extraInfo = extraInfo
                )

                val success = sendEmailInternal(subject, body)
                if (success) {
                    Log.d(TAG, "✅ Exception email sent successfully")
                } else {
                    Log.e(TAG, "❌ Failed to send exception email")
                }
            }
        }.start()

        return true
    }

    /**
     * Internal method that actually sends the email (called from background thread)
     */
    private fun sendEmailInternal(subject: String, body: String): Boolean {
        return safeRun(
            tag = TAG,
            context = null,
            defaultValue = false,
            onError = { e ->
                Log.e(TAG, "❌ Failed to send email", e)
            }
        ) {
            val props = Properties().apply {
                put("mail.smtp.host", smtpHost)
                put("mail.smtp.port", smtpPort.toString())
                if (useTls) {
                    // No encrypted connection to the right server: no email, and the password is not sent
                    if (smtpPort == 465) {
                        put("mail.smtp.ssl.enable", "true")
                    } else {
                        put("mail.smtp.starttls.enable", "true")
                        put("mail.smtp.starttls.required", "true")
                    }
                    put("mail.smtp.ssl.checkserveridentity", "true")
                }
                if (useAuth) put("mail.smtp.auth", "true")
                put("mail.smtp.connectiontimeout", "10000")
                put("mail.smtp.timeout", "10000")
                put("mail.smtp.writetimeout", "10000")
            }

            val session = Session.getInstance(props, object : Authenticator() {
                override fun getPasswordAuthentication(): PasswordAuthentication {
                    return PasswordAuthentication(username, password)
                }
            })

            val mimeMessage = MimeMessage(session).apply {
                setFrom(InternetAddress(emailFrom))
                setRecipient(Message.RecipientType.TO, InternetAddress(emailTo))
                setSubject(subject)
                setText(body)
                sentDate = java.util.Date()
            }

            Transport.send(mimeMessage)
            true
        }
    }

    /**
     * Build email body - FULL EXCEPTION DUMP + Device Info
     */
    private fun buildEmailBody(
        throwable: Throwable?,
        message: String?,
        extraInfo: Map<String, String>
    ): String {
        val builder = StringBuilder()
        builder.appendLine("📅 ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS").format(java.util.Date())}")
        builder.appendLine()
        // ============================================================
        // 1. DEVICE INFO
        // ============================================================
        builder.appendLine("• Device: ${getDeviceName()}")
        //builder.appendLine("• Model: ${Build.MODEL}")
        //builder.appendLine("• Manufacturer: ${Build.MANUFACTURER}")
        //builder.appendLine("• Brand: ${Build.BRAND}")
        //builder.appendLine("• Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        //builder.appendLine("• Build: ${Build.DISPLAY}")
        //builder.appendLine("• Fingerprint: ${Build.FINGERPRINT}")
        builder.appendLine()

        // ============================================================
        // 2. APP INFO
        // ============================================================
        //builder.appendLine("📦 APP INFO")
        //builder.appendLine("─────────────────────────────────────────────────")
        //builder.appendLine("• Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        //builder.appendLine("• Build: ${BuildConfig.BUILD_TYPE}")
        //builder.appendLine()

        // Pure SMS mode (only if available)
        safeRun(
            tag = TAG,
            context = null
        ) {
            val prefs = SharedPreferencesManager.getInstance(context)
            builder.appendLine("• Pure SMS: ${if (prefs.pureSmsMode) "ON" else "OFF"}")
            builder.appendLine()
        }

        // ============================================================
        // 3. MESSAGE (if provided)
        // ============================================================
        if (message != null) {
            builder.appendLine(message)
            builder.appendLine()
        }

        // ============================================================
        // 4. FULL EXCEPTION DUMP
        // ============================================================
        if (throwable != null) {
            builder.appendLine("❌ EXCEPTION DUMP (FULL)")
            builder.appendLine("═══════════════════════════════════════════════════")

            val sw = StringWriter()
            val pw = PrintWriter(sw)
            throwable.printStackTrace(pw)

            var cause = throwable.cause
            while (cause != null) {
                pw.append("Caused by: ")
                cause.printStackTrace(pw)
                cause = cause.cause
            }

            pw.flush()
            builder.append(sw.toString())
            builder.appendLine()
        }

        // ============================================================
        // 5. EXTRA INFO (optional)
        // ============================================================
        if (extraInfo.isNotEmpty()) {
            builder.appendLine("📋 EXTRA INFO")
            builder.appendLine("─────────────────────────────────────────────────")
            extraInfo.forEach { (key, value) ->
                builder.appendLine("• $key: $value")
            }
            builder.appendLine()
        }

        return builder.toString()
    }

    private fun getDeviceName(): String {
        return safeRun(
            tag = TAG,
            context = null,
            defaultValue = Build.MODEL
        ) {
            val manufacturer = Build.MANUFACTURER
            val model = Build.MODEL
            if (model.startsWith(manufacturer, ignoreCase = true)) {
                model
            } else {
                "$manufacturer $model"
            }
        } ?: Build.MODEL
    }
}
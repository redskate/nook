// [file name]: RootChecker.kt
package solutions.semweb.nook

import android.content.Context
import android.os.Build

object RootChecker {


    fun isDeviceRooted(context: Context): Boolean {
        return safeRun(
            tag = "RootChecker",
            context = context,
            defaultValue = false,
            onError = { e ->
                LogUtils.e(context, "RootChecker", "Error checking root", e)
            }
        ) {
            // Method 1: Check build tags
            val buildTags = Build.TAGS
            if (buildTags != null && (buildTags.contains("test-keys") || buildTags.contains("debug"))) {
                LogUtils.d(context, "RootChecker", "🔍 Root detected via build tags: $buildTags")
                return@safeRun true
            }

            // Method 2: Check for SU binaries
            val paths = arrayOf(
                "/system/app/Superuser.apk",
                "/system/xbin/su",
                "/sbin/su",
                "/system/bin/su",
                "/system/bin/.ext/.su",
                "/system/usr/we-need-root/su-backup",
                "/system/xbin/mu",
                "/su/bin/su",
                "/magisk/.magisk",
                "/data/magisk/magisk",
                "/data/magisk/magiskinit",
                "/data/adb/magisk",
                "/system/bin/failsafe/su",
                "/system/bin/cpx"
            )

            for (path in paths) {
                if (fileExists(path)) {
                    LogUtils.d(context, "RootChecker", "🔍 Root detected via path: $path")
                    return@safeRun true
                }
            }

            // Method 3: Check via which/command
            val suPaths = arrayOf("which su", "command -v su")
            for (suPath in suPaths) {
                safeRun("RootChecker", onError = { _ -> /* Ignore */ }) {
                    val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", suPath))
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(process.inputStream))
                    val output = reader.readLine()
                    process.waitFor()

                    if (!output.isNullOrEmpty() && output.contains("su")) {
                        LogUtils.d(context, "RootChecker", "🔍 SU found via which: $output")
                        return@safeRun
                    }
                }
            }

            // Method 4: Check for Magisk Manager
            val packageManager = context.packageManager
            safeRun("RootChecker", onError = { _ -> /* Package not found */ }) {
                packageManager.getPackageInfo("com.topjohnwu.magisk", 0)
                LogUtils.d(context, "RootChecker", "🔍 Magisk Manager detected")
                return@safeRun
            }

            safeRun("RootChecker", onError = { _ -> /* Package not found */ }) {
                packageManager.getPackageInfo("eu.chainfire.supersu", 0)
                LogUtils.d(context, "RootChecker", "🔍 SuperSU detected")
                return@safeRun
            }

            // Method 5: Check debug system
            safeRun("RootChecker", onError = { _ -> /* Ignore */ }) {
                val debugProp = safeRun("RootChecker", defaultValue = null) {
                    Class.forName("android.os.SystemProperties")
                        .getMethod("get", String::class.java)
                        .invoke(null, "ro.debuggable") as String
                }
                if (debugProp == "1") {
                    LogUtils.d(context, "RootChecker", "🔍 Debuggable system detected (ro.debuggable=1)")
                    return@safeRun
                }
            }

            // Method 6: Check security property
            safeRun("RootChecker", onError = { _ -> /* Ignore */ }) {
                val secureProp = safeRun("RootChecker", defaultValue = "1") {
                    Class.forName("android.os.SystemProperties")
                        .getMethod("get", String::class.java)
                        .invoke(null, "ro.secure") as String
                }
                if (secureProp == "0") {
                    LogUtils.d(context, "RootChecker", "🔍 Insecure system (ro.secure=0)")
                    return@safeRun
                }
            }

            false
        }
    }


    fun isBootloaderUnlocked(): Boolean {
        return safeRun(
            tag = "RootChecker",
            defaultValue = false,
            onError = { e ->
                LogUtils.e(null, "RootChecker", "Error checking bootloader", e)
            }
        ) {
            // Leggi le proprietà di sistema con safeRun annidati
            val bootState = safeRun("RootChecker", defaultValue = null) {
                Class.forName("android.os.SystemProperties")
                    .getMethod("get", String::class.java)
                    .invoke(null, "ro.boot.verifiedbootstate") as String?
            }

            val bootFlavor = safeRun("RootChecker", defaultValue = null) {
                Class.forName("android.os.SystemProperties")
                    .getMethod("get", String::class.java)
                    .invoke(null, "ro.boot.flash.locked") as String?
            }

            val bootVerified = safeRun("RootChecker", defaultValue = null) {
                Class.forName("android.os.SystemProperties")
                    .getMethod("get", String::class.java)
                    .invoke(null, "ro.boot.veritymode") as String?
            }

            // Log per debug
            LogUtils.d(null, "RootChecker", "Boot state: $bootState, Flash locked: $bootFlavor, Verity: $bootVerified")

            // Controlla vari indicatori
            val state = bootState?.lowercase()
            when {
                state == "orange" || state == "yellow" -> {
                    LogUtils.d(null, "RootChecker", "⚠️ Bootloader probably unlocked (state: $state)")
                    true
                }
                bootFlavor == "0" -> {
                    LogUtils.d(null, "RootChecker", "⚠️ Bootloader unlocked (flash.locked=0)")
                    true
                }
                bootVerified == "disabled" -> {
                    LogUtils.d(null, "RootChecker", "⚠️ Verity disabled")
                    true
                }
                else -> false
            }
        }
    }


    fun isUsbDebuggingEnabled(context: Context): Boolean {
        return safeRun(
            tag = "RootChecker",
            defaultValue = false,
            onError = { e -> false }
        ) {
            val adbEnabled = android.provider.Settings.Global.getInt(
                context.contentResolver,
                android.provider.Settings.Global.ADB_ENABLED,
                0
            ) == 1

            if (adbEnabled) {
                LogUtils.d(context, "RootChecker", "⚠️ USB debugging active")
            }
            adbEnabled
        }
    }

    private fun fileExists(path: String): Boolean {
        return safeRun(
            tag = "RootChecker",
            defaultValue = false,
            onError = { e -> false }
        ) {
            java.io.File(path).exists()
        }
    }


    fun evaluateSecurityRisk(context: Context): SecurityRisk {
        val isRooted = isDeviceRooted(context)
        val isBootloaderUnlocked = isBootloaderUnlocked()
        val isAdbEnabled = isUsbDebuggingEnabled(context)

        // Log dettagliato per debug
        LogUtils.d(context, "RootChecker",
            "Security evaluation: Rooted=$isRooted, BootloaderUnlocked=$isBootloaderUnlocked, ADB=$isAdbEnabled")

        return when {
            isRooted && isBootloaderUnlocked -> {
                LogUtils.d(context, "RootChecker", "⚠️ HIGH RISK: Root + Bootloader unlocked")
                SecurityRisk.HIGH
            }
            isRooted -> {
                LogUtils.d(context, "RootChecker", "⚠️ MIDDLE RISK: Root detected")
                SecurityRisk.MEDIUM
            }
            isBootloaderUnlocked -> {
                LogUtils.d(context, "RootChecker", "⚠️ MIDDLE RISK: Bootloader unlocked")
                SecurityRisk.MEDIUM
            }
            isAdbEnabled -> {
                LogUtils.d(context, "RootChecker", "⚠️ LOW RISK: ADB enabled")
                SecurityRisk.LOW
            }
            else -> {
                LogUtils.d(context, "RootChecker", "✅ No risk detected")
                SecurityRisk.NONE
            }
        }
    }

    enum class SecurityRisk {
        NONE, LOW, MEDIUM, HIGH
    }
}
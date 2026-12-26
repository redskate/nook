import com.android.build.api.dsl.SigningConfig

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    kotlin("kapt")
}

// ============================================================
// FUNCTION TO LOAD VERSION CONSTANTS FROM Constants.kt
// ============================================================
fun loadVersionCodeFromConstants(): Int {
    val constantsFile = project.projectDir.resolve("src/main/java/solutions/semweb/nook/Constants.kt")
    if (!constantsFile.exists()) {
        throw GradleException("Constants.kt not found at: ${constantsFile.absolutePath}")
    }

    val constantsContent = constantsFile.readText()

    val versionCodePattern = """const\s+val\s+VERSION_CODE\s*=\s*(\d+)""".toRegex()
    val versionCodeMatch = versionCodePattern.find(constantsContent)
    val versionCode = versionCodeMatch?.groupValues?.get(1)?.toInt()
        ?: throw GradleException("VERSION_CODE not found in Constants.kt")

    val majorPattern = """const\s+val\s+VERSION_MAJOR\s*=\s*(\d+)""".toRegex()
    val minorPattern = """const\s+val\s+VERSION_MINOR\s*=\s*(\d+)""".toRegex()
    val patchPattern = """const\s+val\s+VERSION_PATCH\s*=\s*(\d+)""".toRegex()

    val major = majorPattern.find(constantsContent)?.groupValues?.get(1)?.toInt() ?: 1
    val minor = minorPattern.find(constantsContent)?.groupValues?.get(1)?.toInt() ?: 0
    val patch = patchPattern.find(constantsContent)?.groupValues?.get(1)?.toInt() ?: 0

    project.ext.set("versionMajor", major)
    project.ext.set("versionMinor", minor)
    project.ext.set("versionPatch", patch)
    project.ext.set("versionCode", versionCode)

    return versionCode
}

// ============================================================
// FUNCTION TO LOAD TURN CREDENTIALS
// ============================================================
fun loadTurnCredentials(): TurnCredentials {
    val username = System.getenv("NOOK_TURN_USERNAME") ?:
    project.findProperty("nook.turn.username") as? String ?: ""

    val password = System.getenv("NOOK_TURN_PASSWORD") ?:
    project.findProperty("nook.turn.password") as? String ?: ""

    val server = System.getenv("NOOK_TURN_SERVER") ?:
    project.findProperty("nook.turn.server") as? String ?:
    "turn:standard.relay.metered.ca:80"

    val stunServer = System.getenv("NOOK_STUN_SERVER") ?:
    project.findProperty("nook.stun.server") as? String ?:
    "stun:stun.relay.metered.ca:80"

    if (username.isNotEmpty() && password.isNotEmpty()) {
        println("✅ TURN credentials loaded from environment")
    } else {
        println("⚠️ No TURN credentials found - file transfer may fail on CGNAT")
        println("   Set NOOK_TURN_USERNAME and NOOK_TURN_PASSWORD environment variables")
    }

    return TurnCredentials(username, password, server, stunServer)
}

data class TurnCredentials(
    val username: String,
    val password: String,
    val server: String,
    val stunServer: String
)

// ============================================================
// FUNCTION TO LOAD EMAIL CREDENTIALS
// ============================================================
fun loadEmailCredentials(): EmailCredentials {
    val emailFrom = System.getenv("NOOK_EMAIL_FROM")
        ?: project.findProperty("nook.email.from") as? String
        ?: ""

    val emailTo = System.getenv("NOOK_EMAIL_TO")
        ?: project.findProperty("nook.email.to") as? String
        ?: ""

    val smtpHost = System.getenv("NOOK_SMTP_HOST")
        ?: project.findProperty("nook.smtp.host") as? String
        ?: ""

    val smtpPortStr = System.getenv("NOOK_SMTP_PORT")
        ?: project.findProperty("nook.smtp.port") as? String
        ?: "587"

    val smtpPort = smtpPortStr.toIntOrNull() ?: 587

    val username = System.getenv("NOOK_SMTP_USERNAME")
        ?: project.findProperty("nook.smtp.username") as? String
        ?: ""

    val password = System.getenv("NOOK_SMTP_PASSWORD")
        ?: project.findProperty("nook.smtp.password") as? String
        ?: ""

    //Write info to log to see at build level whether credentials loaded:
    logger.lifecycle("📌 ENV: NOOK_EMAIL_FROM = '${emailFrom ?: "NOT SET"}'")
    logger.lifecycle("📌 ENV: NOOK_EMAIL_TO   = '${emailTo ?: "NOT SET"}'")
    logger.lifecycle("📌 ENV: NOOK_SMTP_USERNAME = '${username ?: "NOT SET"}'")
    logger.lifecycle("📌 ENV: NOOK_SMTP_PASSWORD = ${if (password.isNotEmpty()) "SET" else "NOT SET"}")
    logger.lifecycle("📌 ENV: NOOK_SMTP_HOST = '${smtpHost ?: "NOT SET"}'")
    logger.lifecycle("📌 ENV: NOOK_SMTP_PORT = '${smtpPortStr ?: "NOT SET"}'")

    if (emailFrom.isNotEmpty() && emailTo.isNotEmpty() && username.isNotEmpty() && password.isNotEmpty()) {
        println("✅ Email credentials loaded")
        println("   📧 From: $emailFrom")
        println("   📧 To: $emailTo")
        println("   📧 SMTP: $smtpHost:$smtpPort")
    } else {
        println("⚠️ No email credentials found")
        println("   Set in local.properties: nook.email.from, nook.email.to, nook.smtp.username, nook.smtp.password")
        println("   OR set env vars: NOOK_EMAIL_FROM, NOOK_EMAIL_TO, NOOK_SMTP_USERNAME, NOOK_SMTP_PASSWORD")
    }

    return EmailCredentials(emailFrom, emailTo, smtpHost, smtpPort, username, password)
}

data class EmailCredentials(
    val emailFrom: String,
    val emailTo: String,
    val smtpHost: String,
    val smtpPort: Int,  // Int per uso interno
    val username: String,
    val password: String
)

// ============================================================
// LOAD ALL CREDENTIALS
// ============================================================
val versionCodeFromConstants = try {
    loadVersionCodeFromConstants()
} catch (e: Exception) {
    println("⚠️ Warning: Error reading version from Constants.kt: ${e.message}")
    255
}

val versionMajor: Int = (project.ext.get("versionMajor") as? Int) ?: 1
val versionMinor: Int = (project.ext.get("versionMinor") as? Int) ?: 1
val versionPatch: Int = (project.ext.get("versionPatch") as? Int) ?: 1
val versionNameString = "$versionMajor.$versionMinor.$versionPatch.$versionCodeFromConstants"

val turnCredentials = loadTurnCredentials()
val emailCredentials = loadEmailCredentials()

println("📱 Building version: $versionNameString (code: $versionCodeFromConstants)")
println("📧 Exceptions Email reporting: ${if (emailCredentials.emailFrom.isNotEmpty()) "ENABLED" else "DISABLED"}")

// ============================================================
// ANDROID CONFIGURATION
// ============================================================
android {
    lint {
        baseline = file("lint-baseline.xml")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "**/libtor.so"
            excludes += "META-INF/LICENSE.md"
            excludes += "META-INF/LICENSE.txt"
            excludes += "META-INF/NOTICE.md"
            excludes += "META-INF/NOTICE.txt"
            excludes += "META-INF/*.version"
        }
    }

    namespace = "solutions.semweb.nook"
    compileSdk = 36

    defaultConfig {
        applicationId = "solutions.semweb.nook"
        minSdk = 26
        targetSdk = 34
        versionCode = versionCodeFromConstants
        versionName = versionNameString
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a"))
        }

        javaCompileOptions {
            annotationProcessorOptions {
                arguments += mapOf(
                    "room.schemaLocation" to "$projectDir/schemas",
                    "room.incremental" to "true"
                )
            }
        }

        // ============================================================
        // TURN CREDENTIALS IN BuildConfig
        // ============================================================
        buildConfigField("String", "TURN_USERNAME", "\"${turnCredentials.username}\"")
        buildConfigField("String", "TURN_PASSWORD", "\"${turnCredentials.password}\"")
        buildConfigField("String", "TURN_SERVER", "\"${turnCredentials.server}\"")
        buildConfigField("String", "STUN_SERVER", "\"${turnCredentials.stunServer}\"")
        buildConfigField("boolean", "TURN_CONFIGURED", "${turnCredentials.username.isNotEmpty() && turnCredentials.password.isNotEmpty()}")

        // ============================================================
        // EMAIL CREDENTIALS IN BuildConfig
        // ============================================================
        buildConfigField("String", "EMAIL_FROM", "\"${emailCredentials.emailFrom}\"")
        buildConfigField("String", "EMAIL_TO", "\"${emailCredentials.emailTo}\"")
        buildConfigField("String", "SMTP_HOST", "\"${emailCredentials.smtpHost}\"")
        buildConfigField("int", "SMTP_PORT", "${emailCredentials.smtpPort}")
        buildConfigField("String", "SMTP_USERNAME", "\"${emailCredentials.username}\"")
        buildConfigField("String", "SMTP_PASSWORD", "\"${emailCredentials.password}\"")
        buildConfigField("boolean", "EMAIL_CONFIGURED", "${emailCredentials.emailFrom.isNotEmpty() && emailCredentials.emailTo.isNotEmpty()}")
    }

    // ============================================================
    // SIGNING CONFIGURATION
    // ============================================================
    signingConfigs {
        create("master") {
            val keystorePath = System.getenv("NOOK_KEYSTORE_PATH") ?:
            project.findProperty("nook.keystore.path") as? String ?:
            "/secure/keystore/nook-master.keystore"

            storeFile = file(keystorePath)

            storeFile?.exists()?.let {
                if (!it) {
                    val error = """
                            ⚠️⚠️⚠️ KEYSTORE NOT FOUND ⚠️⚠️⚠️
                            Path: ${storeFile?.absolutePath}
                            
                            Please set NOOK_KEYSTORE_PATH environment variable or
                            create a local.properties file with:
                            nook.keystore.path=/path/to/your/keystore
                            nook.keystore.password=your-password
                            nook.key.alias=your-alias
                            nook.key.password=your-key-password
                        """.trimIndent()

                    if (gradle.startParameter.taskRequests.any { it.args.any { arg ->
                            arg.contains("assemble") || arg.contains("build")
                        }}) {
                        throw GradleException(error)
                    } else {
                        println(error)
                    }
                }
            }

            storePassword = System.getenv("NOOK_KEYSTORE_PASSWORD") ?:
                    project.findProperty("nook.keystore.password") as? String ?: ""

            keyAlias = System.getenv("NOOK_KEY_ALIAS") ?:
                    project.findProperty("nook.key.alias") as? String ?: ""

            keyPassword = System.getenv("NOOK_KEY_PASSWORD") ?:
                    project.findProperty("nook.key.password") as? String ?: ""

            if (storePassword?.isEmpty() == true || keyAlias?.isEmpty() == true || keyPassword?.isEmpty() == true) {
                println("⚠️ Using debug signing (unsigned) - only for local testing!")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
                storeFile = file(System.getProperty("user.home") + "/.android/debug.keystore")
            }
        }
    }

    // ============================================================
    // BUILD TYPES
    // ============================================================
    buildTypes {
        getByName("debug") {
            isDebuggable = true
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("master")

            val debugSha256Url = System.getenv("NOOK_DEBUG_SHA256_URL") ?:
            project.findProperty("nook.debug.sha256.url") as? String ?:
            "http://localhost/debug/sha256"

            val debugReleasesUrl = System.getenv("NOOK_DEBUG_RELEASES_URL") ?:
            project.findProperty("nook.debug.releases.url") as? String ?:
            "http://localhost/debug/releases/"

            buildConfigField("String", "GITHUB_SHA256_URL", "\"$debugSha256Url\"")
            buildConfigField("String", "GITHUB_RELEASES_URL", "\"$debugReleasesUrl\"")

            buildConfigField("String", "BUILD_TYPE", "\"debug\"")
            buildConfigField("boolean", "DEBUG", "true")
            buildConfigField("String", "VERSION_NAME", "\"${defaultConfig.versionName}\"")
            buildConfigField("int", "VERSION_CODE", "${defaultConfig.versionCode}")
            buildConfigField("String", "FULL_VERSION", "\"${defaultConfig.versionName}-debug\"")

            buildConfigField("String", "SIGNING_CERT", "\"${getSigningCertificateSha256(signingConfig)}\"")
            buildConfigField("String", "SIGNALING_RELAY_URL", "\"${System.getenv("SIGNALING_RELAY_URL")}\"")
            buildConfigField("String", "SIGNALING_RELAY_SECRET_KEY", "\"${System.getenv("SIGNALING_RELAY_SECRET_KEY")}\"")

            if (debugSha256Url.contains("localhost") || debugReleasesUrl.contains("localhost")) {
                println("⚠️  WARNING: Using fallback debug URLs. Set NOOK_DEBUG_SHA256_URL and NOOK_DEBUG_RELEASES_URL environment variables")
            }
        }

        getByName("release") {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )

            signingConfig = signingConfigs.getByName("master")

            buildConfigField("String", "GITHUB_SHA256_URL", "\"https://raw.githubusercontent.com/redskate/nook/refs/heads/master/app/sha256\"")
            buildConfigField("String", "GITHUB_RELEASES_URL", "\"https://github.com/redskate/nook/raw/refs/heads/master/app/releases/\"")

            // Never ship these credentials in the public APK (BuildConfig is readable by anyone)
            buildConfigField("String", "SMTP_USERNAME", "\"\"")
            buildConfigField("String", "SMTP_PASSWORD", "\"\"")
            buildConfigField("String", "EMAIL_FROM", "\"\"")
            buildConfigField("String", "EMAIL_TO", "\"\"")
            buildConfigField("boolean", "EMAIL_CONFIGURED", "false")
            buildConfigField("String", "TURN_USERNAME", "\"\"")
            buildConfigField("String", "TURN_PASSWORD", "\"\"")
            buildConfigField("boolean", "TURN_CONFIGURED", "false")

            buildConfigField("String", "BUILD_TYPE", "\"release\"")
            buildConfigField("boolean", "DEBUG", "false")
            buildConfigField("String", "VERSION_NAME", "\"${defaultConfig.versionName}\"")
            buildConfigField("int", "VERSION_CODE", "${defaultConfig.versionCode}")
            buildConfigField("String", "FULL_VERSION", "\"${defaultConfig.versionName}\"")

            buildConfigField("String", "SIGNING_CERT", "\"${getSigningCertificateSha256(signingConfig)}\"")
            buildConfigField("String", "SIGNALING_RELAY_URL", "\"${System.getenv("SIGNALING_RELAY_URL")}\"")
            buildConfigField("String", "SIGNALING_RELAY_SECRET_KEY", "\"${System.getenv("SIGNALING_RELAY_SECRET_KEY")}\"")
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }
}

// ============================================================
// HELPER FUNCTIONS
// ============================================================
fun getSigningCertificateSha256(config: SigningConfig?): String {
    if (config?.storeFile == null || !config.storeFile!!.exists()) {
        return "unknown"
    }

    return try {
        val process = ProcessBuilder(
            "keytool", "-list", "-v",
            "-keystore", config.storeFile!!.absolutePath,
            "-storepass", config.storePassword ?: "",
            "-alias", config.keyAlias ?: ""
        ).start()

        val output = process.inputStream.bufferedReader().readText()
        val pattern = "SHA256: ([A-F0-9:]+)".toRegex()
        pattern.find(output)?.groupValues?.get(1)?.replace(":", "")?.lowercase() ?: "unknown"
    } catch (e: Exception) {
        "unknown"
    }
}

// ============================================================
// DEPENDENCIES
// ============================================================
configurations.all {
    resolutionStrategy {
        force("com.google.guava:guava:33.3.1-android")
        exclude(group = "com.google.guava", module = "listenablefuture")
    }
}

dependencies {
    // Core Android
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.10.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.1")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation(libs.androidx.datastore.core)
    implementation(libs.androidx.compose.remote.creation.core)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.exifinterface)

    // Database - Room
    val room_version = "2.8.4"
    implementation("androidx.room:room-runtime:$room_version")
    implementation("androidx.room:room-ktx:$room_version")
    kapt("androidx.room:room-compiler:$room_version")

    // Utils
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("commons-codec:commons-codec:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Network
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.guava:guava:31.1-android") {
        because("Resolves conflict ListenableFuture btw profileinstaller and workmanager")
    }

    // Tor/Orbot
    implementation("info.guardianproject:tor-android:0.4.9.5")
    implementation("info.guardianproject:jtorctl:0.4.5.7")

    // WebRTC
    implementation("io.github.webrtc-sdk:android:114.5735.02")

    // ============================================================
    // EMAIL SENDING (JavaMail)
    // ============================================================
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")

    // ============================================================
    // TESTING
    // ============================================================
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
}

kapt {
    correctErrorTypes = true
    javacOptions {
        option("-Xmaxerrs", "1000")
    }
}
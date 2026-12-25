import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ───────── رقم الإصدار (زِدْ الرقمين معًا قبل كل تحديث) ─────────
val APP_VERSION_CODE = 25
val APP_VERSION_NAME = "1.0.2"

// قراءة إعدادات التوقيع من ملف keystore.properties المحلي (خارج المستودع).
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.mosaedi.assistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mosaedi.assistant"
        minSdk = 26
        targetSdk = 35
        versionCode = APP_VERSION_CODE
        versionName = APP_VERSION_NAME

        // عنوان الخادم الخلفي الافتراضي (ليس سرًا). مرّره عند البناء:
        //   gradle assembleDebug -PmosaediBackendUrl=https://your-server.example.com
        // ويمكن تغييره لاحقًا من شاشة الإعدادات داخل التطبيق.
        val backendUrl = (project.findProperty("mosaediBackendUrl") as String?) ?: ""
        buildConfigField("String", "DEFAULT_BACKEND_URL", "\"$backendUrl\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            // لا مفتاح توقيع أو كلمة مرور في المستودع. يُقرأ التوقيع الثابت
            // من ملف keystore.properties المحلي (مضاف إلى .gitignore).
            // إن لم يوجد الملف يُستخدم توقيع debug للتجربة المحلية فقط.
            val storeFilePath = keystoreProps.getProperty("storeFile")?.trim()
            val storePass = keystoreProps.getProperty("storePassword")?.trim()
            val alias = keystoreProps.getProperty("keyAlias")?.trim()
            val keyPass = keystoreProps.getProperty("keyPassword")?.trim()
            if (!storeFilePath.isNullOrBlank() &&
                !storePass.isNullOrBlank() &&
                !alias.isNullOrBlank() &&
                !keyPass.isNullOrBlank()
            ) {
                signingConfig = signingConfigs.create("releaseLocal") {
                    storeFile = rootProject.file(storeFilePath)
                    storePassword = storePass
                    keyAlias = alias
                    keyPassword = keyPass
                }
            } else {
                signingConfig = signingConfigs.getByName("debugConfig")
            }
            isMinifyEnabled = false
            isShrinkResources = false
        }
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
            isMinifyEnabled = false
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

val copyDebugApk by tasks.registering {
    val sourceApk = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")
    val destinationApk = rootProject.layout.projectDirectory.file("mosaedi-debug.apk")
    inputs.file(sourceApk)
    outputs.file(destinationApk)
    doLast {
        sourceApk.get().asFile.copyTo(destinationApk.asFile, overwrite = true)
    }
}

tasks.matching { it.name == "assembleDebug" }.configureEach {
    finalizedBy(copyDebugApk)
}

// مهام مساعدة لنشر التحديثات بأمان (لا تغيّر إعدادات التوقيع ولا applicationId ولا رقم الإصدار).
tasks.register("verifyVersionBump") {
    group = "verification"
    description = "يتحقق من صحة APP_VERSION_CODE وAPP_VERSION_NAME ومن زيادتهما مقارنة بـ -PprevVersionCode=<n>"
    doLast {
        if (APP_VERSION_CODE <= 0) {
            throw GradleException("APP_VERSION_CODE must be > 0 (got $APP_VERSION_CODE)")
        }
        val semver = Regex("^\\d+\\.\\d+\\.\\d+$")
        if (!semver.matches(APP_VERSION_NAME)) {
            throw GradleException("APP_VERSION_NAME must match X.Y.Z (got $APP_VERSION_NAME)")
        }
        val prevRaw = project.findProperty("prevVersionCode") as String?
        if (!prevRaw.isNullOrBlank()) {
            val prev = prevRaw.trim().toIntOrNull()
                ?: throw GradleException("Invalid -PprevVersionCode value: $prevRaw")
            if (APP_VERSION_CODE <= prev) {
                throw GradleException(
                    "APP_VERSION_CODE ($APP_VERSION_CODE) must be greater than previous versionCode ($prev) before publishing a release."
                )
            }
        }
        logger.lifecycle("Version check OK: versionName=$APP_VERSION_NAME versionCode=$APP_VERSION_CODE")
    }
}

tasks.register("printApkSha256") {
    group = "help"
    description = "يطبع بصمة SHA-256 وحجم ملفات APK المبنية لإرفاقها في mosaedi.apk.sha256"
    doLast {
        val candidates = listOf(
            layout.buildDirectory.file("outputs/apk/debug/app-debug.apk").get().asFile,
            layout.buildDirectory.file("outputs/apk/release/app-release.apk").get().asFile,
            rootProject.layout.projectDirectory.file("mosaedi-debug.apk").asFile
        )
        val existing = candidates.filter { it.exists() && it.isFile }
        if (existing.isEmpty()) {
            logger.lifecycle("No built APK files found.")
            return@doLast
        }
        existing.forEach { apk ->
            val md = MessageDigest.getInstance("SHA-256")
            apk.inputStream().buffered().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            logger.lifecycle("${apk.name}: size=${apk.length()} sha256=$hex")
            logger.lifecycle("mosaedi.apk.sha256 line: $hex  mosaedi.apk")
        }
    }
}


plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mosaedi.assistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mosaedi.assistant"
        minSdk = 26
        targetSdk = 35
        val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()?.takeIf { it > 0 }
        versionCode = if (ciRunNumber != null) 23 + ciRunNumber else 23
        versionName = if (ciRunNumber != null) "1.0.$ciRunNumber" else "0.7.10"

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
            // لا مفتاح توقيع أو كلمة مرور في المستودع. assembleRelease ينتج
            // APK غير موقّع ما لم تُمرَّر بيانات مفتاح المالكة عبر البيئة:
            // KEYSTORE_PATH أو MOSAEDI_KEYSTORE_PATH (وكلمة المرور والاسم المستعار)
            val keystorePath = System.getenv("MOSAEDI_KEYSTORE_PATH")
                ?.takeIf { it.isNotBlank() }
                ?: System.getenv("KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
            val keystorePassword = System.getenv("MOSAEDI_KEYSTORE_PASSWORD")
                ?.takeIf { it.isNotBlank() }
                ?: System.getenv("KEYSTORE_PASSWORD")
            val releaseKeyAlias = System.getenv("MOSAEDI_KEY_ALIAS")
                ?.takeIf { it.isNotBlank() }
                ?: System.getenv("KEY_ALIAS")
            val releaseKeyPassword = System.getenv("MOSAEDI_KEY_PASSWORD")
                ?.takeIf { it.isNotBlank() }
                ?: System.getenv("KEY_PASSWORD")
            if (!keystorePath.isNullOrBlank() &&
                !keystorePassword.isNullOrBlank() &&
                !releaseKeyAlias.isNullOrBlank() &&
                !releaseKeyPassword.isNullOrBlank()
            ) {
                signingConfig = signingConfigs.create("releaseLocal") {
                    storeFile = file(keystorePath)
                    storePassword = keystorePassword
                    keyAlias = releaseKeyAlias
                    keyPassword = releaseKeyPassword
                }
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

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
        versionCode = 23
        versionName = "0.7.10"

        // عنوان الخادم الخلفي الافتراضي (ليس سرًا). مرّره عند البناء:
        //   gradle assembleDebug -PmosaediBackendUrl=https://your-server.example.com
        // ويمكن تغييره لاحقًا من شاشة الإعدادات داخل التطبيق.
        val backendUrl = (project.findProperty("mosaediBackendUrl") as String?) ?: ""
        buildConfigField("String", "DEFAULT_BACKEND_URL", "\"$backendUrl\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            // لا مفتاح توقيع أو كلمة مرور في المستودع. assembleRelease ينتج
            // APK غير موقّع ما لم تُمرَّر بيانات مفتاح المالكة محليًا عبر البيئة:
            // MOSAEDI_KEYSTORE_PATH / MOSAEDI_KEYSTORE_PASSWORD /
            // MOSAEDI_KEY_ALIAS / MOSAEDI_KEY_PASSWORD
            val keystorePath = System.getenv("MOSAEDI_KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                signingConfig = signingConfigs.create("releaseLocal") {
                    storeFile = file(keystorePath)
                    storePassword = System.getenv("MOSAEDI_KEYSTORE_PASSWORD")
                    keyAlias = System.getenv("MOSAEDI_KEY_ALIAS")
                    keyPassword = System.getenv("MOSAEDI_KEY_PASSWORD")
                }
            }
            isMinifyEnabled = false
            isShrinkResources = false
        }
        debug {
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

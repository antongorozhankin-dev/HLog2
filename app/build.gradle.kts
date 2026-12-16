import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// Секреты разметчика и параметры подписи читаются только из локальных
// файлов (они в .gitignore) или переменных окружения. В публичный репозиторий
// они не попадают; без них приложение собирается, но загрузка на сервер
// возвращает понятную ошибку «не настроена».
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun localValue(property: String, env: String): String =
    localProps.getProperty(property)?.takeIf { it.isNotBlank() }
        ?: System.getenv(env).orEmpty()

fun javaString(value: String): String =
    "\"" + value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "") + "\""

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}

android {
    namespace = "net.slvrprojects.hlog2"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "net.slvrprojects.hlog2"
        minSdk = 26
        targetSdk = 37
        versionCode = 13
        versionName = "0.6.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField(
            "String",
            "LABELER_UPLOAD_URL",
            javaString(localValue("hlog2.labeler.uploadUrl", "HLOG2_LABELER_UPLOAD_URL")),
        )
        buildConfigField(
            "String",
            "LABELER_USER",
            javaString(localValue("hlog2.labeler.user", "HLOG2_LABELER_USER")),
        )
        buildConfigField(
            "String",
            "LABELER_PASSWORD",
            javaString(localValue("hlog2.labeler.password", "HLOG2_LABELER_PASSWORD")),
        )
        buildConfigField(
            "String",
            "CRASH_ENDPOINT",
            javaString(localValue("hlog2.crash.endpoint", "HLOG2_CRASH_ENDPOINT")),
        )
        buildConfigField(
            "String",
            "CRASH_API_KEY",
            javaString(localValue("hlog2.crash.apiKey", "HLOG2_CRASH_API_KEY")),
        )
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Локально debug и release подписываются одним ключом, чтобы
            // отладочная сборка не конфликтовала с release при установке.
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            optimization {
                enable = false
            }
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // ONNX Runtime ships large native libraries for every ABI, so build one
    // APK per ABI instead of a ~170 MB universal debug APK.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }
}

dependencies {
    implementation(files("libs/crashreporter.aar"))
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.okhttp.android)
    implementation(libs.onnxruntime.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}

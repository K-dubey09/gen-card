plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gencard.mobile"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.gencard.mobile"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/license.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1"
            )
        }
        jniLibs {
            // Tesseract4Android and other native libs may both ship libc++_shared.
            pickFirsts += "lib/**/libc++_shared.so"
        }
    }

    lint {
        // Lint must not block CI builds; correctness is verified by tests + manual QA.
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // PDF text layer extraction (pure Java port of Apache PDFBox).
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    // OCR engine + native Tesseract/Libleptonica binaries (JitPack).
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")

    // PP-OCRv4 / TrOCR / MiniLM runtimes — on-device ONNX inference.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    // Qwen2.5-1.5B-Instruct (.task) — MediaPipe LLM Inference runtime.
    implementation("com.google.mediapipe:tasks-genai:0.10.24")
}

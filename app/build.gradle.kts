plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "cz.cermak.fotodoslozky"
    compileSdk = 35

    defaultConfig {
        applicationId = "cz.cermak.fotodoslozky"
        minSdk = 26
        targetSdk = 35
        versionCode = 78
        versionName = "1.43"
        // jen 64bitové ARM procesory (všechny současné Samsungy) – APK výrazně menší
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    // model gest se načítá přímo z assets – nekomprimovat
    androidResources {
        noCompress += "task"
    }

    // Stálý podpisový klíč z GitHub Secrets (workflow ho uloží a předá cestu v KEYSTORE_FILE).
    // Díky němu jde novou verzi nainstalovat přes starou bez odinstalace.
    val keystoreFile = System.getenv("KEYSTORE_FILE")
    signingConfigs {
        create("release") {
            if (keystoreFile != null) {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // bez klíče (místní sestavení) se podepíše debug klíčem
            signingConfig = if (keystoreFile != null) signingConfigs.getByName("release")
            else signingConfigs.getByName("debug")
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
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/**",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST"
            )
        }
    }
}

dependencies {
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    // portrét / noc / HDR přes rozšíření výrobce (Samsung)
    implementation("androidx.camera:camera-extensions:$camerax")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.security:security-crypto:1.0.0")
    // SMB 2/3 klient (sdílené složky Windows)
    implementation("com.hierynomus:smbj:0.13.0")
    // FTP / FTPS
    implementation("commons-net:commons-net:3.11.1")
    // SFTP (udržovaný fork JSch)
    implementation("com.github.mwiede:jsch:0.2.20")
    // vložený náhled (EXIF miniatura) do fotek – Apache, pevná verze
    implementation("org.apache.commons:commons-imaging:1.0.0-alpha6")
    // přehrávání videí v náhledu (standardní přehrávač Googlu)
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    // softwarový portrét: rozpoznání osoby (model je součástí aplikace)
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    // čtení QR kódů (model je součástí aplikace)
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    // skenování dokumentů (okno zajišťují Služby Google Play)
    implementation("com.google.android.gms:play-services-mlkit-document-scanner:16.0.0-beta1")
    // focení gestem (otevřená dlaň)
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
}

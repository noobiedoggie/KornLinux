import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val abi = project.property("abi") as String
val key = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "org.kornlinux"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "org.kornlinux"
        minSdk = 30
        // À partir de 29, Android interdit de lancer des programmes installés après coup.
        targetSdk = 28
        versionCode = 10
        versionName = "1.1.3"
        ndk { abiFilters += abi }
    }
    signingConfigs {
        if (key.isNotEmpty()) create("korn") {
            storeFile = rootProject.file(key.getProperty("file"))
            storePassword = key.getProperty("password")
            keyAlias = key.getProperty("alias")
            keyPassword = key.getProperty("password")
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("korn")
            // Retire ce qui ne sert pas et optimise le reste : moins de code à charger, moins d'images perdues.
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    sourceSets["main"].assets.srcDir("src/$abi/assets")
    androidResources { noCompress += "bin" }
    // PRoot doit exister comme vrai fichier pour être lancé.
    packaging { jniLibs { useLegacyPackaging = true } }
    buildFeatures { buildConfig = true; aidl = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Hors Play Store : targetSdk 28 est voulu.
    lint { disable += "ExpiredTargetSdkVersion" }
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }

dependencies {
    implementation(project(":terminal-view"))
    implementation(project(":x11"))
    implementation("androidx.webkit:webkit:1.18.0")
    // Donne à Android la liste baseline-prof.txt : il compile d'avance l'interface, fluide dès les premières ouvertures.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
}

plugins { id("com.android.library") }

android {
    namespace = "com.termux.x11"
    compileSdk = 36
    defaultConfig { minSdk = 30 }
    buildFeatures { aidl = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

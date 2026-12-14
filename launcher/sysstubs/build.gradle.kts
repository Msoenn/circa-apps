// Compile-time stubs for the @SystemApi classes the launcher extends (TrustAgentService). The public
// android.jar strips them; at run time the real framework classes on the boot classpath are used (the
// launcher is a platform-signed priv-app). This module is `compileOnly`: nothing of it ends up in the APK.
plugins {
    id("com.android.library")
}

android {
    namespace = "org.circa.sysstubs"
    compileSdk = 37
    defaultConfig { minSdk = 34 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

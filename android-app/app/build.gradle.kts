plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "pl.norbert.sensormonitor"
    compileSdk = 37
    defaultConfig {
        applicationId = "pl.norbert.sensormonitor"
        minSdk = 31
        targetSdk = 36
        versionCode = 11
        versionName = "0.7.1"
    }
    buildFeatures { compose = true }
    // Device tests must never replace or uninstall the user's gateway and history.
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation("androidx.work:work-runtime:2.10.1")
    implementation(platform("androidx.compose:compose-bom:2025.08.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.3")
    implementation("no.nordicsemi.android:ble:2.11.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

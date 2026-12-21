// The Android remote carrier pieces shared by the SIM phone's app and the Android client:
// the signaling HTTP API, the room settings, TURN credentials and the WebRTC data channel.
// The pure protocol rules (messages, RtcSignal, RtcPathPolicy, TransportPolicy) stay in :core.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.tether.remote"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    api(project(":core")) { exclude(group = "org.json") } // Android has org.json built in
    api("com.squareup.okhttp3:okhttp:4.12.0") // signaling HTTP API and WebSocket (protocol/REMOTE.md)
    api("io.github.webrtc-sdk:android:137.7151.05") // the WebRTC data channel (protocol/REMOTE.md §6)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

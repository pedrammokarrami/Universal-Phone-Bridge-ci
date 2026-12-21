// Shell-side helper. Runs under app_process as uid 2000 (shell); no Android Context of its own.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.tether.helper"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    lint {
        abortOnError = false
        error += "NewApi"
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(17) }

// System-API classes the helper (shell user) uses that the public SDK leaves out (src/stubs: PreciseCallState): compiled
// on their own and put on the compile classpath only. They are never packaged; at run time Android's own classes answer.
val compileHiddenApiStubs = tasks.register<JavaCompile>("compileHiddenApiStubs") {
    source(fileTree("src/stubs/java"))
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("hidden-api-stubs/classes"))
    options.release.set(17)
}
val hiddenApiStubs = tasks.register<Jar>("hiddenApiStubsJar") {
    from(compileHiddenApiStubs)
    archiveFileName.set("hidden-api-stubs.jar")
    destinationDirectory.set(layout.buildDirectory.dir("hidden-api-stubs"))
}

dependencies {
    compileOnly(files(hiddenApiStubs.flatMap { it.archiveFile }).builtBy(hiddenApiStubs))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}

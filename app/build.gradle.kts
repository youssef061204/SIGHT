import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "org.sight.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "org.sight.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "3.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Meta Wearables Developer Center settings. Defaults are the documented Developer Mode "0"
        // placeholders. Real values belong in ~/.gradle/gradle.properties, -P flags or environment
        // variables, never in this repository.
        fun metaSetting(name: String, env: String, default: String) =
            providers.gradleProperty(name).orElse(providers.environmentVariable(env)).getOrElse(default)
        val metaApplicationId = metaSetting("sightMetaApplicationId", "SIGHT_META_APPLICATION_ID", "0")
        val metaClientToken = metaSetting("sightMetaClientToken", "SIGHT_META_CLIENT_TOKEN", "0")
        val metaCallbackScheme = metaSetting("sightMetaCallbackScheme", "SIGHT_META_CALLBACK_SCHEME", "sightglasses")
        val metaCallbackHost = metaSetting("sightMetaCallbackHost", "SIGHT_META_CALLBACK_HOST", "meta-callback")
        // Physical frame geometry is unvalidated until the hardware chart test in docs/meta-glasses.md.
        val glassesRotation = metaSetting("sightMetaGlassesRotation", "SIGHT_META_GLASSES_ROTATION", "0")
        val glassesMirrored = metaSetting("sightMetaGlassesMirrored", "SIGHT_META_GLASSES_MIRRORED", "false")
        require(glassesRotation in setOf("0", "90", "180", "270")) { "sightMetaGlassesRotation must be 0, 90, 180 or 270" }
        require(glassesMirrored in setOf("true", "false")) { "sightMetaGlassesMirrored must be true or false" }
        manifestPlaceholders += mapOf(
            "metaApplicationId" to metaApplicationId, "metaClientToken" to metaClientToken,
            "metaCallbackScheme" to metaCallbackScheme, "metaCallbackHost" to metaCallbackHost)
        buildConfigField("boolean", "META_DEVELOPER_MODE", (metaApplicationId == "0" && metaClientToken == "0").toString())
        buildConfigField("String", "META_CALLBACK_URI", "\"$metaCallbackScheme://$metaCallbackHost\"")
        buildConfigField("int", "META_GLASSES_ROTATION", glassesRotation)
        buildConfigField("boolean", "META_GLASSES_MIRRORED", glassesMirrored)
        buildConfigField("String", "META_GLASSES_CALIBRATION",
            "\"provisional-unvalidated-rotation$glassesRotation-mirrored$glassesMirrored\"")
    }
    // The official MDK fixtures are shared with the isolated adapter suite instead of copied.
    sourceSets["androidTest"].assets.srcDir("../integrations/meta/adapter/src/androidTest/assets")
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    androidResources { noCompress += listOf("tflite", "zip") }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    lint { abortOnError = true }
}
dependencies {
    implementation(project(":core"))
    implementation(project(":perception"))
    // Optional glasses camera; only touched at runtime on API 31+.
    implementation(project(":meta"))
    implementation("com.meta.wearable:mwdat-core:1.0.1")
    implementation("com.meta.wearable:mwdat-camera:1.0.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    // CameraX exposes ListenableFuture; MediaPipe's implementation-only Guava no longer exports it.
    // Match the existing resolved runtime rather than selecting Guava's empty conflict-avoidance jar.
    implementation("com.google.guava:guava:32.0.1-jre")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    implementation("com.alphacephei:vosk-android:0.3.75")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.04.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    // Simulated glasses exist only in instrumentation APKs; never a runtime fallback.
    androidTestImplementation("com.meta.wearable:mwdat-mockdevice:1.0.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

tasks.register("verifyVoiceModel") {
    val archive = layout.projectDirectory.file("src/main/assets/voice-model-small-en-us-0.15.zip")
    inputs.file(archive)
    doLast {
        check(archive.asFile.isFile) { "Run scripts/fetch-voice-model.ps1 before building: bundled offline voice model is missing" }
        val digest = MessageDigest.getInstance("SHA-256")
        archive.asFile.inputStream().use { stream ->
            val buffer = ByteArray(65_536)
            while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        check(hash == "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498") { "Refusing unverified voice model" }
    }
}
tasks.named("preBuild") { dependsOn("verifyVoiceModel") }


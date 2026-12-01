import java.util.Properties

plugins {
 id("com.android.application")
 id("org.jetbrains.kotlin.android")
 id("org.jetbrains.kotlin.plugin.compose")
}
val releaseMetadata = Properties().apply {
 rootProject.file("../dex/release-version.properties").inputStream().use { load(it) }
}
val projectRelease = releaseMetadata.getProperty("build")
android {
 namespace = "io.github.yawasau.speedbackup.webview"
 compileSdkVersion("android-37.2")
 defaultConfig { applicationId = "io.github.yawasau.speedbackup.webview"; minSdk = 28; targetSdk = 36; versionCode = releaseMetadata.getProperty("versionCode").toInt(); versionName = projectRelease }
 sourceSets["main"].apply { manifest.srcFile("../AndroidManifest.xml"); java.srcDir(layout.buildDirectory.dir("generated/host").get().asFile); res.srcDir("../res") }
 buildFeatures { compose = true; buildConfig = true }
 defaultConfig {
  ndk { abiFilters += "arm64-v8a" }
  buildConfigField("int", "PROJECT_BUILD", projectRelease.removePrefix("v").toInt().toString()) }
 buildTypes { release { isMinifyEnabled = true; isShrinkResources = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt")) } }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) } }
val prepareBackend by tasks.registering(Sync::class) {
 val backend = rootProject.file("../tools")
 val names = listOf("speednative","classes.dex","tools.sh","busybox","cmd","dex_check.sh","find","keycheck","smbclient","soc.json","tar","zstd")
 doFirst { names.forEach { check(backend.resolve(it).isFile) { "Missing backend file $it" } } }
 from(backend) {
  include(names)
  into("backend/tools")
  // AAPT stores .dex entries uncompressed. The backend Dex runs only after extraction.
  rename { name -> if (name == "classes.dex") "classes.dex.payload" else name }
 }
 from(rootProject.files("../start.sh","../backup_settings.json")) { into("backend") }
 into(layout.buildDirectory.dir("generated/backendAssets"))
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/backendAssets").get().asFile)
tasks.named("preBuild") { dependsOn(prepareBackend) }
val prepareHost by tasks.registering(Copy::class) { from("../MainActivity.java"); into(layout.buildDirectory.dir("generated/host")) }
// Copy only the Android-independent shared helper sources, not Dex APIs.
val prepareOpenCc by tasks.registering(Sync::class) {
 doFirst {
  for (name in listOf("SpeedBackupIcons.java", "UnixHttpConnection.java")) {
   check(file("../../dex/app/src/main/java/com/xayah/dex/$name").isFile) { "Missing shared helper: $name; use the complete project checkout." }
  }
 }
 from("../../dex/app/src/main/java") {
  include("com/xayah/dex/SpeedBackupIcons.java", "com/xayah/dex/UnixHttpConnection.java")
 }
 into(layout.buildDirectory.dir("generated/opencc"))
}
android.sourceSets["main"].java.srcDir(layout.buildDirectory.dir("generated/opencc").get().asFile)
tasks.named("preBuild") { dependsOn(prepareHost, prepareOpenCc) }
dependencies {
 implementation("androidx.compose.material3:material3:1.6.0-SNAPSHOT")
 implementation("androidx.compose.material:material-icons-extended:1.7.8")
 implementation("com.materialkolor:material-kolor-material3:6.1.0")
 implementation("com.github.topjohnwu.libsu:core:6.0.0-4910d8dc-SNAPSHOT")
 implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-e58b388-sb2-SNAPSHOT")
 implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.5-e58b388-sb2-SNAPSHOT")
 implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.9.5-b00169b-sb1-SNAPSHOT")
 implementation("top.yukonga.miuix.kmp:miuix-nav-android:0.9.5-e58b388-sb2-SNAPSHOT")
 implementation("com.materialkolor:material-color-utilities:6.1.0")
 implementation("io.github.kyant0:shapes-android:1.2.1")
 implementation("androidx.compose.foundation:foundation:1.12.1")
 implementation("androidx.compose.animation:animation:1.12.1")
 implementation("androidx.activity:activity-compose:1.13.0")
 implementation("io.github.kyant0:backdrop-android:2.0.1-eb4a0ea2-SNAPSHOT")
}

// Audited stable dependency alignment; constraints do not add unused libraries.
dependencies { constraints {
 implementation("androidx.annotation:annotation:1.11.0")
 implementation("androidx.annotation:annotation-experimental:1.6.0")
 implementation("androidx.annotation:annotation-jvm:1.11.0")
 implementation("androidx.autofill:autofill:1.3.0")
 implementation("androidx.collection:collection:1.7.0")
 implementation("androidx.collection:collection-jvm:1.7.0")
 implementation("androidx.collection:collection-ktx:1.7.0")
 implementation("androidx.compose.animation:animation:1.12.1")
 implementation("androidx.compose.animation:animation-android:1.12.1")
 implementation("androidx.compose.animation:animation-core:1.12.1")
 implementation("androidx.compose.animation:animation-core-android:1.12.1")
 implementation("androidx.compose.foundation:foundation:1.12.1")
 implementation("androidx.compose.foundation:foundation-android:1.12.1")
 implementation("androidx.compose.foundation:foundation-layout:1.12.1")
 implementation("androidx.compose.foundation:foundation-layout-android:1.12.1")
 implementation("androidx.compose.runtime:runtime:1.12.1")
 implementation("androidx.compose.runtime:runtime-android:1.12.1")
 implementation("androidx.compose.runtime:runtime-annotation:1.12.1")
 implementation("androidx.compose.runtime:runtime-annotation-android:1.12.1")
 implementation("androidx.compose.runtime:runtime-retain:1.12.1")
 implementation("androidx.compose.runtime:runtime-retain-android:1.12.1")
 implementation("androidx.compose.runtime:runtime-saveable:1.12.1")
 implementation("androidx.compose.runtime:runtime-saveable-android:1.12.1")
 implementation("androidx.compose.ui:ui:1.12.1")
 implementation("androidx.compose.ui:ui-android:1.12.1")
 implementation("androidx.compose.ui:ui-geometry:1.12.1")
 implementation("androidx.compose.ui:ui-geometry-android:1.12.1")
 implementation("androidx.compose.ui:ui-graphics:1.12.1")
 implementation("androidx.compose.ui:ui-graphics-android:1.12.1")
 implementation("androidx.compose.ui:ui-text:1.12.1")
 implementation("androidx.compose.ui:ui-text-android:1.12.1")
 implementation("androidx.compose.ui:ui-unit:1.12.1")
 implementation("androidx.compose.ui:ui-unit-android:1.12.1")
 implementation("androidx.compose.ui:ui-util:1.12.1")
 implementation("androidx.compose.ui:ui-util-android:1.12.1")
 implementation("androidx.concurrent:concurrent-futures:1.3.0")
 implementation("androidx.core:core:1.19.1")
 implementation("androidx.core:core-ktx:1.19.1")
 implementation("androidx.customview:customview-poolingcontainer:1.1.0")
 implementation("androidx.emoji2:emoji2:1.7.0")
 implementation("androidx.graphics:graphics-path:1.1.0")
 implementation("androidx.lifecycle:lifecycle-common:2.11.1")
 implementation("androidx.lifecycle:lifecycle-common-jvm:2.11.1")
 implementation("androidx.lifecycle:lifecycle-livedata-core:2.11.1")
 implementation("androidx.lifecycle:lifecycle-process:2.11.1")
 implementation("androidx.lifecycle:lifecycle-runtime:2.11.1")
 implementation("androidx.lifecycle:lifecycle-runtime-android:2.11.1")
 implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
 implementation("androidx.lifecycle:lifecycle-runtime-compose-android:2.11.1")
 implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
 implementation("androidx.lifecycle:lifecycle-runtime-ktx-android:2.11.1")
 implementation("androidx.lifecycle:lifecycle-viewmodel:2.11.1")
 implementation("androidx.lifecycle:lifecycle-viewmodel-android:2.11.1")
 implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.1")
 implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.11.1")
 implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate-android:2.11.1")
 implementation("androidx.navigationevent:navigationevent:1.2.0")
 implementation("androidx.navigationevent:navigationevent-android:1.2.0")
 implementation("androidx.navigationevent:navigationevent-compose:1.2.0")
 implementation("androidx.navigationevent:navigationevent-compose-android:1.2.0")
 implementation("androidx.profileinstaller:profileinstaller:1.4.1")
 implementation("androidx.savedstate:savedstate:1.5.0")
 implementation("androidx.savedstate:savedstate-android:1.5.0")
 implementation("androidx.savedstate:savedstate-compose:1.5.0")
 implementation("androidx.savedstate:savedstate-compose-android:1.5.0")
 implementation("androidx.savedstate:savedstate-ktx:1.5.0")
 implementation("androidx.startup:startup-runtime:1.2.0")
 implementation("androidx.tracing:tracing:2.0.5")
 implementation("androidx.versionedparcelable:versionedparcelable:1.2.1")
 implementation("androidx.window:window:1.5.1")
 implementation("androidx.window:window-core:1.5.1")
 implementation("androidx.window:window-core-android:1.5.1")
 implementation("com.materialkolor:material-color-utilities") { version { strictly("6.1.0") } }
 implementation("com.materialkolor:material-color-utilities-android") { version { strictly("6.1.0") } }
 implementation("dev.drewhamilton.poko:poko-annotations:0.23.2")
 implementation("dev.drewhamilton.poko:poko-annotations-jvm:0.23.2")
 implementation("org.jetbrains.androidx.lifecycle:lifecycle-common:2.11.0")
 implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime:2.11.0")
 implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
 implementation("org.jetbrains.androidx.savedstate:savedstate:1.4.0")
 implementation("org.jetbrains.androidx.savedstate:savedstate-compose:1.4.0")
 implementation("org.jetbrains.compose.animation:animation:1.12.2")
 implementation("org.jetbrains.compose.animation:animation-android:1.12.2")
 implementation("org.jetbrains.compose.animation:animation-core:1.12.2")
 implementation("org.jetbrains.compose.animation:animation-core-android:1.12.2")
 implementation("org.jetbrains.compose.foundation:foundation:1.12.2")
 implementation("org.jetbrains.compose.foundation:foundation-android:1.12.2")
 implementation("org.jetbrains.compose.foundation:foundation-layout:1.12.2")
 implementation("org.jetbrains.compose.foundation:foundation-layout-android:1.12.2")
 implementation("org.jetbrains.compose.material:material-ripple:1.12.2")
 implementation("org.jetbrains.compose.material:material-ripple-android:1.12.2")
 implementation("org.jetbrains.compose.runtime:runtime:1.12.2")
 implementation("org.jetbrains.compose.runtime:runtime-android:1.12.2")
 implementation("org.jetbrains.compose.runtime:runtime-saveable:1.12.2")
 implementation("org.jetbrains.compose.runtime:runtime-saveable-android:1.12.2")
 implementation("org.jetbrains.compose.ui:ui:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-android:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-geometry:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-geometry-android:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-graphics:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-graphics-android:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-text:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-text-android:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-unit:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-unit-android:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-util:1.12.2")
 implementation("org.jetbrains.compose.ui:ui-util-android:1.12.2")
 implementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.21")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-bom:1.11.0")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0")
 implementation("org.jetbrains.kotlinx:kotlinx-serialization-bom:1.13.0")
 implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
 implementation("org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.13.0")
 implementation("org.jetbrains:annotations:26.1.0")
 implementation("org.jspecify:jspecify:1.0.1")
} }

plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}
// Distinct variant tasks and outputs keep the normal LSPosed package intact.
val fpaCompat = providers.gradleProperty("fpaCompat").orNull == "true"
if (fpaCompat) layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("fpa-app"))
android {
    // Keep the source namespace stable; applicationId is the installed/module package.
    namespace = "io.github.xblocker"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.github.bileizhen.xblocker"
        minSdk = 28
        targetSdk = 36
        versionCode = 27
        versionName = "0.3.8"
        buildConfigField("boolean", "FPA_COMPAT", fpaCompat.toString())
        manifestPlaceholders["xposedMinVersion"] = if (fpaCompat) "82" else "93"
        manifestPlaceholders["moduleLabel"] = if (fpaCompat) "XBlocker FPA" else "@string/app_name"
        if (fpaCompat) versionNameSuffix = "-fpa.1"
        // The LSPosed repository requires a no-domain package to use the GitHub username.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Supplied by Xiaomi after the app's Super Island service is enabled.
        resValue("string", "xiaomi_app_id", providers.gradleProperty("xiaomiAppId").orElse("").get())
        manifestPlaceholders["xiaomiDebug"] = "false"
    }
    buildTypes {
        getByName("debug") { manifestPlaceholders["xiaomiDebug"] = "true" }
    }
    if (fpaCompat) {
        flavorDimensions += "loader"
        productFlavors { create("fpa") { dimension = "loader" } }
        sourceSets.getByName("main").resources.exclude("META-INF/xposed/**")
    } else {
        sourceSets.getByName("main").java.srcDir("src/standard/java")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    packaging { resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*") }
}
dependencies {
    implementation("org.luckypray:dexkit:2.3.0")
    implementation(project(":core")) { exclude(group = "org.json", module = "json") }
    implementation("androidx.activity:activity-compose:1.12.1")
    implementation("androidx.navigation3:navigation3-runtime:1.1.4")
    implementation("androidx.navigationevent:navigationevent-compose:1.1.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-navigation3-ui-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-squircle-android:0.9.3")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    if (fpaCompat) {
        compileOnly("de.robv.android.xposed:api:82")
    } else {
        compileOnly("io.github.libxposed:api:102.0.0")
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}

import java.nio.file.Paths
import java.util.Properties
import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.gms.google-services")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun buildConfigString(key: String): String {
    val raw = localProps.getProperty(key, "").trim()
    val escaped = raw.replace("\\", "\\\\").replace("\"", "\\\"")
    return "\"$escaped\""
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

fun signingConfigValue(vararg envKeys: String, propKey: String): String {
    for (envKey in envKeys) {
        val envVal = System.getenv(envKey)?.trim()
        if (!envVal.isNullOrEmpty()) {
            return envVal
        }
    }
    return keystoreProps.getProperty(propKey, "").trim()
}

val rawReleaseStorePath = signingConfigValue("SAFEMESH_KEYSTORE_PATH", propKey = "storeFile")
    .trim('"', '\'')
val resolvedReleaseStoreFile = rawReleaseStorePath
    .takeIf { it.isNotEmpty() }
    ?.let { pathText ->
        val candidate = runCatching { Paths.get(pathText) }.getOrNull()
        if (candidate != null && candidate.isAbsolute) {
            candidate.toFile()
        } else {
            rootProject.file(pathText)
        }
    }
val releaseStoreExists = resolvedReleaseStoreFile?.let { it.exists() && it.isFile } == true
val releaseStorePassword = signingConfigValue("SAFEMESH_KEYSTORE_PASSWORD", propKey = "storePassword")
val releaseKeyAlias = signingConfigValue("SAFEMESH_KEYSTORE_ALIAS", "SAFEMESH_KEY_ALIAS", propKey = "keyAlias")
val releaseKeyPassword = signingConfigValue("SAFEMESH_KEYSTORE_KEY_PASSWORD", "SAFEMESH_KEY_PASSWORD", propKey = "keyPassword")

val releaseSigningIssues = buildList {
    if (rawReleaseStorePath.isEmpty()) {
        add("missing keystore path")
    } else if (!releaseStoreExists) {
        add("keystore file not found at $rawReleaseStorePath")
    }
    if (releaseStorePassword.isEmpty()) {
        add("missing store password")
    }
    if (releaseKeyAlias.isEmpty()) {
        add("missing key alias")
    }
    if (releaseKeyPassword.isEmpty()) {
        add("missing key password")
    }
}
val hasReleaseSigning = releaseSigningIssues.isEmpty()

android {
    namespace = "com.safemesh.app"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.safemesh.app"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "SUPABASE_URL", buildConfigString("SUPABASE_URL"))
        buildConfigField("String", "SUPABASE_ANON_KEY", buildConfigString("SUPABASE_ANON_KEY"))
    }

    signingConfigs {
        if (hasReleaseSigning && resolvedReleaseStoreFile != null) {
            create("release") {
                storeFile = resolvedReleaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

gradle.taskGraph.whenReady {
    val runningReleasePackaging = allTasks.any { task ->
        task.name == "assembleRelease" ||
            task.name == "bundleRelease" ||
            task.name == "packageRelease" ||
            task.name == "packageReleaseBundle" ||
            task.name == "signReleaseBundle"
    }
    if (runningReleasePackaging && !hasReleaseSigning) {
        throw GradleException(
            "Release signing configuration is incomplete (${releaseSigningIssues.joinToString("; ")}). " +
                "Set SAFEMESH_KEYSTORE_* environment variables or provide untracked android/keystore.properties.",
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    implementation(platform("androidx.compose:compose-bom:2026.02.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation(platform("com.google.firebase:firebase-bom:35.3.0"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("org.osmdroid:osmdroid-android:6.1.20")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

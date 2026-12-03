import java.io.File
import org.gradle.api.GradleException
import org.gradle.configurationcache.extensions.capitalized

plugins {
    id("com.android.application")
}

fun parseBooleanGradleProperty(name: String): Boolean {
    if (!project.hasProperty(name)) {
        return false
    }
    val raw = project.findProperty(name)?.toString()
    return when (raw) {
        "true" -> true
        "false" -> false
        else -> throw GradleException(
            "Invalid value '${raw ?: ""}' for Gradle property '-P$name'. Only 'true' or 'false' is allowed."
        )
    }
}

val allowUnsignedRelease = parseBooleanGradleProperty("allowUnsignedRelease")
val releaseRehearsal = parseBooleanGradleProperty("releaseRehearsal")
// Version code scheme: MAJOR * 1_000_000 + MINOR * 10_000 + PATCH * 100 + N
val baseVersionCode = 2010701
if (releaseRehearsal && baseVersionCode <= 1) {
    throw GradleException("baseVersionCode ($baseVersionCode) must be > 1 for -PreleaseRehearsal=true.")
}

val releaseStoreFileEnv: String? = System.getenv("SYNCTHING_RELEASE_STORE_FILE")
val releaseKeyAliasEnv: String? = System.getenv("SYNCTHING_RELEASE_KEY_ALIAS")
val signingPasswordEnv: String? = System.getenv("SIGNING_PASSWORD")
val resolvedReleaseStoreFile: File? = releaseStoreFileEnv
    ?.takeIf { it.isNotBlank() }
    ?.let { rootProject.file(it) }
val releaseSigningEnvVars: Map<String, String?> = linkedMapOf(
    "SYNCTHING_RELEASE_STORE_FILE" to releaseStoreFileEnv,
    "SYNCTHING_RELEASE_KEY_ALIAS" to releaseKeyAliasEnv,
    "SIGNING_PASSWORD" to signingPasswordEnv,
)

dependencies {
    implementation("eu.chainfire:libsuperuser:1.1.1")
    implementation("com.google.android.material:material:1.8.0")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("org.mindrot:jbcrypt:0.4")
    implementation("com.google.guava:guava:32.1.3-android")
    implementation("com.annimon:stream:1.2.2")
    implementation("com.android.volley:volley:1.2.1")
    implementation("commons-io:commons-io:2.11.0")

    implementation("com.journeyapps:zxing-android-embedded:4.3.0") {
        isTransitive = false
    }
    implementation("com.google.zxing:core:3.4.1")

    implementation("androidx.constraintlayout:constraintlayout:2.0.4")
    implementation("com.google.dagger:dagger:2.49")
    annotationProcessor("com.google.dagger:dagger-compiler:2.49")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:rules:1.4.0")
    androidTestImplementation("androidx.annotation:annotation:1.2.0")
}

android {
    val ndkVersionShared = rootProject.extra.get("ndkVersionShared")
    // Changes to these values need to be reflected in `../docker/Dockerfile`
    compileSdk = 34
    buildToolsVersion = "34.0.0"
    ndkVersion = "${ndkVersionShared}"

    buildFeatures {
        dataBinding = true
        viewBinding = true
    }

    defaultConfig {
        applicationId = "io.github.codexgw.syncthingandroid"
        minSdk = 21
        targetSdk = 33
        versionCode = if (releaseRehearsal) baseVersionCode - 1 else baseVersionCode
        versionName = "2.1.7.1"
        testApplicationId = "io.github.codexgw.syncthingandroid.test"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        resValue("string", "app_label", "Syncthing")
    }

    signingConfigs {
        create("release") {
            if (resolvedReleaseStoreFile != null) {
                storeFile = resolvedReleaseStoreFile
            }
            if (!signingPasswordEnv.isNullOrBlank()) {
                storePassword = signingPasswordEnv
                keyPassword = signingPasswordEnv
            }
            if (!releaseKeyAliasEnv.isNullOrBlank()) {
                keyAlias = releaseKeyAliasEnv
            }
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
            resValue("string", "app_label", "Syncthing (Debug)")
            isDebuggable = true
            isJniDebuggable = true
            isRenderscriptDebuggable = true
            isMinifyEnabled = false
        }
        getByName("release") {
            signingConfig = if (allowUnsignedRelease) {
                null
            } else {
                signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }

    // Otherwise libsyncthing.so doesn't appear where it should in installs
    // based on app bundles, and thus nothing works.
    packagingOptions {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

project.afterEvaluate {
    android.buildTypes.forEach {
        tasks.named("merge${it.name.capitalized()}JniLibFolders") {
            dependsOn(":syncthing:buildNative")
        }
    }
}

val releaseSigningTaskNames = setOf(
    "assembleRelease",
    "bundleRelease",
    "packageRelease",
    "packageReleaseBundle",
    "packageReleaseUniversalApk",
    "signReleaseBundle",
    "validateSigningRelease",
    "installRelease",
    "lintVitalRelease",
    "lintVitalAnalyzeRelease",
    "lintVitalReportRelease",
)

gradle.taskGraph.whenReady {
    val releaseTasks = allTasks.filter { task ->
        task.project == project && task.name in releaseSigningTaskNames
    }
    if (releaseTasks.isEmpty()) {
        return@whenReady
    }

    val setSigningEnvVars = releaseSigningEnvVars.filterValues { it != null }.keys

    if (allowUnsignedRelease) {
        if (releaseRehearsal) {
            throw GradleException(
                "Refusing unsigned rehearsal build: -PallowUnsignedRelease=true cannot be combined with " +
                    "-PreleaseRehearsal=true. Rehearsal builds must always be signed."
            )
        }
        if (setSigningEnvVars.isNotEmpty()) {
            throw GradleException(
                "Refusing unsigned release build: -PallowUnsignedRelease=true cannot be used while release " +
                    "signing environment variable(s) are set (${setSigningEnvVars.joinToString(", ")}). " +
                    "Unset all release signing environment variables for unsigned inspection builds, or omit " +
                    "-PallowUnsignedRelease=true for signed release builds."
            )
        }
        return@whenReady
    }

    val missingOrBlankEnvVars = releaseSigningEnvVars.filterValues { it.isNullOrBlank() }.keys
    if (missingOrBlankEnvVars.isNotEmpty()) {
        throw GradleException(
            "Release signing is required for ${releaseTasks.joinToString(", ") { it.path }}, " +
                "but required environment variable(s) are missing or blank: " +
                "${missingOrBlankEnvVars.joinToString(", ")}. " +
                "Set SYNCTHING_RELEASE_STORE_FILE, SYNCTHING_RELEASE_KEY_ALIAS, and SIGNING_PASSWORD " +
                "(or pass -PallowUnsignedRelease=true for an unsigned inspection/CI build)."
        )
    }

    val keystoreFile = resolvedReleaseStoreFile!!
    if (!keystoreFile.isFile || !keystoreFile.canRead()) {
        throw GradleException(
            "Release signing keystore SYNCTHING_RELEASE_STORE_FILE is not a readable regular file: " +
                keystoreFile.path
        )
    }

    if (android.buildTypes.getByName("release").signingConfig == null) {
        throw GradleException(
            "Release buildType has no signingConfig configured while signed release assembly was requested."
        )
    }
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    System.getProperty("SYNCTHING_LIVE_CORE_BIN")?.let {
        systemProperty("SYNCTHING_LIVE_CORE_BIN", it)
    }
}

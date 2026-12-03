import java.io.File
import java.util.Properties
import org.gradle.api.GradleException
import ru.vyarus.gradle.plugin.python.task.PythonTask

plugins {
    id("ru.vyarus.use-python") version "3.0.0"
}

fun readNdkRevision(ndkDir: File): String? {
    val propsFile = File(ndkDir, "source.properties")
    if (!propsFile.isFile) {
        return null
    }
    val props = Properties()
    propsFile.inputStream().use { props.load(it) }
    return props.getProperty("Pkg.Revision")?.trim()
}

tasks.register<PythonTask>("buildNative") {
    val ndkVersionShared = rootProject.extra.get("ndkVersionShared").toString()
    val syncthingAbis = (project.findProperty("syncthingAbis") as String?)
        ?: System.getenv("SYNCTHING_ABIS")
        ?: "arm64"
    val extraLdflags = System.getenv("EXTRA_LDFLAGS") ?: ""
    val androidNdkHomeEnv = System.getenv("ANDROID_NDK_HOME")?.trim().orEmpty()
    val androidHomeEnv = System.getenv("ANDROID_HOME")?.trim().orEmpty()

    val effectiveNdkDir: File? = when {
        androidNdkHomeEnv.isNotEmpty() -> File(androidNdkHomeEnv).canonicalFile
        androidHomeEnv.isNotEmpty() -> File(androidHomeEnv, "ndk/$ndkVersionShared").canonicalFile
        else -> null
    }
    val effectiveNdkPath = effectiveNdkDir?.path ?: ""
    val effectiveNdkRevision = effectiveNdkDir?.let { readNdkRevision(it) } ?: ""

    doFirst {
        if (effectiveNdkDir == null) {
            throw GradleException("ANDROID_HOME or ANDROID_NDK_HOME must be defined for buildNative")
        }
        val actualRevision = readNdkRevision(effectiveNdkDir)
            ?: throw GradleException("NDK source.properties not found or missing Pkg.Revision at ${effectiveNdkDir.path}")
        if (actualRevision != ndkVersionShared) {
            throw GradleException(
                "Effective NDK (${effectiveNdkDir.path}) has Pkg.Revision=$actualRevision, expected pinned NDK $ndkVersionShared"
            )
        }
    }

    environment("NDK_VERSION", ndkVersionShared)
    environment("SYNCTHING_ABIS", syncthingAbis)

    inputs.file("$projectDir/build-syncthing.py")
    inputs.dir("$projectDir/src/")
    inputs.property("ndkVersion", ndkVersionShared)
    inputs.property("effectiveNdkPath", effectiveNdkPath)
    inputs.property("effectiveNdkRevision", effectiveNdkRevision)
    inputs.property("syncthingAbis", syncthingAbis)
    inputs.property("extraLdflags", extraLdflags)
    outputs.dir("$projectDir/../app/src/main/jniLibs/")
    command = "-u ./build-syncthing.py"
}

/**
 * Use separate task instead of standard clean(), so these folders aren't deleted by `gradle clean`.
 */
tasks.register<Delete>("cleanNative") {
    delete("$projectDir/../app/src/main/jniLibs/")
    delete("gobuild")
}

import ru.vyarus.gradle.plugin.python.task.PythonTask

plugins {
    id("ru.vyarus.use-python") version "3.0.0"
}

tasks.register<PythonTask>("buildNative") {
    val ndkVersionShared = rootProject.extra.get("ndkVersionShared").toString()
    val syncthingAbis = (project.findProperty("syncthingAbis") as String?)
        ?: System.getenv("SYNCTHING_ABIS")
        ?: "arm64"
    val extraLdflags = System.getenv("EXTRA_LDFLAGS") ?: ""

    environment("NDK_VERSION", ndkVersionShared)
    environment("SYNCTHING_ABIS", syncthingAbis)

    inputs.file("$projectDir/build-syncthing.py")
    inputs.dir("$projectDir/src/")
    inputs.property("ndkVersion", ndkVersionShared)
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

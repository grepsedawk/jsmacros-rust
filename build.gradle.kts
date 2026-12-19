// SPDX-License-Identifier: MIT
plugins { java }

base { archivesName.set("jsmacros-rust") }
version = "0.2.1"
java.toolchain.languageVersion.set(JavaLanguageVersion.of(libs.versions.java.get().toInt()))
repositories { mavenCentral() }

dependencies {
    compileOnly(rootProject.sourceSets["core"].output)
    compileOnly(rootProject.sourceSets["client"].output)
    compileOnly(rootProject.sourceSets["client"].compileClasspath)
    testImplementation(rootProject.sourceSets["client"].compileClasspath)
    testRuntimeOnly(rootProject.sourceSets["client"].output)
    testRuntimeOnly(rootProject.sourceSets["core"].runtimeClasspath)
    testImplementation(libs.junit.api)
    testRuntimeOnly(libs.junit.engine)
    testRuntimeOnly(libs.junit.launcher)
}

sourceSets.test {
    java.srcDir(rootProject.file("extension/src/test/java/xyz/wagyourtail/jsmacros/test/stubs"))
}

val libraryClasses = files(listOf("core", "main", "client").map { rootProject.sourceSets[it].output.classesDirs })
val generator by sourceSets.creating {
    compileClasspath += libraryClasses
    runtimeClasspath += libraryClasses + rootProject.sourceSets["client"].compileClasspath + rootProject.sourceSets["core"].runtimeClasspath
}
val generatedRust = layout.buildDirectory.dir("generated/rust")
val generateRustApi by tasks.registering(JavaExec::class) {
    classpath = generator.runtimeClasspath
    mainClass.set("dev.jsmacros.rust.GenerateApi")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    args(generatedRust.get().file("sdk/src/api.rs").asFile.absolutePath)
    args(libraryClasses.files.map { it.absolutePath })
    outputs.dir(generatedRust)
}

tasks.processResources { from(generateRustApi) }
tasks.test { useJUnitPlatform() }
tasks.processResources { filesMatching("fabric.mod.json") { expand("version" to project.version) } }

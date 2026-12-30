plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Shared browser public-channel page (single source for Android and Windows).
tasks.processResources {
    from("../../web") {
        into("web")
    }
}

// Invite encryption derivation prefix comes from the repository root key file. An untracked
// InviteKey.local.txt (gitignored) overrides the committed example InviteKey.txt for official
// builds, so the official string never enters the repository.
val inviteKeyRootDir = rootProject.projectDir.resolve("../..").canonicalFile
val inviteKeyFile = File(inviteKeyRootDir, "InviteKey.local.txt").takeIf { it.isFile }
    ?: File(inviteKeyRootDir, "InviteKey.txt")
val generatedInviteKeyDir = layout.buildDirectory.dir("generated/source/inviteKey/kotlin")
val generateInviteKey by tasks.registering {
    inputs.file(inviteKeyFile)
    outputs.dir(generatedInviteKeyDir)
    doLast {
        val keyLine = inviteKeyFile.readText(Charsets.UTF_8).trim()
        check(keyLine.isNotEmpty() && '\n' !in keyLine && '\r' !in keyLine) {
            "InviteKey file must contain exactly one non-empty line: ${inviteKeyFile.path}"
        }
        check(keyLine.all { it.code in 0x20..0x7E } && '"' !in keyLine && '\\' !in keyLine) {
            "InviteKey must be printable ASCII without quotes or backslashes: ${inviteKeyFile.path}"
        }
        val pkgDir = generatedInviteKeyDir.get().asFile.resolve("com/fastlan/qingzhou/backend/transfer")
        pkgDir.mkdirs()
        File(pkgDir, "BuildInviteKey.kt").writeText(
            "package com.fastlan.qingzhou.backend.transfer\n\n" +
                "internal object BuildInviteKey {\n" +
                "    const val DERIVATION_PREFIX = \"$keyLine\"\n" +
                "}\n"
        )
    }
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(generatedInviteKeyDir)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(generateInviteKey)
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("io.ktor:ktor-server-core:3.3.3")
    implementation("io.ktor:ktor-server-cio:3.3.3")
    implementation("io.ktor:ktor-server-websockets:3.3.3")
    implementation("io.ktor:ktor-client-core:3.3.3")
    implementation("io.ktor:ktor-client-cio:3.3.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("io.ktor:ktor-client-websockets:3.3.3")
}

tasks.withType<Test>().configureEach {
    // 256 MiB is deliberately smaller than the large streamed payload used by the
    // streaming tests, so any accidental whole-body buffering fails the build.
    maxHeapSize = "256m"
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

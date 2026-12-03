import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    application
    alias(libs.plugins.kotlin.jvm)
}

val jvmVersion = libs.versions.jvm.get()

java {
    sourceCompatibility = JavaVersion.toVersion(jvmVersion)
    targetCompatibility = sourceCompatibility
}

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.fromTarget(jvmVersion))
}

application {
    applicationName = "kmp-pi"
    mainClass.set("pi.cli.MainKt")
}

dependencies {
    implementation(projects.piAgentCore)
    implementation(projects.piProviderHttp)
    implementation(projects.piRuntime)
    implementation(projects.piSession)
    implementation(projects.piTools)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.cio)
    runtimeOnly(libs.slf4j.nop)

    testImplementation(libs.kotlin.test)
}

tasks.test {
    val installedLibs = layout.buildDirectory.dir("install/${application.applicationName}/lib").get().asFile
    dependsOn(tasks.installDist)
    inputs.dir(installedLibs).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("pi.cli.installedLibs", installedLibs.absolutePath)
}

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "kmp-pi"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(":pi-ai", ":pi-agent-core", ":pi-provider-http", ":pi-tools", ":pi-cli", ":pi-session", ":pi-runtime", ":pi-resources")

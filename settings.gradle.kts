pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "kmp-pi"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(":pi-schema")
include(":pi-ai")
include(":pi-agent-core")
include(":pi-cli-backend")
include(":pi-mcp")
include(":pi-tui")
include(":pi-coding-agent")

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

rootProject.name = "pik"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(":pik-schema")
include(":pik-ai")
include(":pik-agent-core")
include(":pik-cli-backend")
include(":pik-mcp")
include(":pik-tui")
include(":pik-coding-agent")

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "media-player"

include(
    ":core:model",
    ":core:db",
    ":core:engine",
    ":core:library",
    ":core:playback",
    ":player:android",
    ":ui:design",
    ":ui:app",
    ":androidApp",
    ":desktopApp",
)

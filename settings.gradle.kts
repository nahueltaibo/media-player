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
    ":core:streaming",
    ":core:music",
    ":core:video",
    ":core:cast",
    ":core:jellyfin",
    ":core:app",
    ":player:android",
    ":player:ffmpeg",
    ":ui:design",
    ":ui:app",
    ":androidApp",
    ":desktopApp",
)

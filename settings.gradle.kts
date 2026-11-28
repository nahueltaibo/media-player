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
    ":core:plugin-api",
    ":runtime:js",
    ":search",
    ":library",
    ":storage",
    ":ui",
    ":player:android",
    ":androidApp",
    ":desktopApp",
)

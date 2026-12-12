pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "InstaTask"

include(
    ":app",
    ":core:model",
    ":core:database",
    ":core:ai",
    ":core:media",
    ":core:worker",
    ":feature:feed",
    ":feature:chat",
    ":feature:vault",
)

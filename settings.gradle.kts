pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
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

rootProject.name = "Sightline"

include(":app")
include(":core-ui")
include(":trace")
include(":camera")
include(":coach")
include(":pose")
include(":render")
include(":edit")
include(":library")
include(":feature-camera")
include(":feature-develop")
include(":feature-library")
include(":feature-onboarding")

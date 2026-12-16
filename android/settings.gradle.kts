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
        // A locally built iroh-ffi (see tools/build-iroh-android.sh) lands here.
        // Publishing the fork to mavenLocal makes it win over the Maven Central
        // release without touching any build file.
        mavenLocal {
            content { includeGroup("computer.iroh") }
        }
        // Or drop iroh-android-*.aar straight into app/libs/.
        flatDir { dirs("app/libs") }
    }
}

rootProject.name = "Domegle"
include(":app")

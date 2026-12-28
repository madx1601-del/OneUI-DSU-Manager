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
    versionCatalogs {
        create("libs") {
            from(files("Oneuix/gradle/libs.versions.toml"))
        }
    }
}
rootProject.name = "OneUIDsuManager"
include(":app")
include(":oneuix")
include(":oneuix-preference")
project(":oneuix").projectDir = file("Oneuix/oneuix")
project(":oneuix-preference").projectDir = file("Oneuix/oneuix-preference")

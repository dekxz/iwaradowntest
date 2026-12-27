pluginManagement {
    repositories {
        google()
        // Google's copy of Maven Central, tried first because CI runners often get HTTP 429 from Central
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Google's copy of Maven Central, tried first because CI runners often get HTTP 429 from Central
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}
rootProject.name = "IwaraDownloader"
include(":app")

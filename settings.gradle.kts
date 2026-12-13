// Зеркало Maven Central на Google Cloud Storage: GitHub-раннеры часто получают
// 429 Too Many Requests от repo.maven.apache.org. Оригинальный mavenCentral() оставлен как запасной.
val mavenCentralMirror = "https://maven-central.storage-download.googleapis.com/maven2/"

pluginManagement {
    repositories {
        google()
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven(url = mavenCentralMirror)
        mavenCentral()
    }
}

rootProject.name = "IPTVLauncher"
include(":app")

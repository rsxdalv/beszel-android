// Google's mirror of Maven Central is listed first: repo.maven.apache.org rate-limits (429)
// when reached through the build sandbox's egress proxy. Central stays as fallback.
val centralMirror = "https://maven-central.storage-download.googleapis.com/maven2/"
pluginManagement {
    repositories { google(); maven(url = "https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); maven(url = centralMirror); mavenCentral() }
}
rootProject.name = "beszel-android"
include(":core", ":app")

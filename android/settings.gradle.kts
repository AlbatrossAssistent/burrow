// The Albatross app for Android (see README "Android app"): the website in a window of its own, plus what a website can't do:
// noticing places, areas and kinds of places in the background, and changing phone settings. Built by .github/workflows/android.yml.
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "Albatross"
include(":app", ":gluco")

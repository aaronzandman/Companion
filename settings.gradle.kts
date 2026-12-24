pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "Companion"
include(":app")
include(":diag")
include(":mousepad")
include(":coder")
include(":vandash")
include(":relay")
include(":mpgbridge")
include(":linktest")

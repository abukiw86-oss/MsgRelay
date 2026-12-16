// Fallback mirrors keep CI builds resilient when one Maven Central hostname
// (repo.maven.apache.org) has a transient CDN failure. Same content, same
// coordinates - Gradle just tries the next repository in the list.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://repo1.maven.org/maven2") }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://repo1.maven.org/maven2") }
    }
}
rootProject.name = "message_on_telegram"
include(":app")

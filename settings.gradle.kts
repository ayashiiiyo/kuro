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
        // JitPack builds artifacts from GitHub repos on demand and is
        // the least-trusted repository here, so it may only ever serve
        // NewPipeExtractor. Without this filter, a compromised or
        // spoofed JitPack response could substitute any other
        // dependency's coordinates too (repository content filtering
        // is enforced by Gradle during resolution).
        maven {
            url = java.net.URI("https://jitpack.io")
            content { includeGroup("com.github.TeamNewPipe") }
        }
    }
}

rootProject.name = "kuro"
include(":app")
include(":baselineprofile")

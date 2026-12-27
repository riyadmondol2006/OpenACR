pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Only the wireless-debugging client comes from JitPack.
        maven("https://jitpack.io") { content { includeGroupByRegex("com\\.github\\.MuntashirAkon.*") } }
        // Only the offline speech engine, straight from its GitHub release.
        ivy("https://github.com/") {
            patternLayout { artifact("[organisation]/releases/download/v[revision]/[module]-[revision].[ext]") }
            metadataSources { artifact() }
            content { includeGroup("k2-fsa/sherpa-onnx") }
        }
    }
}
rootProject.name = "OpenACR"
include(":app")

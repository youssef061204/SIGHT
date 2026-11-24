pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "SIGHT"
include(":core", ":perception", ":app")
// Optional Meta DAT camera adapter (API 31+ at runtime). The isolated build in integrations/meta
// compiles the same sources; give this build its own output directory so the two never collide.
include(":meta")
project(":meta").projectDir = file("integrations/meta/adapter")
gradle.beforeProject {
    if (path == ":meta") layout.buildDirectory.set(rootProject.layout.projectDirectory.dir("build/meta-adapter"))
}

rootProject.name = "kotlin-payments-lib"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

include(":payments-core")
include(":payments-idempotency-postgres")
include(":payments-observability")
include(":payments-sample-service")

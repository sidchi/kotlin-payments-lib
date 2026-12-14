// Plugins are declared once here (not applied) so every module resolves the same versions.
plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.detekt) apply false
    // Applied at the root: it aggregates the library modules' API docs into one site.
    alias(libs.plugins.dokka)
}

dependencies {
    // The published modules only. The sample service and the examples are not part of the API.
    dokka(project(":payments-core"))
    dokka(project(":payments-idempotency-postgres"))
    dokka(project(":payments-observability"))
}

dokka {
    moduleName.set("kotlin-payments-lib")
}

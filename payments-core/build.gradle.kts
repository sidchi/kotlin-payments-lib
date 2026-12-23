import io.gitlab.arturbosch.detekt.Detekt
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.detekt)
    alias(libs.plugins.dokka)
    `java-library`
    // Shares the IdempotencyStore contract suite and sample data with store modules (e.g. Postgres).
    `java-test-fixtures`
}

description = "Core domain, retry and fallback primitives for resilient recurring payments."

java {
    // Library consumers may still be on Java 17; we build on 21 but emit 17 bytecode.
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    // Public library: every public declaration must state its visibility and type.
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    // Suspend APIs (SuspendPaymentGateway, SuspendRetryEngine) appear in public signatures, hence `api`.
    api(libs.kotlinx.coroutines.core)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotest.property)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(kotlin("reflect")) // sealed-hierarchy completeness checks
    testRuntimeOnly(libs.junit.platform.launcher)

    testFixturesImplementation(libs.kotest.runner.junit5)
    testFixturesImplementation(libs.kotest.assertions.core)
    testFixturesImplementation(libs.kotest.property)

    detektPlugins(libs.detekt.formatting)
}

dokka {
    moduleName.set("payments-core")
    dokkaSourceSets.configureEach {
        sourceLink {
            localDirectory.set(file("src/main/kotlin"))
            remoteUrl("https://github.com/sidchi/kotlin-payments-lib/blob/main/payments-core/src/main/kotlin")
            remoteLineSuffix.set("#L")
        }
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    parallel = true
}

// detekt runs on its own embedded Kotlin compiler; keep it on the version it was built with
// instead of letting the Kotlin Gradle plugin align it to the project's compiler.
configurations.matching { it.name == "detekt" || it.name == "detektPlugins" }.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin") {
            useVersion(libs.versions.detekt.kotlin.get())
        }
    }
}

tasks.withType<Detekt>().configureEach {
    jvmTarget = "17"
    reports {
        html.required.set(true)
        sarif.required.set(true)
        xml.required.set(false)
        txt.required.set(false)
        md.required.set(false)
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("payments.version", project.version.toString())
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Publishes this module to GitHub Packages (see gradle/publishing.gradle.kts).
apply(from = rootProject.file("gradle/publishing.gradle.kts"))

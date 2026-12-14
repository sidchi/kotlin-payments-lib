// Shared publishing setup for the library modules, applied with `apply(from = ...)` after the java-library plugin.
//
// Publishes to GitHub Packages. Credentials come from the environment (GITHUB_ACTOR / GITHUB_TOKEN), so nothing
// secret is ever in the repository, and `./gradlew publishToMavenLocal` works without any.

import org.gradle.api.component.AdhocComponentWithVariants
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

apply(plugin = "maven-publish")

// Test fixtures (the shared IdempotencyStore contract suite) are for this repository's own modules, not consumers.
(components["java"] as AdhocComponentWithVariants).let { javaComponent ->
    listOf("testFixturesApiElements", "testFixturesRuntimeElements").forEach { name ->
        configurations.findByName(name)?.let { configuration ->
            javaComponent.withVariantsFromConfiguration(configuration) { skip() }
        }
    }
}

configure<PublishingExtension> {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            pom {
                name.set(project.name)
                description.set(project.description)
                url.set("https://github.com/sidchi/kotlin-payments-lib")
                scm {
                    url.set("https://github.com/sidchi/kotlin-payments-lib")
                    connection.set("scm:git:https://github.com/sidchi/kotlin-payments-lib.git")
                }
                developers {
                    developer {
                        name.set("Siddharth Chitambar")
                        url.set("https://github.com/sidchi")
                    }
                }
            }
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/sidchi/kotlin-payments-lib")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
    }
}

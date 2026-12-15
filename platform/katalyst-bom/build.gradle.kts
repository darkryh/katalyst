import com.vanniktech.maven.publish.JavaPlatform

plugins {
    `java-platform`
    // Publish through vanniktech (same as every library module) so the BOM is actually uploaded to
    // Maven Central, signed. The previous plain `maven-publish` setup only ever reached mavenLocal —
    // alpha01 shipped without a BOM on Central, breaking any consumer that used platform(...).
    id("com.vanniktech.maven.publish")
    id("io.github.darkryh.katalyst.conventions.remote-signing") apply false
}

group = providers.gradleProperty("katalystGroup").get()
version = providers.gradleProperty("katalystVersion").get()

javaPlatform {
    allowDependencies()
}

// Modules that are NOT consumer library dependencies and therefore must never be a BOM constraint:
//  - katalyst-bom: the platform itself.
//  - Gradle plugins and their marker artifacts: build classpath dependencies.
// The filter is by NAME PREFIX, so any never-published module must stay outside the `katalyst-`
// namespace (today: `harness/memory-profile`) or be listed below — otherwise the BOM would ship a
// constraint pointing at an artifact that does not exist on Maven Central.
val nonLibraryModules = setOf(
    project.name,
    "katalyst-gradle-plugin",
    "katalyst-aot-gradle-plugin",
    "katalyst-aot",
)

dependencies {
    constraints {
        // Constraints supply defaults only for dependencies the consumer actually requests.
        listOf(
            libs.kotlinx.coroutines.core, libs.kotlinx.coroutines.test, libs.kotlinx.serialization.json,
            libs.ktor.server.core, libs.ktor.server.content.negotiation, libs.ktor.server.auth,
            libs.ktor.server.auth.jwt, libs.ktor.server.status.pages, libs.ktor.server.web.sockets,
            libs.ktor.server.call.id, libs.ktor.server.rate.limit, libs.ktor.serialization.kotlinx.json,
            libs.ktor.server.test.host, libs.ktor.server.netty, libs.ktor.server.cio,
            libs.ktor.server.jetty.jakarta, libs.ktor.server.config.yaml,
            libs.ktor.client.core, libs.ktor.client.cio, libs.ktor.client.websockets,
            libs.koin.core, libs.koin.core.jvm, libs.koin.ktor, libs.koin.test, libs.koin.test.junit5,
            libs.koin.logger.slf4j, libs.exposed.core, libs.exposed.dao, libs.exposed.jdbc,
            libs.exposed.r2dbc, libs.exposed.java.time, libs.exposed.migration.core,
            libs.exposed.migration.jdbc, libs.exposed.migration.r2dbc,
            libs.hikari, libs.postgresql, libs.mysql.connector, libs.mariadb.connector, libs.h2,
            libs.logback, libs.slf4j.api,
        ).forEach { api(it) }
        rootProject.subprojects
            .filter { it.name.startsWith("katalyst-") && it.name !in nonLibraryModules }
            .forEach { api(project(it.path)) }
    }
}

val moduleName = project.name

mavenPublishing {
    // java-platform has no main artifact; vanniktech needs to be told to publish the platform.
    configure(JavaPlatform())

    publishToMavenCentral(automaticRelease = true)
    signAllPublications()
    project.pluginManager.apply("io.github.darkryh.katalyst.conventions.remote-signing")

    coordinates(
        groupId = group.toString(),
        artifactId = moduleName,
        version = version.toString(),
    )

    pom {
        name.set("Katalyst - $moduleName")
        description.set("Katalyst bill of materials: aligned versions for all katalyst-* modules")
        url.set("https://github.com/darkryh/katalyst")

        licenses {
            license {
                name.set("Apache License 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }

        scm {
            url.set("https://github.com/darkryh/katalyst")
            connection.set("scm:git:git://github.com/darkryh/katalyst.git")
            developerConnection.set("scm:git:ssh://github.com/darkryh/katalyst.git")
        }

        developers {
            developer {
                id.set("Darkryh")
                name.set("Xavier Alexander Torres Calderón")
                email.set("alex_torres-xc@hotmail.com")
            }
        }
    }
}

plugins {
    id("io.github.darkryh.katalyst")
    id("org.graalvm.buildtools.native")
}

group = "com.example"
application { mainClass = "com.example.libraries.MainKt" }

dependencies {
    implementation(platform("io.github.darkryh.katalyst:katalyst-bom:1.0.0-beta10"))
    implementation("io.github.darkryh.katalyst:katalyst-starter-web")
    implementation("io.github.darkryh.katalyst:katalyst-starter-engine-cio")
    implementation(project(":tools"))
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.22.4")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("org.yaml:snakeyaml:2.7")
    implementation("org.thymeleaf:thymeleaf:3.1.7.RELEASE")
    implementation("com.maxmind.geoip2:geoip2:5.2.0")
    implementation("com.github.ben-manes.caffeine:caffeine:3.2.4")
    implementation("com.ibm.icu:icu4j:78.3")
    implementation("com.rabbitmq:amqp-client:5.37.1")
    // Cloud Messaging only. Firestore and Storage bring a Netty version and setup of their own.
    implementation("com.google.firebase:firebase-admin:9.11.0") {
        exclude(group = "io.netty", module = "netty-codec-http")
        exclude(group = "com.google.cloud", module = "google-cloud-storage")
        exclude(group = "com.google.cloud", module = "google-cloud-firestore")
    }
    implementation("com.google.http-client:google-http-client-jackson2:2.2.0")
    implementation("com.google.http-client:google-http-client-apache-v2:2.2.0")
    implementation("com.google.oauth-client:google-oauth-client:1.39.0")
    implementation("io.grpc:grpc-api:1.83.0")
    implementation("io.grpc:grpc-context:1.83.0")
}

katalyst {
    scanPackages = listOf("com.example.libraries")
    native {
        reflection {
            // Koog
            callable(
                functionsAnnotatedWith(
                    "ai.koog.agents.core.tools.annotations.Tool",
                    on = subtypesOf("ai.koog.agents.core.tools.reflect.ToolSet"),
                ),
            )
            // Jackson, Thymeleaf and SnakeYAML
            models(classes("com.example.libraries.Change", "com.example.libraries.Page", "com.example.libraries.Settings"))
            // Gson
            models(classes("com.example.libraries.Route", "com.example.libraries.Board")) { fields() }
            // MaxMind
            models(classes("com.maxmind.geoip2.model.CityResponse", "com.maxmind.db.Metadata"))
            // Caffeine picks generated cache and entry classes from the builder's options
            val caffeine = packages("com.github.benmanes.caffeine.cache")
            fields(
                fieldsNamed(
                    "FACTORY", "maximum", "weightedSize",
                    "expiresAfterAccessNanos", "expiresAfterWriteNanos", "refreshAfterWriteNanos",
                    on = caffeine,
                ),
            )
            constructors(subtypesOf("com.github.benmanes.caffeine.cache.NodeFactory"))
            // Firebase
            fields(fieldsAnnotatedWith("com.google.api.client.util.Key"))
            constructors(packages("com.google.firebase.internal", "com.google.firebase.messaging.internal"))
        }
    }
}

graalvmNative {
    binaries.named("main") {
        resources.autodetect()
        buildArgs.addAll("-Ob", "--enable-url-protocols=https")
    }
}

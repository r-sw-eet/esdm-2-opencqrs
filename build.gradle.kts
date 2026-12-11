plugins {
    java
    application
}

group = "io.github.rsweet"
version = "0.3.1"

repositories {
    mavenCentral()
    // The OpenCQRS build with the EventStoreClient seam, which the PostgreSQL target needs, is published locally only.
    mavenLocal {
        content { includeVersionByRegex("com\\.opencqrs", ".*", ".*-esdm-proto") }
    }
}

// What a generated app runs on, per target: the live tests compile and start the app with it.
val appEventSourcingDb: Configuration by configurations.creating
val appPostgres: Configuration by configurations.creating
// What the tests that come with a generated app need besides.
val appEventSourcingDbTests: Configuration by configurations.creating { extendsFrom(appEventSourcingDb) }
val appPostgresTests: Configuration by configurations.creating { extendsFrom(appPostgres) }

dependencies {
    implementation("info.picocli:picocli:4.7.7")
    implementation("org.yaml:snakeyaml:2.6")

    testImplementation(platform("org.junit:junit-bom:6.1.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("org.postgresql:postgresql:42.7.8")
    testImplementation("org.mongodb:mongodb-driver-sync:5.8.0")
    // The emitted runtime parses JSON with Jackson 3, as the generated apps do.
    testImplementation("tools.jackson.core:jackson-databind:3.1.4")
    // The emitted process managers run on the real MongoTemplate against a real Mongo.
    testImplementation("org.springframework.data:spring-data-mongodb:5.1.0")
    // The emitted health route and error mapping run on the real Spring MVC stack, as in the generated apps.
    testImplementation("org.springframework:spring-webmvc:7.0.8")
    testImplementation("org.springframework:spring-test:7.0.8")
    testImplementation("jakarta.servlet:jakarta.servlet-api:6.1.0")
    // The emitted telemetry, read back through the SDK's in-memory exporters.
    testImplementation(platform("io.opentelemetry:opentelemetry-bom:1.62.0"))
    testImplementation("io.opentelemetry:opentelemetry-sdk")
    testImplementation("io.opentelemetry:opentelemetry-sdk-testing")
    testImplementation("io.opentelemetry:opentelemetry-exporter-otlp")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    for (app in listOf(appEventSourcingDb, appPostgres)) {
        app(platform("org.springframework.boot:spring-boot-dependencies:4.1.0"))
        app("org.springframework.boot:spring-boot-starter-web")
        app("org.springframework.boot:spring-boot-starter-data-mongodb")
        app("io.opentelemetry:opentelemetry-sdk")
        app("io.opentelemetry:opentelemetry-exporter-otlp") {
            exclude(module = "opentelemetry-exporter-sender-okhttp")
        }
        app("io.opentelemetry:opentelemetry-exporter-sender-jdk")
        // For the drivers that run inside an app: spans and metrics in memory.
        app("io.opentelemetry:opentelemetry-sdk-testing")
    }
    appEventSourcingDb("com.opencqrs:framework-spring-boot-starter:2.0.0")
    appPostgres("com.opencqrs:framework-spring-boot-starter:2.0.0-esdm-proto") {
        exclude(module = "esdb-client-spring-boot-starter")
    }
    appPostgres("org.postgresql:postgresql")
    for ((app, version) in listOf(appEventSourcingDbTests to "2.0.0", appPostgresTests to "2.0.0-esdm-proto")) {
        app("com.opencqrs:framework-test:$version")
        app("org.springframework.boot:spring-boot-starter-test")
        app("org.junit.platform:junit-platform-console")
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

application {
    mainClass = "io.github.rsweet.esdm2opencqrs.Main"
}

// The generator reads its own version from this one place (Main's --version, modules.json generatorVersion).
tasks.processResources {
    val generatorVersion = project.version.toString()
    inputs.property("version", generatorVersion)
    filesMatching("**/generator.properties") {
        expand("version" to generatorVersion)
    }
    // The generator judges a model by the code the app judges its values by, so this file is a class of both.
    from("src/main/java/io/github/rsweet/esdm2opencqrs/support/Values.java") {
        into("runtime")
        rename { "Values.java.tmpl" }
        filter { line: String -> line.replace("package io.github.rsweet.esdm2opencqrs.support;", "package {{pkg}}.support;") }
    }
}

// `-Pfull` also runs the tests tagged "full": the large products, the random seeds and the long waits.
tasks.test {
    useJUnitPlatform {
        if (!project.hasProperty("full")) {
            excludeTags("full")
        }
    }
    maxHeapSize = "2g"
    // Every question to a generated app loads it in a class loader of its own, and the class space of one JVM is limited.
    setForkEvery(8)
    // The emitted runtime refuses to start without a role; in-process tests run as the debug role.
    environment("APP_ROLE", "all")
    // A test that sets no receiver of its own calls a closed port, never a real provider.
    listOf("POSTBOX_BASE_URL", "MAILER_BASE_URL", "PSP_BASE_URL").forEach { environment(it, "http://127.0.0.1:1") }
    systemProperty("esdm2opencqrs.buildVersion", project.version.toString())
    val appPaths = mapOf("esdm2opencqrs.app.eventsourcingdb" to appEventSourcingDb, "esdm2opencqrs.app.postgres" to appPostgres,
        "esdm2opencqrs.app.eventsourcingdb.tests" to appEventSourcingDbTests, "esdm2opencqrs.app.postgres.tests" to appPostgresTests)
    inputs.files(appEventSourcingDbTests, appPostgresTests)
    doFirst {
        appPaths.forEach { (name, files) -> systemProperty(name, files.asPath) }
    }
    testLogging {
        events("passed", "skipped", "failed")
    }
}

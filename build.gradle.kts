plugins {
    java
    application
}

group = "io.github.rsweet"
version = "0.3.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("info.picocli:picocli:4.7.7")
    implementation("org.yaml:snakeyaml:2.6")

    testImplementation(platform("org.junit:junit-bom:6.1.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("org.postgresql:postgresql:42.7.8")
    testImplementation("com.zaxxer:HikariCP:7.0.2")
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
}

tasks.test {
    useJUnitPlatform()
    // The emitted runtime refuses to start without a role; in-process tests run as the debug role.
    environment("APP_ROLE", "all")
    systemProperty("esdm2opencqrs.buildVersion", project.version.toString())
    testLogging {
        events("passed", "skipped", "failed")
    }
}

package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.util.List;

/**
 * The stack-fixed part of an emitted app: build files, container definition and the framework
 * plumbing that does not vary with the model (marshaller, roles, CORS, error mapping).
 */
final class Bootstrap {

    static final String OPENCQRS_VERSION = "2.0.0";
    static final String SPRING_BOOT_VERSION = "4.1.0";
    static final String APP_VERSION = "0.1.0";

    /** The local stack's store token; EventSourcingDB takes none under 32 characters once its data is kept. */
    static final String ESDB_TOKEN = "dev-insecure-token-do-not-use-in-production";

    private Bootstrap() {}

    static String pom(String appName) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>

                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>{{boot}}</version>
                        <relativePath/>
                    </parent>

                    <groupId>app</groupId>
                    <artifactId>{{app}}</artifactId>
                    <version>{{version}}</version>
                    <name>{{app}}</name>
                    <description>Generated from an ESDM model - Spring Boot + OpenCQRS on EventSourcingDB</description>

                    <properties>
                        <java.version>21</java.version>
                        <opencqrs.version>{{opencqrs}}</opencqrs.version>
                    </properties>

                    <dependencies>
                        <dependency>
                            <groupId>com.opencqrs</groupId>
                            <artifactId>framework-spring-boot-starter</artifactId>
                            <version>${opencqrs.version}</version>
                        </dependency>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-web</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-data-mongodb</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.opentelemetry</groupId>
                            <artifactId>opentelemetry-sdk</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.opentelemetry</groupId>
                            <artifactId>opentelemetry-exporter-otlp</artifactId>
                            <exclusions>
                                <exclusion>
                                    <groupId>io.opentelemetry</groupId>
                                    <artifactId>opentelemetry-exporter-sender-okhttp</artifactId>
                                </exclusion>
                            </exclusions>
                        </dependency>
                        <dependency>
                            <groupId>io.opentelemetry</groupId>
                            <artifactId>opentelemetry-exporter-sender-jdk</artifactId>
                        </dependency>

                        <dependency>
                            <groupId>com.opencqrs</groupId>
                            <artifactId>framework-test</artifactId>
                            <version>${opencqrs.version}</version>
                            <scope>test</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-test</artifactId>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>

                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.springframework.boot</groupId>
                                <artifactId>spring-boot-maven-plugin</artifactId>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """
                .replace("{{app}}", appName)
                .replace("{{boot}}", SPRING_BOOT_VERSION)
                .replace("{{opencqrs}}", OPENCQRS_VERSION)
                .replace("{{version}}", APP_VERSION);
    }

    static String dockerfile(String appName) {
        return """
                FROM maven:3.9-eclipse-temurin-21 AS build
                WORKDIR /build
                COPY pom.xml .
                RUN mvn -B -q dependency:go-offline
                COPY src ./src
                RUN mvn -B -q package -DskipTests

                FROM eclipse-temurin:21-jre
                WORKDIR /app
                COPY --from=build /build/target/{{app}}-{{version}}.jar app.jar
                # The repair CLI of the worker role: ops status [--alive], retry, skip, retry-instance, skip-instance.
                COPY ops /usr/local/bin/ops
                RUN chmod 0755 /usr/local/bin/ops
                EXPOSE 8080
                ENTRYPOINT ["java", "-jar", "/app/app.jar"]
                """
                .replace("{{app}}", appName)
                .replace("{{version}}", APP_VERSION);
    }

    /** The ops command in the image; the liveness check needs no JVM, the repairs run in the app's jar. */
    static String opsScript() {
        return """
                #!/bin/sh
                if [ "$1" = "status" ] && [ "$2" = "--alive" ]; then
                  if ! beat=$(stat -c %Y "${OPS_HEARTBEAT:-/tmp/esdm-worker.alive}" 2>/dev/null); then
                    echo '{"alive":false,"beat":null}'
                    exit 1
                  fi
                  at=$(date -u -d "@$beat" +%Y-%m-%dT%H:%M:%SZ)
                  if [ $(( $(date +%s) - beat )) -lt 30 ]; then
                    echo '{"alive":true,"beat":"'"$at"'"}'
                    exit 0
                  fi
                  echo '{"alive":false,"beat":"'"$at"'"}'
                  exit 1
                fi
                exec java -jar /app/app.jar ops "$@"
                """;
    }

    static String compose() {
        return """
                # Generated stack: eventstore (EventSourcingDB), readstore (MongoDB read models),
                # api (HTTP: commands, queries, health) and worker (subscriptions), one image in two roles.
                {{deploy}}
                services:
                  eventstore:
                    image: thenativeweb/eventsourcingdb:1.3.0
                    command:
                      - run
                      - --api-token=${ESDB_API_TOKEN:-}
                      - --data-directory=/var/lib/esdb
                      - --http-enabled
                      - --https-enabled=false
                    # kept across a restart of this container: a cursor is never ahead of the store it points into
                    volumes:
                      - esdb-data:/var/lib/esdb
                    restart: unless-stopped
                    healthcheck:
                      test: ["CMD", "eventsourcingdb", "diagnostics", "--url", "http://localhost:3000", "--api-token", "${ESDB_API_TOKEN:-}"]
                      # every second while it starts, every 30 s once it answers (Docker Engine 25 or later)
                      interval: 30s
                      timeout: 5s
                      retries: 3
                      start_period: 120s
                      start_interval: 1s
                    # compose starts nothing without this variable; ${NAME:?} would stop the local stack too
                    secrets: [eventstore]

                """
                .replace("{{deploy}}", deployNote("ESDB_API_TOKEN"))
                + readStoreService()
                + appServices("eventstore", List.of(
                        "ESDB_URL: \"http://eventstore:3000\"",
                        "ESDB_API_TOKEN: \"${ESDB_API_TOKEN:-}\""))
                + """
                volumes:
                  esdb-data:
                  mongo-data:

                """
                + secrets("ESDB_API_TOKEN");
    }

    static String deployNote(String secret) {
        return """
                #
                # To deploy: `docker compose -f compose.yaml up -d` with {{secret}} in the environment or in a file .env.
                # It publishes the api only. The readstore has no login: whoever is in this compose network can read and write it."""
                .replace("{{secret}}", secret);
    }

    static String secrets(String name) {
        return "secrets:\n  eventstore:\n    environment: " + name + "\n";
    }

    /** What local work adds to the compose file: a known secret, the ports of the stores and the domain console. */
    static String composeOverride() {
        return composeOverride("""
                    command:
                      - run
                      - --api-token={{token}}
                      - --data-directory=/var/lib/esdb
                      - --http-enabled
                      - --https-enabled=false
                      - --with-ui
                    healthcheck:
                      test: ["CMD", "eventsourcingdb", "diagnostics", "--url", "http://localhost:3000", "--api-token", "{{token}}"]
                    ports:
                      - "127.0.0.1:3000:3000"
                """.replace("{{token}}", ESDB_TOKEN), "ESDB_API_TOKEN: " + ESDB_TOKEN);
    }

    static String composeOverride(String eventStore, String secret) {
        return """
                # Local work only: `docker compose up` reads this file by itself, `docker compose -f compose.yaml up` does not.
                # It has a known secret for the event store, opens both stores to this machine and switches the domain console
                # on (/_dev/* and CORS, proposal 1003); never deploy it. `!reset` needs Docker Compose 2.24 or later.
                services:
                  eventstore:
                    secrets: !reset []
                {{eventStore}}
                  readstore:
                    ports:
                      - "127.0.0.1:27018:27017"

                  # point the esdm-vue-reader viewer at http://localhost:8080 for commands, read models and events
                  api:
                    environment:
                      {{secret}}
                      DEV_CONSOLE: "true"
                    ports: !override
                      - "127.0.0.1:8080:8080"

                  worker:
                    environment:
                      {{secret}}
                """
                .replace("{{eventStore}}\n", eventStore + "\n").replace("{{secret}}", secret);
    }

    static String readStoreService() {
        return """
                  readstore:
                    image: mongo:7
                    volumes:
                      - mongo-data:/data/db
                    restart: unless-stopped
                    healthcheck:
                      test: ["CMD", "mongosh", "--quiet", "--eval", "db.adminCommand('ping').ok"]
                      # every second while it starts, every 30 s once it answers (Docker Engine 25 or later)
                      interval: 30s
                      timeout: 5s
                      retries: 3
                      start_period: 120s
                      start_interval: 1s

                """;
    }

    /** The api and the worker: one image, its role from APP_ROLE, nothing shared between them but the stores. */
    static String appServices(String eventStore, List<String> storeEnvironment) {
        StringBuilder out = new StringBuilder();
        for (String role : List.of("api", "worker")) {
            out.append("  ").append(role).append(":\n");
            out.append("    build: .\n");
            // One image for both roles: built once, tagged once, so api and worker never run different code.
            out.append("    image: ${COMPOSE_PROJECT_NAME:-{{app}}}-app\n");
            // Every app container gets the same share, so the api cannot starve the worker on a busy host.
            out.append("    cpus: \"2\"\n");
            out.append("    mem_limit: 1g\n");
            out.append("    environment:\n");
            out.append("      APP_ROLE: ").append(role).append("\n");
            if (role.equals("api")) {
                out.append("      HTTP_PORT: \"8080\"\n");
            }
            out.append("      MONGO_DB: app\n");
            out.append("      MONGO_URL: \"mongodb://readstore:27017\"\n");
            storeEnvironment.forEach(line -> out.append("      ").append(line).append("\n"));
            out.append("    # both probe their stores at boot and exit on a configuration error\n");
            out.append("    depends_on:\n");
            out.append("      ").append(eventStore).append(":\n");
            out.append("        condition: service_healthy\n");
            out.append("      readstore:\n");
            out.append("        condition: service_healthy\n");
            out.append("    restart: unless-stopped\n");
            // A process whose store is silent needs longer than the 10 s of Docker to close.
            out.append("    stop_grace_period: 15s\n");
            out.append("    healthcheck:\n");
            if (role.equals("api")) {
                out.append("      test: [\"CMD\", \"curl\", \"-fsS\", \"-o\", \"/dev/null\", \"http://127.0.0.1:8080/health\"]\n");
            } else {
                out.append("      # alive while its feeds run, halted subscriptions included; ops status tells halts apart\n");
                out.append("      test: [\"CMD\", \"ops\", \"status\", \"--alive\"]\n");
            }
            out.append("      interval: 30s\n");
            out.append("      timeout: 5s\n");
            out.append("      retries: 3\n");
            out.append("      start_period: 120s\n");
            out.append("      start_interval: 1s\n");
            if (role.equals("api")) {
                out.append("    ports:\n");
                out.append("      - \"8080:8080\"\n");
            }
            out.append("\n");
        }
        return out.toString();
    }

    static String dockerignore() {
        return """
                target/
                .env
                *.iml
                .idea/
                """;
    }

    static String envExample() {
        return """
                # api (HTTP), worker (subscriptions) or all (both, for local debugging)
                APP_ROLE=all
                HTTP_PORT=8080
                # The domain console of proposal 1003 (/_dev/* and CORS); leave it out in production.
                DEV_CONSOLE=true

                MONGO_DB=app
                MONGO_URL=mongodb://readstore:27017

                ESDB_URL=http://eventstore:3000
                ESDB_API_TOKEN={{token}}
                """
                .replace("{{token}}", ESDB_TOKEN);
    }

    static String applicationProperties(String appName) {
        return """
                spring.application.name={{app}}

                server.port=${HTTP_PORT:8080}
                # A stop answers the requests it has before the stores are closed (support/Stop).
                server.shutdown=graceful
                # A body above the limit is read to its end, so that its sender sees the answer.
                server.tomcat.max-swallow-size=64MB

                # A reaction's command carries what caused it into its own events (support/Write reads it back).
                opencqrs.metadata.propagation.keys=causation

                esdb.server.uri=${ESDB_URL:http://localhost:3000}
                esdb.server.api-token=${ESDB_API_TOKEN:}

                # Spring Boot 4 moved these off spring.data.mongodb.* (deprecated at error level).
                spring.mongodb.uri=${MONGO_URL:mongodb://localhost:27017}
                spring.mongodb.database=${MONGO_DB:app}
                """
                .replace("{{app}}", appName);
    }

    static String storeConfiguration(String basePackage) {
        return """
                package {{pkg}}.config;

                import {{pkg}}.support.Store;
                import com.opencqrs.esdb.client.Marshaller;
                import java.net.URI;
                import java.net.http.HttpClient;
                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import tools.jackson.databind.ObjectMapper;

                /** The event store port the subscriptions, the boundaries and the health route read through. */
                @Configuration
                public class StoreConfiguration {

                    @Bean
                    public Store store(@Value("${esdb.server.uri}") String uri, @Value("${esdb.server.api-token}") String token,
                            ObjectMapper objectMapper) {
                        return new Store(URI.create(uri), token, objectMapper);
                    }

                    /** The framework's command client calls the store through the same bounded HTTP client, on the v2 API. */
                    @Bean
                    public HttpClient.Builder esdbHttpClientBuilder() {
                        return Store.httpClient();
                    }

                    @Bean
                    public Marshaller esdbMarshaller(ObjectMapper objectMapper) {
                        return new Store.FrameworkMarshaller(objectMapper);
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    /** How to run the app for others: what to set, what it expects around it, and how to restore it. */
    static String deployReadme(String secret, String form, String upgrade) {
        return """
                ## Deploy

                `docker compose up` is for local work: it also reads `compose.override.yaml`, which has a known `{{secret}}`,
                opens the ports of both stores on 127.0.0.1 and switches the domain console on. To deploy, name the one file:

                ```sh
                export {{secret}}=...   # {{form}}; or a line in the file .env
                docker compose -f compose.yaml up -d --build
                ```

                - Without `{{secret}}` compose refuses to start. The `.env` you copied from `.env.example` is for local work, do
                  not deploy it.
                - Only the api has a port (8080). Put a proxy with TLS and a login in front of it: the app has neither.
                - MongoDB has no login. It can be reached from the containers of this compose network only, so put nothing else
                  in there.
                - An outbound call whose key is not set is not sent: its handler stops and names the variable (`ops status`).
                - On `docker compose stop` the api answers the requests it has before it ends, for up to 8 s, and the worker
                  finishes the events it has and saves how far it is.
                - Run one worker. With several every event still has its effect once, but an outbound call may go out once per
                  worker, with the same `Idempotency-Key`.
                - Restore both stores from the same moment, or a read store that is older than the event store, never a newer
                  one: the worker then ends with exit 78, since it would pass over new events it takes for read.
                - If only the newer read store is left, for example after a failover that lost the last events: stop api and
                  worker, empty the read store, start again. Projections are built again from the first event. Policies, process
                  managers and outbound handlers begin at the newest event, as on a first start: nothing is sent twice, but
                  events they had not handled are passed over, and the instances of the process managers with their timers are
                  gone.
                - `GET /health` answers 200 also when something is wrong: read `status`. `worker` is `DEGRADED` when no worker
                  has been heard of for 60 s. `GET /health/ready` answers 200 once the app takes traffic, and 503 before.
                - The health routes are for the operator: they name subscriptions, events and the error they stand at. A public
                  proxy passes on only `/health/ready`.
                {{upgrade}}
                ## Domain console

                With `DEV_CONSOLE=true` the app serves the domain console contract (proposal 1003) under `/_dev`, with CORS.
                `compose.override.yaml` and `.env.example` set it for local work. Without it `/_dev/*` answers 404 and no CORS
                header is sent.

                """
                .replace("{{secret}}", secret).replace("{{form}}", form).replace("{{upgrade}}", upgrade);
    }

    static String readme(String appName, String domain) {
        return readme(appName, domain, deployReadme("ESDB_API_TOKEN", "at least 32 characters, no spaces", """
                - The app speaks the v2 API of EventSourcingDB, so the store is 1.3.0 or newer, and a proxy in front of the store lets
                  the HTTP method `QUERY` through.
                """));
    }

    static String readme(String appName, String domain, String deploy) {
        return """
                # {{app}}

                Generated from the `{{domain}}` ESDM model by **esdm-2-opencqrs**. Do not hand-edit:
                change the model and regenerate.

                Spring Boot + [OpenCQRS](https://docs.opencqrs.com/) on
                [EventSourcingDB](https://www.eventsourcingdb.io/), with MongoDB read models.

                ## Run

                ```sh
                docker compose up --build
                ```

                The API listens on `http://localhost:8080`.

                {{deploy}}## Surface

                | Route                       | Purpose                                   |
                |-----------------------------|-------------------------------------------|
                | `POST /<context>/<command>` | fire a command                            |
                | `GET  /<context>/<query>`   | read a read model                         |
                | `GET  /_dev/catalog`        | the model catalog (1003 console contract) |
                | `GET  /_dev/bpmn`           | the authoring diagram                     |
                | `GET  /_dev/events`         | the newest 50 raw events                  |

                Events are written as `<domain>.<aggregate>.<event>` on subject `/<aggregate>/<id>`,
                with `data = { payload, nimbusMeta }` - the envelope shared with the sibling
                generators, so all of them can run against one store.

                ## Tests

                ```sh
                mvn test
                ```

                The emitted tests are the model's given-when-then scenarios, run against OpenCQRS'
                `CommandHandlingTestFixture` - no database required.
                """
                .replace("{{deploy}}", deploy)
                .replace("{{app}}", appName)
                .replace("{{domain}}", domain);
    }

    static String application(String basePackage, String appName) {
        return """
                package {{pkg}};

                import {{pkg}}.support.Ops;
                import {{pkg}}.support.Roles;
                import {{pkg}}.support.Failure;
                import {{pkg}}.support.Stop;
                import {{pkg}}.support.Telemetry;
                import {{pkg}}.support.Worker;
                import java.util.Map;
                import org.springframework.boot.SpringApplication;
                import org.springframework.boot.WebApplicationType;
                import org.springframework.boot.autoconfigure.SpringBootApplication;

                /** One image, two roles (APP_ROLE): the api serves HTTP, the worker runs the subscriptions; {@code ops} repairs. */
                @SpringBootApplication
                public class Application {

                    public static void main(String[] args) {
                        if (args.length > 0 && args[0].equals("ops")) {
                            Ops.main(java.util.Arrays.copyOfRange(args, 1, args.length));
                            return;
                        }
                        Roles.atBoot();
                        Telemetry.start({{appName}});
                        SpringApplication application = new SpringApplication(Application.class);
                        if (!Roles.serves()) {
                            application.setWebApplicationType(WebApplicationType.NONE);
                        }
                        application.setRegisterShutdownHook(false);
                        // Requests get 8 s; the feeds of a worker keep that time themselves and save their cursors after it.
                        application.setDefaultProperties(Map.of("spring.lifecycle.timeout-per-shutdown-phase", Roles.serves() ? "8s" : "11s"));
                        Stop stop = Stop.onSignal();
                        try {
                            stop.serves(application.run(args));
                        } catch (RuntimeException | Error failed) {
                            // Any bean that met a refused configuration at boot ends the process the same way.
                            Stop.exit(failed instanceof RuntimeException && Failure.misconfigured(failed) ? Worker.EXIT_CONFIG : 1);
                        }
                    }
                }
                """
                .replace("{{pkg}}", basePackage).replace("{{appName}}", Q.string(appName));
    }

    static String marshaller(String basePackage) {
        return """
                package {{pkg}}.config;

                import {{pkg}}.support.EventSchemas;
                import {{pkg}}.support.Numbers;
                import {{pkg}}.support.Write;
                import com.opencqrs.framework.CqrsFrameworkException;
                import com.opencqrs.framework.serialization.EventData;
                import com.opencqrs.framework.serialization.EventDataMarshaller;
                import com.opencqrs.framework.types.EventTypeResolver;
                import java.util.Map;
                import tools.jackson.core.JacksonException;
                import tools.jackson.databind.ObjectMapper;

                /**
                 * Writes the ESDM family event envelope: {@code data = { payload, nimbusMeta }}. OpenCQRS' own
                 * marshaller names the meta key {@code metadata}; the sibling generators all write
                 * {@code nimbusMeta}, and store interchange depends on that key matching.
                 */
                public class NimbusEventDataMarshaller implements EventDataMarshaller {

                    private final ObjectMapper objectMapper;
                    private final ObjectMapper stated;
                    private final EventTypeResolver types;

                    public NimbusEventDataMarshaller(ObjectMapper objectMapper, EventTypeResolver types) {
                        this.objectMapper = objectMapper;
                        // An optional field that is not stated stays out of the event; a stated null is a node of its own.
                        this.stated = objectMapper.rebuild().changeDefaultPropertyInclusion(
                                all -> all.withValueInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)).build();
                        this.types = types;
                    }

                    @Override
                    public <E> Map<String, ?> serialize(EventData<E> data) {
                        try {
                            Object payload = Numbers.plain(stated.convertValue(data.payload(), Map.class));
                            // No writer may store an event its own readers would refuse to decode.
                            EventSchemas.check(types.getEventType(data.payload().getClass()), payload);
                            Map<?, ?> metaData = objectMapper.convertValue(data.metaData(), Map.class);
                            return Map.of("payload", payload, Write.META, metaData);
                        } catch (JacksonException e) {
                            throw new CqrsFrameworkException.NonTransientException("failed to serialize: " + data, e);
                        }
                    }

                    @Override
                    public <E> EventData<E> deserialize(Map<String, ?> json, Class<E> clazz) {
                        try {
                            NimbusData<E> deserialized = objectMapper.convertValue(
                                    json, objectMapper.getTypeFactory().constructParametricType(NimbusData.class, clazz));
                            return new EventData<>(
                                    deserialized.nimbusMeta() == null ? Map.of() : deserialized.nimbusMeta(),
                                    deserialized.payload());
                        } catch (JacksonException e) {
                            throw new CqrsFrameworkException.NonTransientException("failed to deserialize: " + json, e);
                        }
                    }

                    record NimbusData<E>(Map<String, ?> nimbusMeta, E payload) {}
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String webConfiguration(String basePackage) {
        return """
                package {{pkg}}.config;

                import {{pkg}}.dev.DevConsole;
                import org.springframework.context.annotation.Conditional;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.web.servlet.config.annotation.CorsRegistry;
                import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

                /** Permissive CORS so a domain console served from another origin can drive this app, only where it is switched on. */
                @Configuration
                @Conditional(DevConsole.class)
                public class WebConfiguration implements WebMvcConfigurer {

                    @Override
                    public void addCorsMappings(CorsRegistry registry) {
                        registry.addMapping("/**")
                                .allowedOrigins("*")
                                .allowedMethods("GET", "POST", "OPTIONS")
                                .allowedHeaders("*");
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String readStoreConfiguration(String basePackage) {
        return """
                package {{pkg}}.config;

                import org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;

                /**
                 * The read store's connection pool. Every wait is bounded, so a socket killed
                 * mid-call surfaces as a transient failure within seconds instead of parking its
                 * caller for the driver's two-minute pool wait (the r4 kill-window stall).
                 */
                @Configuration
                public class ReadStoreConfiguration {

                    public static final int MONGO_POOL = 100;
                    /** How long a call looks for a server; the default of the driver is 30 s. */
                    public static final long READ_STORE_DEADLINE_MS = 5_000;

                    @Bean
                    public MongoClientSettingsBuilderCustomizer readStorePool() {
                        return settings -> bounded(settings);
                    }

                    public static com.mongodb.MongoClientSettings.Builder bounded(com.mongodb.MongoClientSettings.Builder settings) {
                        return settings
                                .applyToClusterSettings(cluster -> cluster
                                        .serverSelectionTimeout(READ_STORE_DEADLINE_MS, java.util.concurrent.TimeUnit.MILLISECONDS))
                                .applyToConnectionPoolSettings(pool -> pool
                                        .maxSize(MONGO_POOL)
                                        .minSize(10)
                                        .maxConnecting(50)
                                        .maxWaitTime(5, java.util.concurrent.TimeUnit.SECONDS)
                                        .maxConnectionLifeTime(30, java.util.concurrent.TimeUnit.SECONDS)
                                        .maintenanceFrequency(1, java.util.concurrent.TimeUnit.SECONDS))
                                .applyToSocketSettings(sockets -> sockets
                                        .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                                        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS));
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String apiError(String basePackage) {
        return """
                package {{pkg}}.support;

                import java.util.LinkedHashMap;
                import java.util.Map;

                /** The family's error body: {@code { error, message, details }}. */
                public record ApiError(String error, String message, Map<String, Object> details) {

                    public static final ApiError NOT_FOUND =
                            new ApiError("NOT_FOUND", "There is nothing at this path", Map.of("errorCode", "NOT_FOUND"));
                    /** The address of the store is for the log only. */
                    public static final ApiError UNAVAILABLE =
                            new ApiError("SERVICE_UNAVAILABLE", "A store gave no answer in time", Map.of("errorCode", "STORE_UNAVAILABLE"));

                    public static Map<String, Object> details(Object... keysAndValues) {
                        Map<String, Object> details = new LinkedHashMap<>();
                        for (int i = 0; i < keysAndValues.length; i += 2) {
                            details.put((String) keysAndValues[i], keysAndValues[i + 1]);
                        }
                        return details;
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String domainRuleException(String basePackage) {
        return """
                package {{pkg}}.support;

                /**
                 * A command was refused by a domain rule. A model's {@code rejection:} says that a command must be
                 * refused, not which rule refuses it, so emitted scenario tests assert this type rather than a subtype.
                 */
                public abstract class DomainRuleException extends RuntimeException {
                    private static final long serialVersionUID = 1L;

                    private final String command;

                    protected DomainRuleException(String command, String message) {
                        super(message);
                        this.command = command;
                    }

                    public String command() {
                        return command;
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String illegalTransition(String basePackage) {
        return """
                package {{pkg}}.support;

                /** Raised when the aggregate state machine (0001) does not admit a command in the current state. */
                public class IllegalTransitionException extends DomainRuleException {
                    private static final long serialVersionUID = 1L;

                    public IllegalTransitionException(String command, String state) {
                        super(command, command + " is not allowed while \\"" + state + "\\"");
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String guardViolation(String basePackage) {
        return """
                package {{pkg}}.support;

                /** Raised when a FEEL precondition (0002) on an admitted command evaluates false. */
                public class GuardViolationException extends DomainRuleException {
                    private static final long serialVersionUID = 1L;

                    public GuardViolationException(String command, String expression) {
                        super(command, command + " requires: " + expression);
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String exceptionHandler(String basePackage) {
        return """
                package {{pkg}}.config;

                import static {{pkg}}.support.ApiError.details;

                import {{pkg}}.support.ApiError;
                import {{pkg}}.support.Body;
                import {{pkg}}.support.Errors;
                import {{pkg}}.support.EventSchemas;
                import {{pkg}}.support.Failure;
                import {{pkg}}.support.Store;
                import {{pkg}}.support.Write;
                import {{pkg}}.support.GuardViolationException;
                import {{pkg}}.support.IllegalTransitionException;
                import {{pkg}}.support.InvariantViolationException;
                import com.opencqrs.framework.client.ConcurrencyException;
                import com.opencqrs.framework.command.CommandSubjectAlreadyExistsException;
                import java.util.Map;
                import org.springframework.http.HttpHeaders;
                import org.springframework.http.HttpStatus;
                import org.springframework.http.HttpStatusCode;
                import org.springframework.http.ResponseEntity;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;
                import org.springframework.web.context.request.WebRequest;
                import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

                /** Maps domain and framework failures onto the family's HTTP contract: 409 on a rejected rule or an unknown subject. */
                @RestControllerAdvice
                public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

                    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ApiExceptionHandler.class);

                    // What the web framework refuses itself (an unreadable body, an unknown route) gets the family body too.
                    @Override
                    protected ResponseEntity<Object> handleExceptionInternal(Exception exception, Object body, HttpHeaders headers,
                            HttpStatusCode statusCode, WebRequest request) {
                        if (statusCode.value() == 404 || statusCode.value() == 405) {
                            return ResponseEntity.status(404).body(ApiError.NOT_FOUND);
                        }
                        HttpStatus status = HttpStatus.resolve(statusCode.value());
                        String kind = statusCode.value() == 400 ? "INVALID_INPUT"
                                : status != null ? status.name() : "HTTP_" + statusCode.value();
                        return ResponseEntity.status(statusCode).headers(headers)
                                .body(new ApiError(kind, String.valueOf(exception.getMessage()), details("errorCode", kind)));
                    }

                    @ExceptionHandler(IllegalTransitionException.class)
                    public ResponseEntity<ApiError> onIllegalTransition(IllegalTransitionException exception) {
                        return conflict(
                                exception.getMessage(),
                                details("errorCode", "ILLEGAL_TRANSITION", "command", exception.command()));
                    }

                    @ExceptionHandler(GuardViolationException.class)
                    public ResponseEntity<ApiError> onGuardViolation(GuardViolationException exception) {
                        return conflict(
                                exception.getMessage(),
                                details("errorCode", "GUARD_VIOLATION", "command", exception.command()));
                    }

                    @ExceptionHandler(InvariantViolationException.class)
                    public ResponseEntity<ApiError> onInvariantViolation(InvariantViolationException exception) {
                        // It names the boundary of the rule, never the value of a key.
                        return conflict(
                                exception.getMessage(),
                                exception.boundary() == null
                                        ? details("errorCode", "INVARIANT_VIOLATION", "command", exception.command(), "invariant", exception.invariant())
                                        : details("errorCode", "INVARIANT_VIOLATION", "command", exception.command(), "boundary", exception.boundary(),
                                                "invariant", exception.invariant()));
                    }

                    // A create racing another one re-decides and lands here too, so every loser gets this body.
                    @ExceptionHandler(CommandSubjectAlreadyExistsException.class)
                    public ResponseEntity<ApiError> onSubjectAlreadyExists(CommandSubjectAlreadyExistsException exception) {
                        return conflict(
                                "Subject " + exception.getCommand().getSubject() + " already has events",
                                details("errorCode", "SUBJECT_NOT_PRISTINE"));
                    }

                    @ExceptionHandler(Write.ConcurrencyConflictException.class)
                    public ResponseEntity<ApiError> onConcurrencyConflict(Write.ConcurrencyConflictException exception) {
                        if (exception.boundary() != null) {
                            return conflict(
                                    exception.getMessage(),
                                    details("errorCode", "CONCURRENT_WRITE", "command", exception.command(),
                                            "boundary", exception.boundary()));
                        }
                        return conflict(
                                exception.getMessage(),
                                details("errorCode", "CONCURRENCY_CONFLICT", "command", exception.command()));
                    }

                    @ExceptionHandler(Write.InvalidIdException.class)
                    public ResponseEntity<ApiError> onInvalidId(Write.InvalidIdException exception) {
                        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), details("errorCode", "INVALID_ID"));
                    }

                    @ExceptionHandler(Write.UnsafeKeyException.class)
                    public ResponseEntity<ApiError> onUnsafeKey(Write.UnsafeKeyException exception) {
                        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), details("errorCode", "UNSAFE_KEY"));
                    }

                    @ExceptionHandler(EventSchemas.InvalidInput.class)
                    public ResponseEntity<ApiError> onInvalidInput(EventSchemas.InvalidInput exception) {
                        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), exception.issues().isEmpty()
                                ? details("errorCode", "INVALID_INPUT") : details("errorCode", "INVALID_INPUT", "issues", exception.issues()));
                    }

                    @ExceptionHandler(Body.Unreadable.class)
                    public ResponseEntity<ApiError> onUnreadable(Body.Unreadable exception) {
                        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), details("errorCode", "INVALID_BODY"));
                    }

                    @ExceptionHandler({Body.TooLarge.class, Errors.EventTooLarge.class})
                    public ResponseEntity<ApiError> onTooLarge(RuntimeException exception) {
                        return toHttp(HttpStatus.CONTENT_TOO_LARGE, "BODY_TOO_LARGE", exception.getMessage(), details("errorCode", "BODY_TOO_LARGE"));
                    }

                    @ExceptionHandler(EventSchemas.Mismatch.class)
                    public ResponseEntity<ApiError> onSchemaMismatch(EventSchemas.Mismatch exception) {
                        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), details("errorCode", "SCHEMA_MISMATCH"));
                    }

                    @ExceptionHandler(ConcurrencyException.class)
                    public ResponseEntity<ApiError> onConcurrency(ConcurrencyException exception) {
                        // The framework makes it of any 409, also of one a proxy answered; only a lost race is a conflict.
                        if (!Write.lostRace(exception)) {
                            return onUnexpected(exception);
                        }
                        return conflict("concurrent modification", details("errorCode", "CONCURRENCY_CONFLICT"));
                    }

                    // Anything else: a store out of reach is 503 STORE_UNAVAILABLE, the rest one fixed 500 body.
                    @ExceptionHandler
                    public ResponseEntity<ApiError> onUnexpected(Exception exception) {
                        if (Store.tooLarge(exception)) {
                            return onTooLarge(Errors.eventTooLarge(exception));
                        }
                        if (Failure.classify(exception) == Failure.Kind.TRANSIENT) {
                            log.warn("request failed, a store is away: {}", Failure.describe(exception));
                            return ResponseEntity.status(503).body(ApiError.UNAVAILABLE);
                        }
                        return internal(exception);
                    }

                    // The cause goes to the log only, never into the body.
                    private static ResponseEntity<ApiError> internal(Exception exception) {
                        log.error("CRITICAL: request failed", exception);
                        return toHttp(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_SERVER_ERROR", "Internal server error",
                                details("errorCode", "INTERNAL_SERVER_ERROR"));
                    }

                    private static ResponseEntity<ApiError> conflict(String message, Map<String, Object> details) {
                        return toHttp(HttpStatus.CONFLICT, "CONFLICT", message, details);
                    }

                    /** The family error body under its HTTP status. */
                    static ResponseEntity<ApiError> toHttp(HttpStatus status, String error, String message, Map<String, Object> details) {
                        return ResponseEntity.status(status).body(new ApiError(error, message, details));
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    /** {@code GET /health} and {@code GET /health/subscriptions}; the store part differs per target. */
    static String healthController(String basePackage, String storeKey) {
        return """
                package {{pkg}}.config;

                import {{pkg}}.support.ApiError;
                import {{pkg}}.support.Failure;
                import {{pkg}}.support.Heartbeat;
                import {{pkg}}.support.Registry;
                import {{pkg}}.support.Store;
                import {{pkg}}.support.Telemetry;
                import {{pkg}}.support.Times;
                import {{pkg}}.support.Worker;
                import java.util.ArrayList;
                import java.util.LinkedHashMap;
                import java.util.List;
                import java.util.Map;
                import java.util.concurrent.ExecutionException;
                import java.util.concurrent.ExecutorService;
                import java.util.concurrent.Executors;
                import java.util.concurrent.Future;
                import java.util.concurrent.TimeUnit;
                import java.util.concurrent.TimeoutException;
                import java.util.stream.Stream;
                import org.springframework.data.mongodb.core.MongoTemplate;
                import org.springframework.http.ResponseEntity;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                /** The app's health, read from the stores: the api reports what the worker does without sharing its memory. */
                @RestController
                public class HealthController {

                    // A store that takes the connection but never answers must not hold a health route past its caller's deadline.
                    public static final long HEALTH_READ_DEADLINE_MS = 2_000;
                    private static final ExecutorService READS = Executors.newVirtualThreadPerTaskExecutor();
                    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(HealthController.class);

                    private final MongoTemplate mongo;
                    private final Store store;
                    private final Registry registry;

                    public HealthController(MongoTemplate mongo, Store store, Registry registry) {
                        this.mongo = mongo;
                        this.store = store;
                        this.registry = registry;
                    }

                    @GetMapping("/health")
                    public Map<String, Object> health() {
                        Future<?> readStoreAnswer = READS.submit(() -> {
                            Worker.probeReadStore(mongo);
                            return true;
                        });
                        Future<?> eventStoreAnswer = READS.submit(store::probe);
                        Future<Registry.Report> states = READS.submit(() -> registry.report(Registry.HALTED_LIST_CAP));
                        Future<List<Registry.Degraded>> beats = READS.submit(() -> Stream.ofNullable(Heartbeat.silent(mongo.getDb())).toList());
                        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HEALTH_READ_DEADLINE_MS);
                        String readStore = answers(readStoreAnswer, deadline);
                        String eventStore = answers(eventStoreAnswer, deadline);
                        Registry.Report report = within(states, deadline);
                        List<Registry.Degraded> worker = within(beats, deadline);
                        List<Registry.Degraded> degraded = new ArrayList<>(worker == null ? List.of() : worker);
                        degraded.addAll(report == null ? List.of() : report.degraded());

                        Map<String, Object> status = new LinkedHashMap<>();
                        status.put("httpApi", "OK");
                        status.put("eventStore", eventStore);
                        status.put("readStore", readStore);
                        status.put("subscriptions", report == null ? "ERROR" : report.feeds());
                        status.put("processes", report == null ? "ERROR" : report.processes());
                        status.put("worker", worker == null ? "ERROR" : worker.isEmpty() ? "OK" : "DEGRADED");

                        Map<String, Object> body = new LinkedHashMap<>();
                        body.put("timestamp", Times.now());
                        body.put("correlationId", Telemetry.correlationId());
                        body.put("status", status);
                        body.put("haltedSubscriptions", report == null ? List.of() : report.haltedSubscriptions());
                        body.put("haltedProcesses", report == null ? List.of() : report.haltedProcesses());
                        body.put("degraded", degraded);
                        return body;
                    }

                    @GetMapping("/health/subscriptions")
                    public ResponseEntity<Object> healthSubscriptions() {
                        Future<List<Registry.Status>> answer = READS.submit(registry::statuses);
                        List<Registry.Status> statuses = within(answer, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HEALTH_READ_DEADLINE_MS));
                        if (statuses == null) {
                            return ResponseEntity.status(503).body(ApiError.UNAVAILABLE);
                        }
                        return ResponseEntity.ok(Map.of("subscriptions", statuses));
                    }

                    private static String answers(Future<?> probe, long deadline) {
                        Object answer = within(probe, deadline);
                        return answer == null || Boolean.FALSE.equals(answer) ? "ERROR" : "OK";
                    }

                    // The value, or null once the read failed or the deadline passed.
                    private static <T> T within(Future<T> read, long deadline) {
                        try {
                            return read.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                        } catch (TimeoutException | ExecutionException e) {
                            read.cancel(true);
                            log.warn("a store gave no answer to a health route: {}", e instanceof TimeoutException ? "none within "
                                    + HEALTH_READ_DEADLINE_MS + " ms" : Failure.describe(e.getCause()));
                            return null;
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            read.cancel(true);
                            return null;
                        }
                    }
                }
                """
                .replace("{{storeKey}}", storeKey)
                .replace("{{pkg}}", basePackage);
    }

    /** The domain console of proposal 1003 is there only where DEV_CONSOLE is exactly {@code true}. */
    static String devConsole(String basePackage) {
        return """
                package {{pkg}}.dev;

                import org.springframework.context.annotation.Condition;
                import org.springframework.context.annotation.ConditionContext;
                import org.springframework.core.type.AnnotatedTypeMetadata;

                /** Holds where DEV_CONSOLE is exactly {@code true}: the routes and the CORS headers of the domain console. */
                public class DevConsole implements Condition {

                    @Override
                    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
                        return "true".equals(context.getEnvironment().getProperty("DEV_CONSOLE"));
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String devController(String basePackage) {
        return """
                package {{pkg}}.dev;

                import {{pkg}}.support.Store;
                import java.io.IOException;
                import java.io.UncheckedIOException;
                import java.nio.charset.StandardCharsets;
                import java.util.List;
                import java.util.Map;
                import org.springframework.context.annotation.Conditional;
                import org.springframework.core.io.ClassPathResource;
                import org.springframework.http.MediaType;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                /**
                 * Dev-only window onto the app for an external domain console (1003): the model catalog, the
                 * authoring BPMN and the raw event stream. It is there only with DEV_CONSOLE=true - never set that in production.
                 */
                @RestController
                @Conditional(DevConsole.class)
                public class DevController {

                    private static final int WINDOW = 50;

                    private final Store store;

                    public DevController(Store store) {
                        this.store = store;
                    }

                    @GetMapping(value = "/_dev/catalog", produces = MediaType.APPLICATION_JSON_VALUE)
                    public String devCatalog() {
                        return classpath("catalog.json");
                    }

                    @GetMapping(value = "/_dev/bpmn", produces = MediaType.APPLICATION_XML_VALUE)
                    public String devBpmn() {
                        return classpath("bpmn.xml");
                    }

                    /** The newest {@value #WINDOW} events, mapped to the uniform 1003 row shape, newest first. */
                    @GetMapping(value = "/_dev/events", produces = MediaType.APPLICATION_JSON_VALUE)
                    public List<Map<String, Object>> devEvents() {
                        return store.recent(WINDOW);
                    }

                    private static String classpath(String name) {
                        try {
                            return new ClassPathResource(name).getContentAsString(StandardCharsets.UTF_8);
                        } catch (IOException e) {
                            throw new UncheckedIOException("failed to read " + name, e);
                        }
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }
}

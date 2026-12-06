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
                # Generated stack: eventstore (EventSourcingDB + UI), readstore (MongoDB read models),
                # api (HTTP: commands, queries, health, dev) and worker (subscriptions), one image in two roles.
                services:
                  eventstore:
                    image: thenativeweb/eventsourcingdb:1.3.0
                    command:
                      - run
                      - --api-token={{token}}
                      - --data-directory=/var/lib/esdb
                      - --http-enabled
                      - --https-enabled=false
                      - --with-ui
                    ports:
                      - "3000:3000"
                    # kept across a restart of this container: a cursor is never ahead of the store it points into
                    volumes:
                      - esdb-data:/var/lib/esdb
                    restart: unless-stopped
                    healthcheck:
                      test: ["CMD", "eventsourcingdb", "diagnostics", "--url", "http://localhost:3000", "--api-token", "{{token}}"]
                      # every second while it starts, every 30 s once it answers (Docker Engine 25 or later)
                      interval: 30s
                      timeout: 5s
                      retries: 3
                      start_period: 120s
                      start_interval: 1s

                """
                .replace("{{token}}", ESDB_TOKEN)
                + readStoreService()
                + appServices("eventstore", List.of(
                        "ESDB_URL: \"http://eventstore:3000\"",
                        "ESDB_API_TOKEN: " + ESDB_TOKEN))
                + """
                volumes:
                  esdb-data:
                  mongo-data:
                """;
    }

    static String readStoreService() {
        return """
                  readstore:
                    image: mongo:7
                    ports:
                      - "27018:27017"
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
        out.append("# Domain console: the api serves the 0004 dev contract (/_dev/*) - point the\n");
        out.append("# esdm-vue-reader viewer at http://localhost:8080 for commands / read models / events.\n\n");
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
                HTTP_PORT=8080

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

                # A reaction's command carries what caused it into its own events (support/Write reads it back).
                opencqrs.metadata.propagation.keys=causation

                esdb.server.uri=${ESDB_URL:http://localhost:3000}
                esdb.server.api-token=${ESDB_API_TOKEN:{{token}}}

                # Spring Boot 4 moved these off spring.data.mongodb.* (deprecated at error level).
                spring.mongodb.uri=${MONGO_URL:mongodb://localhost:27017}
                spring.mongodb.database=${MONGO_DB:app}
                """
                .replace("{{app}}", appName)
                .replace("{{token}}", ESDB_TOKEN);
    }

    static String storeConfiguration(String basePackage) {
        return """
                package {{pkg}}.config;

                import {{pkg}}.support.Store;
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

                    /** The framework's command client calls the store through the same bounded HTTP client. */
                    @Bean
                    public HttpClient.Builder esdbHttpClientBuilder() {
                        return Store.httpClient();
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String readme(String appName, String domain) {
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

                ## Surface

                | Route                        | Purpose                                  |
                | ---------------------------- | ---------------------------------------- |
                | `POST /<context>/<command>`  | fire a command                           |
                | `GET  /<context>/<query>`    | read a read model                        |
                | `GET  /_dev/catalog`         | the model catalog (0004 console contract) |
                | `GET  /_dev/bpmn`            | the authoring diagram                    |
                | `GET  /_dev/events`          | the newest 50 raw events                 |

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
                .replace("{{app}}", appName)
                .replace("{{domain}}", domain);
    }

    static String application(String basePackage, String appName) {
        return """
                package {{pkg}};

                import {{pkg}}.support.Ops;
                import {{pkg}}.support.Roles;
                import {{pkg}}.support.Failure;
                import {{pkg}}.support.Telemetry;
                import {{pkg}}.support.Worker;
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
                        try {
                            application.run(args);
                        } catch (RuntimeException failed) {
                            // Any bean that met a refused configuration at boot ends the process the same way.
                            if (Failure.misconfigured(failed)) {
                                System.exit(Worker.EXIT_CONFIG);
                            }
                            throw failed;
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
                    private final EventTypeResolver types;

                    public NimbusEventDataMarshaller(ObjectMapper objectMapper, EventTypeResolver types) {
                        this.objectMapper = objectMapper;
                        this.types = types;
                    }

                    @Override
                    public <E> Map<String, ?> serialize(EventData<E> data) {
                        try {
                            Map<?, ?> payload = objectMapper.convertValue(data.payload(), Map.class);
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

                import org.springframework.context.annotation.Configuration;
                import org.springframework.web.servlet.config.annotation.CorsRegistry;
                import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

                /** Permissive CORS so a domain console served from another origin can drive this app (0004 section 5). */
                @Configuration
                public class WebConfiguration implements WebMvcConfigurer {

                    @Override
                    public void addCorsMappings(CorsRegistry registry) {
                        registry.addMapping("/**")
                                .allowedOriginPatterns("*")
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

                    @Bean
                    public MongoClientSettingsBuilderCustomizer readStorePool() {
                        return settings -> settings
                                .applyToConnectionPoolSettings(pool -> pool
                                        .maxSize(MONGO_POOL)
                                        .minSize(10)
                                        .maxConnecting(50)
                                        .maxWaitTime(5, java.util.concurrent.TimeUnit.SECONDS)
                                        .maxConnectionLifeTime(5, java.util.concurrent.TimeUnit.SECONDS)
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

                    public static Map<String, Object> details(String... keysAndValues) {
                        Map<String, Object> details = new LinkedHashMap<>();
                        for (int i = 0; i < keysAndValues.length; i += 2) {
                            details.put(keysAndValues[i], keysAndValues[i + 1]);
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

    static String malformedSubject(String basePackage) {
        return """
                package {{pkg}}.support;

                import com.opencqrs.esdb.client.ClientException;

                /** The store's refusal of a subject it cannot hold: EventSourcingDB answers 400 "subject is malformed". */
                public final class MalformedSubject {

                    private MalformedSubject() {}

                    /** True only for that refusal anywhere in the cause chain; every other store failure stays an error. */
                    public static boolean refused(Throwable failure) {
                        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
                            if (cause instanceof ClientException.HttpException http
                                    && http.getStatusCode() == 400
                                    && String.valueOf(http.getMessage()).contains("subject is malformed")) {
                                return true;
                            }
                        }
                        // The same answer to the app's own reads of the store (a reaction reading its target).
                        return Store.malformedSubject(failure);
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

    static String guards(String basePackage) {
        return """
                package {{pkg}}.support;

                /** Runtime support for compiled FEEL guards (proposal 0002). */
                public final class Guards {

                    private Guards() {}

                    /**
                     * Orders two guard operands the way FEEL does: numerically when both are numbers, otherwise by
                     * natural order for like types (dates and timestamps are ISO-8601, so lexical order is chronological).
                     */
                    @SuppressWarnings("unchecked")
                    public static int compare(Object left, Object right) {
                        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
                            return Double.compare(leftNumber.doubleValue(), rightNumber.doubleValue());
                        }
                        if (left instanceof Comparable<?> && left.getClass().isInstance(right)) {
                            return ((Comparable<Object>) left).compareTo(right);
                        }
                        return String.valueOf(left).compareTo(String.valueOf(right));
                    }

                    /**
                     * FEEL equality. Numbers compare by value, so a {@code Long} field and an {@code int} literal are
                     * equal when they should be - {@link java.util.Objects#equals} would compare box types and say no.
                     */
                    /**
                     * FEEL arithmetic, always in the real number domain: Java is the only target
                     * language that would divide two integers as integers.
                     */
                    public static double add(Object left, Object right) {
                        return number(left) + number(right);
                    }

                    public static double subtract(Object left, Object right) {
                        return number(left) - number(right);
                    }

                    public static double multiply(Object left, Object right) {
                        return number(left) * number(right);
                    }

                    /**
                     * FEEL yields null on a zero divisor, and null in a predicate is false. NaN carries
                     * that here, because {@link #ordered} makes every comparison against it false - the
                     * same outcome the sibling languages reach with their own NaN.
                     */
                    public static double divide(Object left, Object right) {
                        double divisor = number(right);

                        return divisor == 0 ? Double.NaN : number(left) / divisor;
                    }

                    /** An ISO-8601 date is already this family's wire form, so date() only validates it. */
                    public static String date(Object value) {
                        return java.time.LocalDate.parse(String.valueOf(value)).toString();
                    }

                    /** A date plus whole days, back in the ISO form everything else compares. */
                    public static String datePlusDays(Object date, Object days) {
                        return java.time.LocalDate.parse(String.valueOf(date))
                                .plusDays((long) number(days))
                                .toString();
                    }

                    /** {@code a.b} on an object-typed field, which arrives here as a map. */
                    public static Object property(Object value, String name) {
                        return value instanceof java.util.Map<?, ?> map ? map.get(name) : null;
                    }

                    public static long count(Object value) {
                        return value instanceof java.util.Collection<?> items ? items.size() : 0;
                    }

                    public static double sum(Object value) {
                        if (!(value instanceof java.util.Collection<?> items)) {
                            return 0;
                        }

                        return items.stream().mapToDouble(Guards::number).sum();
                    }

                    public static boolean startsWith(Object value, Object prefix) {
                        return String.valueOf(value).startsWith(String.valueOf(prefix));
                    }

                    public static boolean endsWith(Object value, Object suffix) {
                        return String.valueOf(value).endsWith(String.valueOf(suffix));
                    }

                    public static boolean contains(Object value, Object part) {
                        return String.valueOf(value).contains(String.valueOf(part));
                    }

                    /** Ordering as a predicate: an unusable operand answers false in both directions. */
                    public static boolean ordered(String operator, Object left, Object right) {
                        if (left instanceof Double leftNaN && leftNaN.isNaN()) {
                            return false;
                        }
                        if (right instanceof Double rightNaN && rightNaN.isNaN()) {
                            return false;
                        }
                        int order = compare(left, right);

                        return switch (operator) {
                            case "<" -> order < 0;
                            case "<=" -> order <= 0;
                            case ">" -> order > 0;
                            default -> order >= 0;
                        };
                    }

                    static double number(Object value) {
                        return value instanceof Number n ? n.doubleValue() : Double.NaN;
                    }

                    public static boolean equal(Object left, Object right) {
                        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
                            return Double.compare(leftNumber.doubleValue(), rightNumber.doubleValue()) == 0;
                        }
                        return java.util.Objects.equals(left, right);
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
                import {{pkg}}.support.EventSchemas;
                import {{pkg}}.support.Failure;
                import {{pkg}}.support.Write;
                import {{pkg}}.support.GuardViolationException;
                import {{pkg}}.support.IllegalTransitionException;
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
                        HttpStatus status = HttpStatus.resolve(statusCode.value());
                        String kind = statusCode.value() == 400 ? "INVALID_INPUT"
                                : status != null ? status.name() : "HTTP_" + statusCode.value();
                        // A body that is not JSON never reaches the router; every other input check is the routed command's.
                        if (exception instanceof org.springframework.http.converter.HttpMessageNotReadableException) {
                            return ResponseEntity.status(HttpStatus.BAD_REQUEST).headers(headers)
                                    .body(new ApiError("INVALID_INPUT", "The request body is not valid JSON", details("errorCode", "INVALID_BODY")));
                        }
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

                    @ExceptionHandler(EventSchemas.InvalidInput.class)
                    public ResponseEntity<ApiError> onInvalidInput(EventSchemas.InvalidInput exception) {
                        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), details("errorCode", "INVALID_INPUT"));
                    }

                    @ExceptionHandler(EventSchemas.Mismatch.class)
                    public ResponseEntity<ApiError> onSchemaMismatch(EventSchemas.Mismatch exception) {
                        return toHttp(HttpStatus.BAD_REQUEST, "INVALID_INPUT", exception.getMessage(), details("errorCode", "SCHEMA_MISMATCH"));
                    }

                    // The store answers 409 also when it refuses the data itself; only a lost race is a conflict.
                    @ExceptionHandler(ConcurrencyException.class)
                    public ResponseEntity<ApiError> onConcurrency(ConcurrencyException exception) {
                        if (!Write.lostRace(exception)) {
                            return internal(exception);
                        }
                        return conflict("concurrent modification", details("errorCode", "CONCURRENCY_CONFLICT"));
                    }

                    // Anything else: a store out of reach is 503 STORE_UNAVAILABLE, the rest one fixed 500 body.
                    // Bare annotation: the fallback is no refusal, so the reaction rule does not read it as one.
                    @ExceptionHandler
                    public ResponseEntity<ApiError> onUnexpected(Exception exception) {
                        if (!Failure.misconfigured(exception) && Failure.classify(exception) == Failure.Kind.TRANSIENT) {
                            return toHttp(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE", Failure.describe(exception),
                                    details("errorCode", "STORE_UNAVAILABLE"));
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

                import {{pkg}}.support.Registry;
                import {{pkg}}.support.Store;
                import {{pkg}}.support.Worker;
                import java.time.Instant;
                import java.util.LinkedHashMap;
                import java.util.List;
                import java.util.Map;
                import java.util.concurrent.ExecutionException;
                import java.util.concurrent.ExecutorService;
                import java.util.concurrent.Executors;
                import java.util.concurrent.Future;
                import java.util.concurrent.TimeUnit;
                import java.util.concurrent.TimeoutException;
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

                    private final MongoTemplate mongo;
                    private final Store store;
                    private final Registry registry;

                    public HealthController(MongoTemplate mongo, Store store, Registry registry) {
                        this.mongo = mongo;
                        this.store = store;
                        this.registry = registry;
                    }

                    private record Feeds(List<Registry.Status> halted, List<Registry.Degraded> degraded) {}

                    @GetMapping("/health")
                    public Map<String, Object> health() {
                        Future<?> readStoreAnswer = READS.submit(() -> {
                            Worker.probeReadStore(mongo);
                            return true;
                        });
                        Future<?> eventStoreAnswer = READS.submit(store::probe);
                        Future<Feeds> feedsAnswer = READS.submit(() -> new Feeds(registry.halted(), registry.degraded()));
                        Future<List<Registry.HaltedProcess>> processesAnswer = READS.submit(registry::haltedProcesses);
                        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HEALTH_READ_DEADLINE_MS);
                        String readStore = answers(readStoreAnswer, deadline);
                        String eventStore = answers(eventStoreAnswer, deadline);
                        Feeds feeds = within(feedsAnswer, deadline);
                        List<Registry.HaltedProcess> processes = within(processesAnswer, deadline);

                        Map<String, Object> status = new LinkedHashMap<>();
                        status.put("httpApi", "OK");
                        status.put("eventStore", eventStore);
                        status.put("readStore", readStore);
                        status.put("{{storeKey}}", eventStore);
                        status.put("mongoDb", readStore);
                        status.put("subscriptions", feeds == null ? "ERROR"
                                : !feeds.halted().isEmpty() ? "HALTED" : !feeds.degraded().isEmpty() ? "DEGRADED" : "OK");
                        // A halted process manager instance is not a halted feed: it gets a field of its own.
                        status.put("processes", processes == null ? "ERROR" : processes.isEmpty() ? "OK" : "HALTED");

                        Map<String, Object> body = new LinkedHashMap<>();
                        body.put("timestamp", Instant.now().toString());
                        body.put("status", status);
                        body.put("haltedSubscriptions", feeds == null ? List.of() : feeds.halted());
                        body.put("haltedProcesses", processes == null ? List.of() : processes);
                        body.put("degraded", feeds == null ? List.of() : feeds.degraded());
                        return body;
                    }

                    @GetMapping("/health/subscriptions")
                    public ResponseEntity<Map<String, Object>> healthSubscriptions() {
                        Future<List<Registry.Status>> answer = READS.submit(registry::statuses);
                        List<Registry.Status> statuses = within(answer, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HEALTH_READ_DEADLINE_MS));
                        if (statuses == null) {
                            Map<String, Object> body = new LinkedHashMap<>();
                            body.put("error", "SERVICE_UNAVAILABLE");
                            body.put("message", "the read store gave no subscription states within " + HEALTH_READ_DEADLINE_MS + " ms");
                            body.put("details", Map.of("errorCode", "STORE_UNAVAILABLE"));
                            return ResponseEntity.status(503).body(body);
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

    static String devController(String basePackage) {
        return """
                package {{pkg}}.dev;

                import {{pkg}}.support.Store;
                import {{pkg}}.support.Subscription;
                import java.io.IOException;
                import java.io.UncheckedIOException;
                import java.nio.charset.StandardCharsets;
                import java.util.ArrayList;
                import java.util.LinkedHashMap;
                import java.util.List;
                import java.util.Map;
                import org.springframework.core.io.ClassPathResource;
                import org.springframework.http.MediaType;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                /**
                 * Dev-only window onto the app for an external domain console (0004): the model catalog, the
                 * authoring BPMN and the raw event stream. Not part of the domain API - never expose it in production.
                 */
                @RestController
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

                    /** The newest {@value #WINDOW} events, mapped to the uniform 0004 row shape, newest first. */
                    @GetMapping(value = "/_dev/events", produces = MediaType.APPLICATION_JSON_VALUE)
                    public List<Map<String, Object>> devEvents() {
                        List<Map<String, Object>> rows = new ArrayList<>();
                        for (Subscription.Event event : store.recent(WINDOW)) {
                            rows.add(row(event));
                        }
                        return rows;
                    }

                    private Map<String, Object> row(Subscription.Event event) {
                        String[] segments = event.subject().split("/");
                        Object payload = event.data() == null ? null : event.data().get("payload");
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("id", event.id());
                        row.put("aggregate", segments.length > 1 ? segments[1] : "");
                        row.put("aggregate_id", segments.length > 0 ? segments[segments.length - 1] : "");
                        row.put("playhead", store.playhead(event.id()));
                        row.put("event", event.type());
                        row.put("payload", payload);
                        row.put("recorded_on", event.time() == null ? null : event.time().toString());
                        return row;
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

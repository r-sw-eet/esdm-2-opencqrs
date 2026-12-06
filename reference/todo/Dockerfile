FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/todo-0.1.0.jar app.jar
# The repair CLI of the worker role: ops status [--alive], retry, skip, retry-instance, skip-instance.
COPY ops /usr/local/bin/ops
RUN chmod 0755 /usr/local/bin/ops
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

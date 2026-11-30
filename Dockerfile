# storekeeper-api: multi-stage build, JVM mode (fast-jar).
#
# Build:  docker build -t storekeeper-api .
# Run:    docker run --rm -p 8080:8080 \
#           -e QUARKUS_DATASOURCE_JDBC_URL=jdbc:postgresql://<host>:5432/<db> \
#           -e QUARKUS_DATASOURCE_USERNAME=<user> \
#           -e QUARKUS_DATASOURCE_PASSWORD=<password> \
#           storekeeper-api
#
# The app listens on $PORT if set (application.properties: quarkus.http.port=${PORT:8080}).
# Tests are not run here (they need Docker for PostgreSQL); CI runs them before building the image.

# ---- build stage -------------------------------------------------------------
FROM registry.access.redhat.com/ubi9/openjdk-21:1.24 AS build
WORKDIR /home/default/app

# Dependencies first, so they are cached while only sources change.
COPY --chown=185 mvnw pom.xml ./
COPY --chown=185 .mvn/ .mvn/
RUN chmod +x mvnw && ./mvnw -B -ntp dependency:go-offline

COPY --chown=185 src/ src/
RUN ./mvnw -B -ntp package -DskipTests

# ---- runtime stage -----------------------------------------------------------
FROM registry.access.redhat.com/ubi9/openjdk-21-runtime:1.24
ENV LANGUAGE='en_US:en'

COPY --from=build --chown=185 /home/default/app/target/quarkus-app/lib/ /deployments/lib/
COPY --from=build --chown=185 /home/default/app/target/quarkus-app/*.jar /deployments/
COPY --from=build --chown=185 /home/default/app/target/quarkus-app/app/ /deployments/app/
COPY --from=build --chown=185 /home/default/app/target/quarkus-app/quarkus/ /deployments/quarkus/

EXPOSE 8080
USER 185

# Heap for a small (512 MB) container: -Xmx256m. Override the whole line with
# JAVA_OPTS_APPEND at run time if the container is larger or smaller.
ENV JAVA_OPTS_APPEND="-Xmx256m -Dquarkus.http.host=0.0.0.0 -Djava.util.logging.manager=org.jboss.logmanager.LogManager"
ENV JAVA_APP_JAR="/deployments/quarkus-run.jar"

ENTRYPOINT [ "/opt/jboss/container/java/run/run-java.sh" ]

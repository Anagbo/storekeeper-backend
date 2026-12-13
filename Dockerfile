# storekeeper-api: multi-stage build, JVM mode (fast-jar).
#
# Build:  docker build -t storekeeper-api .
# Runtime settings and secret mounts: docs/deploy/env.md.
#
# The app listens on $PORT if set (application.properties: quarkus.http.port=${PORT:8080}).
# Tests are not run here (they need Docker for PostgreSQL); CI runs them before building the image.

# ---- build stage -------------------------------------------------------------
FROM registry.access.redhat.com/ubi9/openjdk-21:1.24 AS build
USER root
RUN mkdir -p /home/default/app && chown 185:185 /home/default/app
USER 185
WORKDIR /home/default/app

# Dependencies first, so they are cached while only sources change.
COPY --chown=185 mvnw pom.xml ./
COPY --chown=185 .mvn/ .mvn/
# The wrapper's Maven download fails checksum validation inside this image.
RUN mvn -B -ntp dependency:go-offline

COPY --chown=185 src/ src/
RUN mvn -B -ntp package -DskipTests

# CI can supply its already packaged fast-jar with
# --build-context packaged=./target/quarkus-app
FROM scratch AS packaged
COPY --from=build /home/default/app/target/quarkus-app/ /

# ---- runtime stage -----------------------------------------------------------
FROM registry.access.redhat.com/ubi9/openjdk-21-runtime:1.24
ENV LANGUAGE='en_US:en' TZ=UTC

COPY --from=packaged --chown=185 / /deployments/

EXPOSE 8080
USER 185

# Use a single collector and limit JIT warm-up for a 512 MiB instance.
ENV JAVA_OPTS="-Xms32m -Xmx256m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Duser.timezone=UTC -Djava.util.logging.manager=org.jboss.logmanager.LogManager"
ENV JAVA_APP_JAR="/deployments/quarkus-run.jar"

ENTRYPOINT [ "/opt/jboss/container/java/run/run-java.sh" ]

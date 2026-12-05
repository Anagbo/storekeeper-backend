# storekeeper-api

Backend for Storekeeper: Quarkus 3.40 LTS (JVM mode), Java 21, PostgreSQL, Flyway.
The React PWA lives in a separate repository (`storekeeper-light`).

You need JDK 21 and Docker running (dev mode and tests start PostgreSQL in Docker via Dev Services).
Maven is not needed; use the wrapper.

## Run in dev mode

```shell
./mvnw quarkus:dev        # Windows: mvnw.cmd quarkus:dev
```

- http://localhost:8080/healthz (also `/healthz/live` and `/healthz/ready`)
- http://localhost:8080/v1/version

Dev mode listens on all network cards, so a phone on the same wifi can use `http://<computer address>:8080` (CORS and the Private-network firewall rule: see [the phone setup note](docs/dev-browser.md#testing-on-a-phone-over-the-lan)).
This is for dev only; the test and prod profiles are unchanged.

Dev database (`compose-dev-db.yml`; data is kept between restarts, and no `~/.testcontainers.properties` line is needed):

- DBeaver: host `localhost`, port `5433`, database, user and password all `quarkus` (the public local default).
- It keeps running after `quarkus:dev` stops; `docker stop storekeeper-dev-db-1` stops it and keeps the data.
- Wipe it (stop `quarkus:dev` first): `docker rm -f storekeeper-dev-db-1`, then `docker volume rm storekeeper-dev-db`.

## Run the tests

```shell
./mvnw test
./mvnw test -Dtest=SchemaMigrationTest    # one test class
```

## Environment variables

| Variable | Default | Notes |
|---|---|---|
| `PORT` | `8080` | HTTP port |
| `LOG_LEVEL` | `INFO` | root log level |
| `QUARKUS_DATASOURCE_JDBC_URL` | prod: `jdbc:postgresql://localhost:5432/storekeeper` | dev/test: unset, so Dev Services runs |
| `QUARKUS_DATASOURCE_USERNAME` | prod: `storekeeper` | |
| `QUARKUS_DATASOURCE_PASSWORD` | none | never commit it |
| `JWT_PRIVATE_KEY_LOCATION` | none (prod: required) | PEM private key that signs access tokens; dev/test use an in-memory key pair |
| `JWT_PUBLIC_KEY_LOCATION` | none (prod: required) | PEM public key that verifies them; prod refuses to start without both |
| `JWT_ISSUER` | `storekeeper` | `iss` of access tokens |
| `HTTP_PROXY_FORWARDING` | `false` | `true` behind the host's proxy, so sign-in rate limits see the client IP |
| `AUTH_RATE_LIMIT_PER_IP` / `_PER_PHONE` / `_WINDOW` | `60` / `10` / `PT15M` | sign-in attempts per window |
| `JAVA_OPTS_APPEND` | `-Xmx256m ...` (Docker image) | heap sized for a 512 MB container |

Profiles: `dev` and `test` use Dev Services; `prod` (the packaged app) has no Dev Services and takes the database from the environment.
Flyway applies `src/main/resources/db/migration` at startup.

## Build

```shell
./mvnw package                            # target/quarkus-app (fast-jar)
java -Xmx256m -jar target/quarkus-app/quarkus-run.jar
docker build -t storekeeper-api .         # multi-stage image, does not run tests
```

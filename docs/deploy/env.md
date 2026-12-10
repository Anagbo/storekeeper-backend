# Production environment

Use a Neon **pooled** JDBC host and mount the JWT key pair as read-only Secret Manager files accessible to container user 185. Supply the database password through a secret environment binding. Examples below are placeholders.

| Variable | Purpose | Example or default |
| --- | --- | --- |
| `QUARKUS_DATASOURCE_JDBC_URL` | Required JDBC URL. Select the pooled endpoint and require TLS. If the pooler reports prepared-statement errors, append `&prepareThreshold=0`. | `jdbc:postgresql://ep-example-pooler.eu-central-1.aws.neon.tech/pilot?sslmode=require` |
| `QUARKUS_DATASOURCE_USERNAME` | Neon database role with the privileges to run Flyway migrations | `pilot_app` |
| `QUARKUS_DATASOURCE_PASSWORD` | Password for the Neon role | Secret Manager binding |
| `JWT_PRIVATE_KEY_LOCATION` | Required signing-key PEM location | `/secrets/signing/private.pem` |
| `JWT_PUBLIC_KEY_LOCATION` | Required verification-key PEM location | `/secrets/verification/public.pem` |
| `JWT_ISSUER` | Issuer for signing and verification | `storekeeper` |
| `CORS_ORIGINS` | Comma-separated exact browser origins. Empty by default. | `https://pilot.example.org` |
| `PORT` | HTTP port on 0.0.0.0, supplied by Cloud Run | `8080` |
| `LOG_LEVEL` | Application log threshold. INFO includes the per-sync measurement. | `INFO` |
| `HTTP_PROXY_FORWARDING` | Use forwarded client IPs for authentication limits. Enable only behind a proxy that overwrites the forwarded header. | `false` |
| `AUTH_RATE_LIMIT_WINDOW` | Sign-in attempt counting window | `PT15M` |
| `AUTH_RATE_LIMIT_PER_IP` | Authentication attempts per IP per window | `60` |
| `AUTH_RATE_LIMIT_PER_PHONE` | Authentication attempts per phone per window | `10` |
| `AUTH_REFRESH_GRACE` | Same-device refresh retry grace period | `PT120S` |
| `TZ` | Container time zone | `UTC` |
| `JAVA_OPTS` | Image JVM options. Defaults include a 32–256 MiB heap, Serial GC, first-tier compilation and UTC. | See Dockerfile |

The production pool uses `QUARKUS_DATASOURCE_JDBC_MIN_SIZE=0`, `QUARKUS_DATASOURCE_JDBC_MAX_SIZE=3`, `QUARKUS_DATASOURCE_JDBC_IDLE_REMOVAL_INTERVAL=1M`, `QUARKUS_DATASOURCE_JDBC_BACKGROUND_VALIDATION_INTERVAL=0` and `QUARKUS_DATASOURCE_JDBC_ENABLE_KEEP_ALIVE=false`. Keep these values for the pilot.

The production image binds `QUARKUS_HTTP_HOST=0.0.0.0`. Its build settings include `QUARKUS_HTTP_ENABLE_COMPRESSION=true`, `QUARKUS_HTTP_COMPRESS_MEDIA_TYPES=application/json` and `QUARKUS_DATASOURCE_HEALTH_ENABLED=false`. Use `/healthz/ready` for the startup probe and `/healthz/live` for liveness. Both can run while Neon sleeps.

If startup reports a missing `mp.jwt.verify.publickey.location`, set `JWT_PUBLIC_KEY_LOCATION`. A missing `quarkus.datasource.jdbc.url` maps to `QUARKUS_DATASOURCE_JDBC_URL`.

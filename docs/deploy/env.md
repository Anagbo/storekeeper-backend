# Production environment

Use a Neon **pooled** JDBC host and mount the JWT key pair as read-only Secret Manager files accessible to container user 185. Supply the database password through a secret environment binding. Examples below are placeholders.

| Variable | Purpose | Example or default |
| --- | --- | --- |
| `QUARKUS_DATASOURCE_JDBC_URL` | Required JDBC URL. Select the pooled endpoint and verify the server's certificate and host name (`verify-full`, with the JVM's own trust store). `sslmode=require` encrypts but accepts any certificate, so it does not stop a man in the middle. Neon presents a certificate from a public CA, so the default Java trust store accepts it and nothing has to be installed. If the pooler reports prepared-statement errors, append `&prepareThreshold=0`. | `jdbc:postgresql://ep-example-pooler.eu-central-1.aws.neon.tech/pilot?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory` |
| `QUARKUS_DATASOURCE_USERNAME` | Neon database role with the privileges to run Flyway migrations | `pilot_app` |
| `QUARKUS_DATASOURCE_PASSWORD` | Password for the Neon role | Secret Manager binding |
| `JWT_PRIVATE_KEY_LOCATION` | Required signing-key PEM location | `/secrets/signing/private.pem` |
| `JWT_PUBLIC_KEY_LOCATION` | Required verification-key PEM location | `/secrets/verification/public.pem` |
| `JWT_ISSUER` | Issuer for signing and verification | `storekeeper` |
| `CORS_ORIGINS` | Comma-separated exact browser origins. Empty by default. | `https://pilot.example.org` |
| `PILOT_OWNER_PHONES` | Comma-separated owner phone numbers that may register a shop (`register-shop`, also reconnecting after a reset). Write them in international form, as the app sends them; spaces and dashes are ignored. A number in the local `0…` form never matches and is reported at startup. **Empty or unset closes registration in prod** (a warning at startup); any other number gets `409 registration_failed`. Salespersons need not be listed. The startup log shows how many numbers were read, masked to the last 3 digits. | `+233 24 412 3456,+233201234567` |
| `PORT` | HTTP port on 0.0.0.0, supplied by Cloud Run | `8080` |
| `LOG_LEVEL` | Application log threshold. INFO includes the per-sync measurement. | `INFO` |
| `HTTP_PROXY_FORWARDING` | Quarkus's own forwarded-header handling. Keep it off: it would take the left-most `X-Forwarded-For` entry, which the caller writes. The authentication limits do not use it (see `CLIENT_IP_FROM_RIGHT`). | `false` |
| `CLIENT_IP_FROM_RIGHT` | Which `X-Forwarded-For` entry, counted from the right, is the client address for the per-IP authentication limit. `1` is the last entry, the one Cloud Run's front end appends. The left-most entry is never used. Without the header, or with fewer entries, the socket address is used. | `1` |
| `LOG_CLIENT_IP_SOURCE` | `true` logs at INFO, at most once a minute, the address the limit used (masked to the last 3 characters) and how many `X-Forwarded-For` entries the request had. For the check below; turn it off afterwards. | `false` |
| `AUTH_RATE_LIMIT_WINDOW` | Sign-in attempt counting window | `PT15M` |
| `AUTH_RATE_LIMIT_PER_IP` | Authentication attempts per IP per window | `60` |
| `AUTH_RATE_LIMIT_PER_PHONE` | Authentication attempts per phone per window | `10` |
| `AUTH_REFRESH_GRACE` | Same-device refresh retry grace period | `PT120S` |
| `AUTH_RATE_LIMIT_STAFF_PER_SHOP` | Add-salesperson calls per shop per staff window (each hashes a PIN); over it `429 too_many_attempts` | `30` |
| `AUTH_RATE_LIMIT_STAFF_WINDOW` | Add-salesperson counting window | `PT1H` |
| `AUTH_HASH_CONCURRENCY` | Sign-in flows that hash a PIN or recovery code (600,000 iterations) at the same time on one instance. Keep it below the pool size (3), so sync always has a connection. | `2` |
| `AUTH_HASH_WAIT` | How long a sign-in waits for one of those places; then `503 busy` with `Retry-After: 2`, and nothing is changed | `PT2S` |
| `TZ` | Container time zone | `UTC` |
| `JAVA_OPTS` | Image JVM options. Defaults include a 32–256 MiB heap, Serial GC, first-tier compilation and UTC. | See Dockerfile |

The production pool uses `QUARKUS_DATASOURCE_JDBC_MIN_SIZE=0`, `QUARKUS_DATASOURCE_JDBC_MAX_SIZE=3`, `QUARKUS_DATASOURCE_JDBC_IDLE_REMOVAL_INTERVAL=1M`, `QUARKUS_DATASOURCE_JDBC_BACKGROUND_VALIDATION_INTERVAL=0` and `QUARKUS_DATASOURCE_JDBC_ENABLE_KEEP_ALIVE=false`. Keep these values for the pilot.

The production profile (`application-prod.properties`) stops reading any request body at 300 KB (`quarkus.http.limits.max-body-size=300K`). It counts the size after decompression, so a small gzip body that inflates is refused too. A push batch is at most 256 KB; the app's own limit answers `413 batch_too_large` between 256 and 300 KB.

## Response headers

Every answer carries `X-Content-Type-Options: nosniff`; every `/v1/auth/*` and `/v1/sync/*` answer, errors included, also carries `Cache-Control: no-store` (`SecurityHeaders`). `/v1/version` and the health probes are left cacheable. `Strict-Transport-Security` is left to the hosting: Cloud Run's front end serves HTTPS only.

If the first start after changing the URL fails with a certificate or host name error, check the URL's host is the Neon endpoint name from the connection string (not an IP), then fall back to `sslmode=require` for that deploy and report it.

## Lock and statement timeouts

So that no request can hold one of the 3 connections for long, give every connection `lock_timeout=4s` and `statement_timeout=8s`. Append them to `QUARKUS_DATASOURCE_JDBC_URL` as the `options` parameter (URL-encoded):

```
&options=-c%20lock_timeout%3D4s%20-c%20statement_timeout%3D8s
```

Check once after deploying: a query `SHOW lock_timeout` on the app's connection gives `4s`. If the pooled endpoint refuses the parameter at connect time (an error naming the `options` startup parameter), leave it out of the URL and set the same values on the role instead, once, from the Neon SQL editor:

```
ALTER ROLE pilot_app SET lock_timeout = '4s';
ALTER ROLE pilot_app SET statement_timeout = '8s';
```

The migrations at startup run with the same limits; a migration that rebuilds a large table may need a higher `statement_timeout` for that one deploy. A push no longer waits for another push of the same shop: it is answered `503 busy` with `Retry-After: 2` at once. A lock or statement timeout anywhere else ends that request with a 500, and the app retries as for any server error.

The production image binds `QUARKUS_HTTP_HOST=0.0.0.0`. Its build settings include `QUARKUS_HTTP_ENABLE_COMPRESSION=true`, `QUARKUS_HTTP_COMPRESS_MEDIA_TYPES=application/json` and `QUARKUS_DATASOURCE_HEALTH_ENABLED=false`. Use `/healthz/ready` for the startup probe and `/healthz/live` for liveness. Both can run while Neon sleeps.

## Check the client address once on Cloud Run

1. Deploy with `LOG_CLIENT_IP_SOURCE=true` (keep `HTTP_PROXY_FORWARDING=false`).
2. Sign in once from a phone (or `curl -X POST .../v1/auth/login` with any body), then wait a minute and do it again from another network.
3. In Logs Explorer, find the line `rate limit client address ***NNN from K X-Forwarded-For entries` and the request log entry of the same request. The last 3 characters must match the end of `httpRequest.remoteIp`. `K` is usually 1.
4. Send one request with a made-up header, for example `curl -H "X-Forwarded-For: 1.2.3.4" ...`. The logged address must still end like `httpRequest.remoteIp`, with `K` one higher. If instead it shows `****3.4`, the front end did not append the address: set `CLIENT_IP_FROM_RIGHT` to the position that matches and repeat.
5. Set `LOG_CLIENT_IP_SOURCE=false` again.

If startup reports a missing `mp.jwt.verify.publickey.location`, set `JWT_PUBLIC_KEY_LOCATION`. A missing `quarkus.datasource.jdbc.url` maps to `QUARKUS_DATASOURCE_JDBC_URL`.

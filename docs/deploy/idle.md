# Idle database activity before G2

At backend commit `35a70b8`, the application inherited these settings from Quarkus Agroal 3.40.1.2 and pgJDBC.

| Pool setting | Baseline |
| --- | --- |
| Initial, minimum and maximum size | No explicit initial size, minimum 0, maximum 50 |
| Idle removal | Scan every 5 minutes |
| Background validation | Every 2 minutes while idle connections exist. JDBC connection validation can contact PostgreSQL. |
| Validation on acquisition | Validate-on-borrow off, foreground validation interval unset |
| Validation SQL | Unset. The pool uses JDBC driver validation. |
| Keep-alive | Quarkus leaves the driver setting unset. PostgreSQL TCP keep-alive defaults to off. |
| Maximum lifetime | Unlimited |

Flyway checks migration history and runs outstanding migrations at startup. Hibernate schema management is disabled. Neither the sync startup observer nor the JWT key check queries PostgreSQL.

The configured health root is `/healthz`. The built-in datasource readiness check can acquire and validate a connection on every request to `/healthz/ready` or the aggregate `/healthz`. Regular infrastructure probes can therefore keep a database awake indefinitely. The liveness check at `/healthz/live` only reports process health.

There are no application database timers or scheduled jobs. Sign-in attempts occasionally clean expired rate-limit rows in the request transaction. Sync updates device activity during a request. Audit records are written in the transaction that caused them. Micrometer counters have no database exporter or periodic SQL flush.

## Production idle verification, 10 December 2026

The JDK 21 fast-jar ran in the foreground with the prod profile against an isolated PostgreSQL 18.7 database with `log_statement=all` and `log_parameter_max_length=0`. Liveness and readiness returned HTTP 200 without a datasource check. An authenticated sync pull returned gzipped JSON. The client then waited seven minutes before sending a second successful pull.

| PostgreSQL statement log (UTC) | Statements |
| --- | ---: |
| Startup through first pull, last statement at 13:25:13.454 | 54 |
| Idle window, 13:25:13.534 through 13:32:13.518 | 0 |
| Second pull, first statement at 13:32:13.567 | 8 |

A query to `pg_stat_activity` from the separate administration database also found zero connections for the idle app during the window.

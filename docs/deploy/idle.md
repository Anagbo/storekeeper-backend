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

# Cloud Run pilot

For the three-to-five-shop pilot, configure Cloud Run service scaling with minimum instances 0, maximum instances 2, and 512 MiB of memory per instance. The production JDBC pool allows three connections per instance, giving the two pilot instances at most six pooled database connections in total. Cloud Run can briefly exceed its configured instance count during replacement or a traffic spike. [Cloud Run scaling guarantees](https://docs.cloud.google.com/run/docs/about-instance-autoscaling#exceeding_maximum_instances)

The pilot has no app-wide rate limiter. Existing authentication attempt limits continue to protect sign-in and recovery. Revisit app-wide rate limiting when the pilot grows beyond about eight shops or opens any public sign-up.

Build the image from the repository root with `docker build -t storekeeper-api .`. To reuse a JDK 21 Maven fast-jar already built for production, use `docker buildx build --load --build-context packaged=./target/quarkus-app -t storekeeper-api .`. Configure the database, secret mounts and probes using the [production environment reference](env.md).

## Build notes (first deploy, 13 Dec 2026)

- The build uses Maven 3.9.9 from the JDK 21 image because the wrapper's Maven download fails checksum validation inside that image.
- The build stage creates `/home/default/app` and sets its owner and group to `185:185` so Maven can write there as user 185.
- For `gcloud run deploy --source`, grant the default Compute service account `roles/run.builder` on the project. Without the role, the build fails with HTTP 403 on `storage.objects.get`.
- Mount the JWT signing and verification keys and bind `QUARKUS_DATASOURCE_PASSWORD` from Secret Manager. The same service account needs `roles/secretmanager.secretAccessor` on those secrets.

## Measuring sync traffic

In Cloud Logging, filter the service's stdout on `jsonPayload.event="sync_call"`. Group by `jsonPayload.shopId` and day to count calls. Each line contains the endpoint, HTTP status, restore flag, elapsed milliseconds, request and response body bytes, and record counts. The byte counts measure application payloads before response compression and after request decompression. HTTP headers are excluded. For push, `recordsOut` counts accepted records. For pull, it counts returned events and things. A call rejected before shop authorization has a null shop ID.

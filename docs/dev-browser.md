# Calling the API from the app in a browser (CORS)

The app runs in a browser on another origin than the API, so the API allows it with CORS:
methods `GET`, `POST`, `OPTIONS`; request headers `Authorization`, `Content-Type`,
`Content-Encoding`; no exposed headers; no credentials (the access token is sent in the
`Authorization` header, never in a cookie).

Allowed origins come from `CORS_ORIGINS`, a comma-separated list of exact origins
(`scheme://host:port`, no path, no trailing slash):

| Profile | Default |
|---|---|
| dev (`mvnw quarkus:dev`) | `http://localhost:5173` (the Vite dev server) |
| test | `http://localhost:5173` (fixed; `CORS_ORIGINS` is ignored) |
| prod | empty: no cross-origin call is allowed until it is set |

## Testing on a phone over the LAN

1. Find the computer's LAN address, for example `192.168.1.20` (`ipconfig` on Windows).
2. Start the app's dev server so it listens on the LAN (Vite: `npm run dev -- --host`) and note
   its port, for example `5173`.
3. Start the API with the phone's origin added (dev mode already listens on the LAN).
   `CORS_ORIGINS` replaces the default, so keep `localhost` in the list if you also use the browser
   on the computer. Prefer setting it in the PowerShell window to an uncommitted
   `application.properties` line, which is easy to forget or commit by mistake.

   PowerShell:
   ```
   $env:CORS_ORIGINS = "http://localhost:5173,http://192.168.1.20:5173"
   ./mvnw quarkus:dev
   ```
   bash:
   ```
   CORS_ORIGINS=http://localhost:5173,http://192.168.1.20:5173 ./mvnw quarkus:dev
   ```
4. Point the app at `http://192.168.1.20:8080` and open `http://192.168.1.20:5173` on the phone.
   Allow port 8080 through the computer's firewall on private networks if the phone cannot reach it.

The origin must match exactly what the phone's browser shows in the address bar; a refused
preflight returns `403` with no `Access-Control-Allow-Origin` header.

In production set `CORS_ORIGINS` to the app's public origin(s), for example
`https://app.example.com`.

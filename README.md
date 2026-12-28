# Architecture A: Spring Cloud microservices

Working example of **Eureka + Spring Cloud Gateway + Spring Cloud LoadBalancer**.
Java 17, Spring Boot 3.5.16 and Spring Cloud 2025.0.3, with Maven BOM dependency management.
These versions follow the Boot 3.x context of this example. Spring Cloud 2025.0.x open source support ended June 30, 2026; evaluate a supported release train before production use.

| Module | Port(s) | Responsibility |
|---|---|---|
| config-server | 8762 | Central configuration for all five client applications |
| eureka-server | 8761 | Service registry and dashboard |
| api-gateway | 8080 | Path routing and client-side load balancing |
| student-service | 8081, 8082, 8083 | Student CRUD with JPA persistence |
| employee-service | 8091, 8092 optional | Employee CRUD with JPA persistence |
| college-service | 8101 | College CRUD with JPA persistence |

Each service registers its logical name and instance address. Gateway obtains available instances via the Eureka client and selects one with Spring Cloud LoadBalancer. Eureka is not in the business-request forwarding path. Each gateway process has its own load balancer and registry cache.

## Build

Install JDK 17+ and Maven 3.6.3+; ensure `JAVA_HOME` and PATH are set.

```sh
mvn clean verify
```

## Run (Windows, Linux or macOS)

Run each command in a separate terminal from the repository root. Start Config Server first and wait for http://localhost:8762/actuator/health, then Eureka and its dashboard at http://localhost:8761, then services and gateway. Run from the repository root so Config Server finds the external `configurations/` folder.

```sh
java -jar config-server/target/config-server.jar
java -jar eureka-server/target/eureka-server.jar
java -jar student-service/target/student-service.jar --server.port=8081
java -jar student-service/target/student-service.jar --server.port=8082
java -jar student-service/target/student-service.jar --server.port=8083
java -jar employee-service/target/employee-service.jar --server.port=8091
java -jar employee-service/target/employee-service.jar --server.port=8092
java -jar college-service/target/college-service.jar
java -jar api-gateway/target/api-gateway.jar
```

Wait until Eureka lists the instances as UP and gateway discovery caches refresh (often 30–90 seconds). Visit:

- http://localhost:8080/students/101
- http://localhost:8080/employees/101
- http://localhost:8080/colleges/101

Example response:

```json
{"id":101,"name":"Student 101"}
```

Records are read from a service-owned H2 database through Spring Data JPA. Development seeds record 101; unknown positive IDs return HTTP 404. Invalid or nonpositive IDs return HTTP 400.
Request the student URL in PowerShell:

```powershell
1..12 | ForEach-Object { Invoke-RestMethod http://localhost:8080/students/101 }
```

Business responses are identical across instances. The smoke test verifies distribution using
per-instance Actuator HTTP request counters.

The default selection is round-robin; it balances instance selections, not CPU usage or active request counts. Starting another instance needs no gateway route change.

## STS / Eclipse

Import **Existing Maven Projects**, select this root directory and import all modules. Use JDK 17+, Maven > Update Project, then Run As > Spring Boot App for each application. Duplicate the StudentServiceApplication run configuration and add `--server.port=8082` or `--server.port=8083` under Program arguments. Use separate run configurations for each instance.

## Configuration

Client bootstrap settings (application name, profile, Config Server URL) remain in each module's `src/main/resources/application.properties`. Service ports, discovery settings, gateway routes and shared settings are now in the external `configurations/` folder. Gateway uses the release-specific prefix `spring.cloud.gateway.server.webflux.routes` and the reactive `spring-cloud-starter-gateway-server-webflux` starter. Do not add `spring-boot-starter-web` to the reactive gateway.

Routes use `lb://student-service`, `lb://employee-service`, and `lb://college-service`; there are no backend instance addresses in route configuration. Explicit routes keep the public API controlled; discovery-locator automatic routes are not enabled. Incoming paths are preserved.

`EUREKA_URL` overrides the registry URL. The default `eureka.instance.hostname=localhost` is for a single-machine demo; for VMs/containers, override it with a reachable hostname or configure `prefer-ip-address=true` with the correct IP. `localhost` in a container points to that container. Instance IDs combine service name and port; customize IDs when several hosts share a port.

Actuator exposes health/info/metrics, with liveness/readiness probes and JVM/HTTP metrics. Gateway outbound connect timeout is 3 seconds and response timeout is 5 seconds. No automatic retry is configured.

## Centralized configuration

Config Server uses the native filesystem backend, serving files from `configurations/` in this checkout. Configuration changes are tracked in Git, but the server reads the local checkout, not GitHub directly. Pull updates on the Config Server host before using them.

- `application.properties`: shared client settings.
- `<service>.properties`: service-specific defaults.
- `<service>-dev.properties` and `<service>-prod.properties`: profile overrides for all five clients, including Eureka and Gateway.

`dev` is the default client profile; use `--spring.profiles.active=prod` or `APP_PROFILE=prod` to select production overrides. The prod files are demonstration overlays, not production-hardened infrastructure configuration. Config Server uses its own `native` profile and local bootstrap configuration, avoiding a circular dependency.

Inspect the served configuration at http://localhost:8762/student-service/dev or http://localhost:8762/api-gateway/prod. The required `spring.config.import=configserver:...` makes client startup fail if Config Server is unavailable. `CONFIG_SERVER_URL` overrides its URL. Config Server does not register with Eureka; clients reach it directly, so startup order is Config Server → Eureka → business services/Gateway.

To run Config Server from another working directory, specify an absolute folder URI:

```sh
java -jar config-server/target/config-server.jar --spring.cloud.config.server.native.search-locations=file:/absolute/path/configurations/
```

For Windows use `file:///C:/projects/Spring-boot-application-/configurations/` (quote the argument if the path contains spaces). The `CONFIG_LOCATION` environment variable accepts the same URI. In STS, set Config Server's working directory to the repository root or pass this search-locations argument.

Edit central properties and restart affected clients to apply updates. Automatic refresh and Spring Cloud Bus are not configured. Command-line arguments such as `--server.port=8082` still override remote values. Controller unit tests disable Config Client to remain independent of external servers; the integration test uses the real server.

Keep Config Server private and add authentication/TLS before deployment: its endpoints expose configuration. No credentials or secrets are committed. For high availability, use a reliable shared configuration backend across Config Server instances.

## Tests

`mvn clean verify` runs the nine MVC response-contract/invalid-ID tests and then the Java end-to-end smoke test in the `integration-tests` module. Maven Failsafe executes `ArchitectureASmokeIT` after the application JARs are packaged. Python is not required.

Stop all manually started demo apps before running:

```sh
mvn clean verify
```

The Java test first starts Config Server, verifies dev/prod configuration for every client, and checks that Student Service consumes the remote profile marker. It uses `ProcessBuilder` to launch Eureka, three student instances, employee, college and gateway. Java 17 `HttpClient` sends actual HTTP requests; Jackson reads JSON and JUnit checks the responses. It waits for discovery, verifies all three gateway routes, and asserts that 12 sequential student requests reach each of three stable instances four times. It stops its own processes even after a failure and keeps application logs under `integration-tests/target/smoke-logs`.

Requires ports 8762, 8761, 8080–8083, 8091, 8101, 8180, 8181, 8191 and 8201 free and approximately 6 GB free RAM (including production documentation checks). Run the Maven command from the repository root. To build and run only unit tests without starting the full architecture:

```sh
mvn clean verify -DskipITs
```

GitHub Actions runs the same Java/Maven test flow and uploads test reports and application logs, including when verification fails.

## Failure behavior and production scope

Stop one student instance and repeat requests. Graceful shutdown deregisters; crashes require lease expiration and cache refresh. During convergence requests may fail. Eureka self-preservation may retain stale registrations; load balancing does not promise immediate failover. No retry, circuit breaker, authentication, TLS or production HA is included in this learning example. When no instance is available, gateway normally returns HTTP 503. Unknown routes return HTTP 404.

For production, configure registry and gateway redundancy, reachable addresses, authentication/authorization, TLS, observability and resilience appropriate to the API. Keep backend access controlled. Never blindly retry non-idempotent writes.

References: [Spring Cloud compatibility](https://spring.io/projects/spring-cloud), [2025.0.3 release and lifecycle](https://spring.io/blog/2026/06/11/spring-cloud-2025-0-3-aka-northfields-has-been-released/), [Gateway 4.3 docs](https://docs.spring.io/spring-cloud-gateway/reference/4.3/).

## Observability without extra software

This branch (`actuator-only-no-external-tools`) requires only Java 17+ and Maven to build/test. The main branch retains the complete external observability stack. No Docker, Prometheus, Grafana, Tempo, Loki, Alloy or Alertmanager is needed here. OpenAPI/Swagger UI remains available in dev.

All six applications retain Spring Boot Actuator and its built-in Micrometer metrics. Use a browser or an HTTP client to inspect, for example:

- http://localhost:8081/actuator/health
- http://localhost:8081/actuator/health/liveness
- http://localhost:8081/actuator/health/readiness
- http://localhost:8081/actuator/metrics
- http://localhost:8081/actuator/metrics/jvm.memory.used
- http://localhost:8081/actuator/metrics/http.server.requests

HTTP request metrics appear after requests have been processed. To inspect a particular route, use `/actuator/metrics/http.server.requests?tag=uri:/students/{id}` (encode braces when using a strict HTTP client). The metrics endpoint exposes current process measurements, not persistent historical charts; measurements reset when that JVM restarts.

Structured JSON console/file logging remains enabled. Local files are written to `logs/<application>-<port>.log`, rotate at 10 MB, and have bounded retention. Run from the repository root or set `LOG_DIRECTORY`. Micrometer Tracing with the OpenTelemetry bridge generates trace/span IDs and correlates logs within active request contexts. There is no central log server, trace export, dashboard or automatic alert notification in this branch. Startup/background logs may have no tracing IDs.

The Prometheus registry and OpenTelemetry exporter have been removed, along with backend configuration and Docker-based CI steps. `/actuator/prometheus` is unavailable. Java integration tests verify health/metrics on all eight demo instances, discovery/load balancing, Swagger UI and prod documentation shutdown; they need no external backends. Keep Actuator endpoints private in shared environments.

## OpenAPI documentation and Swagger UI

The business services use `springdoc-openapi-starter-webmvc-ui`; reactive Gateway uses `springdoc-openapi-starter-webflux-ui`. Version 2.8.17 is managed in the parent POM for Spring Boot 3.5 compatibility. Infrastructure services (Config Server and Eureka) expose health/metrics rather than business Swagger endpoints.

With the default `dev` profile, start Config Server, Eureka, services and Gateway, then open **http://localhost:8080/swagger-ui.html**. Select Student, Employee or College Service in the definition dropdown, expand the GET operation, choose **Try it out**, enter `101`, and click **Execute**. Requests go through Gateway; responses contain only business fields. Enter `0` or a nonnumeric ID to test HTTP 400. The endpoints read persisted records; an unknown positive ID returns HTTP 404. Use POST to create a record, PUT to change it, and DELETE to remove it.

| Service | Direct Swagger UI | Direct OpenAPI JSON | OpenAPI through Gateway |
|---|---|---|---|
| Student | http://localhost:8081/swagger-ui.html | http://localhost:8081/v3/api-docs | http://localhost:8080/openapi/students |
| Employee | http://localhost:8091/swagger-ui.html | http://localhost:8091/v3/api-docs | http://localhost:8080/openapi/employees |
| College | http://localhost:8101/swagger-ui.html | http://localhost:8101/v3/api-docs | http://localhost:8080/openapi/colleges |

Gateway presents three definitions rather than merging their contracts. Dev-only load-balanced documentation routes rewrite `/openapi/<service>` to the selected service's `/v3/api-docs`. Relative OpenAPI server URL `/` makes Try it out use the current browser origin, so direct UI calls the service and Gateway UI calls Gateway without adding CORS configuration.

Contracts describe CRUD operations, request/response models, and lookup HTTP 200/400/404 responses. Swagger UI enables manual interactive API calls; it does not replace automated tests. Maven verification checks contracts, UI pages, Gateway aggregation, invalid-ID responses and documentation shutdown with real `prod` applications.

For `prod` (and profiles other than explicitly enabled `dev`), API-docs and UI are disabled by default. Gateway documentation routes are configured only in the dev overlay. Start every client with the intended profile, e.g. `--spring.profiles.active=prod`; mixing dev clients with a prod Gateway can still leave direct dev service documentation accessible. No authentication is added by Swagger itself. Keep dev services private; if security is added later, configure documentation access according to the chosen authentication policy.

## Global API exception handling

Student, Employee and College use `@RestControllerAdvice` based on Spring MVC's `ResponseEntityExceptionHandler`. Gateway uses a reactive `ErrorWebExceptionHandler` because routing/filter errors occur outside MVC controllers. Both produce `application/json`:

```json
{"timestamp":"2026-10-14T10:00:00Z","status":400,"error":"Bad Request","code":"INVALID_REQUEST","message":"Invalid request. Check the parameters and request body.","path":"/students/0","errorId":"d64f0f97-4a1e-45b7-81a0-5731286811e1"}
```

Framework statuses and headers (such as `Allow` for HTTP 405) are retained. Invalid IDs, type mismatches, malformed bodies and MVC validation errors produce safe 400 responses. Missing endpoints return 404; unexpected failures return 500. Gateway connection failures return 503 and timeouts return 504; an explicit framework status takes precedence. Responses already committed cannot be rewritten. Downstream error responses pass through Gateway without creating a second error ID.

Clients should use HTTP status and `code`; use `errorId` when reporting an incident. Messages never include exception text, stack traces, payloads or query strings. Server errors log errorId/status/exception type, without sensitive exception messages. Extend the advice with deliberate business-exception mappings when adding new use cases; do not turn every business exception into HTTP 400. Infrastructure management APIs retain their framework behavior.

OpenAPI documents the 400/500 error contract. Tests cover validation errors, malformed JSON, status preservation, protocol headers, sanitized unexpected failures, Gateway connection/timeout failures and committed responses. The Java integration test also verifies error bodies through real Gateway/service instances.

## Shared outbound HTTP client

The MVC services depend on [`common-http-client`](common-http-client/README.md). See its guide for separate provider configurations, typed responses, authentication extensions and test commands.


## JPA persistence and MapStruct

Student, Employee, and College now have the same layered structure:

`Controller -> Service -> JpaRepository -> H2`

Each service owns its entity/table and database. `StudentEntity` (and equivalents) is the JPA type;
`StudentModel` is an immutable application model; `StudentRequest` validates write payloads.
`StudentMapper` uses MapStruct 1.6.3 to generate the entity/model mapping at compile time.
Entities are never returned to HTTP clients. GET, POST, and PUT responses contain only `id` and
`name`. Service identity, instance port, and configuration profile are not returned in business
response bodies or moved into headers. Constructors inject dependencies for unit testing.

### Database and instances

The default H2 **file database** retains records across restarts under `./data/` when applications
are launched from the repository root. Each service and profile has a separate file:
`student-dev`, `employee-dev`, `college-dev` (and corresponding prod files).
`AUTO_SERVER=TRUE` lets local JVM instances of the same service/profile share the same database file.
Use the same working directory for these instances. If the local hostname resolves to an
unreachable address, add JVM option `-Dh2.bindAddress=127.0.0.1` (before `-jar`, or in IDE VM arguments)
to each service instance so the automatic H2 server uses loopback. H2 coordinates the local file server; this is
a development setup, not a database topology for multiple hosts. For multiple machines use a shared
server database, its JDBC driver, and an appropriate `DB_URL` per service.

Override `DB_URL`, `DB_USERNAME`, and `DB_PASSWORD` separately in each service process as needed.
`spring.jpa.hibernate.ddl-auto=update` is a local convenience; production requires managed schema
migrations and appropriate credentials/database configuration. `spring.jpa.open-in-view=false`.
Do not commit database files; `.gitignore` excludes them.

The `dev` profile enables optional fixture ID 101. Generated IDs start at 1000 to keep fixtures
separate. Startup inserts the fixture only if absent and preserves existing values.
`app.demo-data.enabled=false` disables it (default for prod). A deleted development fixture will
be recreated on the next startup while seeding remains enabled.

### CRUD through Gateway

Replace `students` with `employees` or `colleges` for the other services.

| Method | Path | Result |
|---|---|---|
| POST | `/students` | Create; HTTP 201 with Location header |
| GET | `/students/{id}` | Read; HTTP 200 or 404 |
| PUT | `/students/{id}` | Replace name; HTTP 200 or 404 |
| DELETE | `/students/{id}` | Delete; HTTP 204 or 404 |

POST/PUT JSON example: `{"name":"Chetan"}`. Name must be nonblank and at most 100 characters.
IDs are server-generated. Use the POST response ID for subsequent requests.
Malformed JSON, invalid names, and invalid IDs return the existing safe HTTP 400 error contract.
Concurrent writes currently use last-commit-wins semantics; optimistic locking is not enabled.

### Tests

Run from the repository root with JDK 17 and Maven:

```shell
mvn clean test
mvn clean verify
```

`test` runs JUnit/Mockito service tests, generated MapStruct tests, MVC slice tests and existing
error-handler tests. `verify` also runs each service's `*PersistenceIT` with a real HTTP server,
real generated mapper, repository and isolated in-memory H2. These check committed create/read/
update/delete across separate requests, missing records, and validation without writes.
The architecture smoke test starts real JVMs and verifies discovery and round-robin load balancing
using per-instance Actuator HTTP request-count deltas (12 gateway calls, four per instance),
Actuator, error contracts and Swagger/profile behavior; its H2 databases are isolated per process
and seed 101 in both tested profiles, so it does not modify local persistent files.

Integration tests run through Maven Failsafe. Reports are in each module's `target/failsafe-reports`;
unit reports are in `target/surefire-reports`. GitHub Actions runs `mvn -B clean verify`.
Service tests use Mockito's subclass mock maker (configured in test resources), avoiding runtime JVM self-attachment. Dependencies mocked here are interfaces or nonfinal classes.
No Spring JDBC implementation is added; persistence uses Spring Data JPA/Hibernate.


Business-response contract tests inspect raw JSON for GET/POST/PUT and require exactly `id` and
`name`, so extra deployment metadata cannot pass unnoticed through model deserialization.
The smoke test verifies profile configuration via Config Server and development/production
Swagger behavior. Instance selection is checked through Actuator measurements instead of API
payload fields. No instance/profile headers or diagnostic business endpoints are introduced.

### Local request tracing

All six applications include `micrometer-tracing-bridge-otel`; no collector, backend, agent,
or additional installation is needed. W3C `traceparent` propagates through Gateway to services.
Gateway enables HTTP client observation and automatic Reactor context propagation. Each operation
has its own span ID while the request journey shares a trace ID. Existing JSON console/file logs
include `traceId` and `spanId` from MDC when a tracing context is active. Business response bodies
remain unchanged. Existing exception-handler logs also receive the active tracing IDs.

Sampling defaults to 100% for this demo; override `TRACE_SAMPLING_PROBABILITY` if needed.
Sampling controls span recording, not which application log statements execute.
Search across `logs/*.log` for a trace ID. In Windows Command Prompt:

```bat
findstr /s /c:"YOUR_TRACE_ID" logs\*.log
```

Injected Boot `RestClient.Builder` instances retain tracing in `common-http-client`;
pass that builder to `ApiClientFactory.create`, rather than using `RestClient.builder()`.
Custom executors/asynchronous work need explicit context propagation. This setup does not
instrument every Java method or database query or store complete trace timelines.
The smoke test checks W3C propagation, generated IDs, separate requests, and JSON log correlation.

### Smoke-test startup on slower machines

`mvn clean verify` starts Config Server, Eureka, each Student instance, Employee,
College and Gateway sequentially. Each JVM must report `UP` at
`/actuator/health/readiness` before the next starts; Gateway readiness is checked
before route discovery. Production-profile instances use the same startup checks.
This reduces simultaneous startup load, although already-started JVMs remain running.
Stop manually started demo applications before running the test.

Each application gets a 600-second startup allowance. Discovery, metrics and log
checks retain a separate 180-second allowance. Override either from Command Prompt:

```bat
mvn clean verify -Dsmoke.startup.timeout.seconds=900 -Dsmoke.check.timeout.seconds=300
```

Both settings require positive whole seconds. A longer timeout accommodates slow
startup; it does not resolve a hung application. Startup progress prints the module,
port and log path. Failures identify the awaited application, elapsed allowance,
last connection/HTTP failure, and launched process details. Logs remain in
`integration-tests/target/smoke-logs` after cleanup; copy them before `mvn clean`.

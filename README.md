# katalog-manager-api

CAP Java + Spring Boot 3.5 admin/write surface for the zaentrum catalog.
Exposes the Fiori-facing OData v4 service plus a service-to-service REST
controller for sibling zaentrum services.

## Status

Scaffold. Core write paths land in a later phase; the REST controller under
`/svc/v1/*` is currently a stub.

## Architecture

- Kafka event-driven dispatch for catalog change events.
- Catalog read/write split — this repo is the **write** half; read-only
  consumers use `katalog-api`.
- Acquisition (`acquire`) and subtitles (`subtitles`) write through the REST
  controller in this repo.

## Local development

```bash
./mvnw spring-boot:run
```

The CAP OData v4 service lives at `/odata/v4/katalog-admin/*`.
Service-to-service REST endpoints live under `/svc/v1/*` (see
`KatalogManagerRestController`).

## Build the container

```bash
docker build -t zaentrum/katalog-manager-api .
```

Build and push the image to your own registry and update the image reference
in the `k8s/` manifests for your environment.

## Layout

```
db/data-model.cds                 # CDS data model
db/migrations/                    # Flyway SQL migrations
srv/katalog-service.cds           # CAP service definition
src/main/java/com/nalet/katalog/  # Spring Boot handlers, REST controllers, enrichment, scanner
src/main/resources/               # application.yaml, generated edmx, schema SQL
k8s/                              # Deployment, Service, ServiceAccount, ServiceMonitor, GrafanaDashboard
Dockerfile
pom.xml
```

## License

[MPL-2.0](LICENSE).

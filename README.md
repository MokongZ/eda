# EDA — Engineering Data Acquisition

A generic, multi-source **Engineering Data Acquisition (EDA)** engine built with Java 17 and Spring Boot 3.3.

EDA decouples external engineering tool integration from change detection and downstream delivery via an **Immutable Snapshot + Streaming Snapshot Diff** architecture. Plug in any external system (DOORS, Polarion, Teamcenter, Jira, PLM/ALM tools) by implementing a single `DataSourceConnector` SPI or pushing standard JSON snapshot bundles to `/api/drop`.

## Architecture

```text
  Scheduled / Manual / Drop Trigger
                 │
                 ▼
       AcquisitionService  ──▶  acquisition_request (audit)
                 │
                 ▼
        ExtractionService  ──▶  extraction_run + extraction_checkpoint (optimistic lock)
                 │
     ┌───────────┴───────────┐
     ▼                       ▼
DataSourceConnector SPI    SnapshotStore (content-addressed, SHA-256)
  ├─ LocalDropConnector       └─ metadata.json + part_*.json
  └─ Your custom connectors
                             │
                             ▼
                   SnapshotDiffDetector
              (streaming merge by containerKey + externalId)
                             │
                             ▼
                  external_change + DeliveryPort SPI
```

### Core Guarantees
- **Content-addressed immutable snapshots**: identical snapshots are deduplicated; modified content with the same `batchId` gets a derived `batchId-<hash>` without overwriting history.
- **Integrity gate**: `recordCount` in `metadata.json` must match actual parsed records (`422 Unprocessable Entity` otherwise).
- **Streaming two-pointer diff**: compares `(containerKey, externalId)` in deterministic order using canonical SHA-256 (`ContentHasher`), excluding volatile timestamps.
- **Safe checkpointing & replay**: checkpoints only advance on `SUCCEEDED`; failed runs with an ingested snapshot can be replayed via `POST /api/extractions/{id}/replay` without re-querying the source system.
- **Re-baselining**: deleting a historical snapshot unbinds checkpoints and re-baselines cleanly on the next run (zero false `CREATE` floods).

## Quick Start

### Prerequisites
- Java 17+
- Maven 3.8+

### Run Locally (H2 embedded, zero setup)

```bash
mvn spring-boot:run
```

### Run with PostgreSQL

```bash
EDA_DB_URL="jdbc:postgresql://127.0.0.1:5432/eda" \
EDA_DB_DRIVER=org.postgresql.Driver \
EDA_DB_USER=postgres \
EDA_DB_PASSWORD=your_password \
  mvn spring-boot:run
```

### Run Tests

```bash
mvn test
```

## REST API

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/api/extractions` | Submit an asynchronous extraction run (`202 Accepted`) |
| `GET` | `/api/extractions` | List recent extraction runs |
| `GET` | `/api/extractions/{id}` | Query run status and diff statistics |
| `POST` | `/api/extractions/{id}/replay` | Replay a failed run from its stored snapshot |
| `GET` | `/api/extractions/{id}/changes` | List `CREATE` / `UPDATE` / `DELETE` changes detected in a run |
| `POST` | `/api/acquisitions` | Manually trigger acquisition (same code path as scheduler) |
| `GET` | `/api/acquisitions` | Audit log of scheduled and manual acquisition attempts |
| `POST` | `/api/drop` | Upload a snapshot `.zip` bundle (zip-slip protected + auto-extract) |
| `GET` | `/api/snapshots` | List cataloged snapshots |
| `GET` | `/api/snapshots/{id}` | Get snapshot metadata |
| `DELETE` | `/api/snapshots/{id}` | Delete snapshot files, catalog row, and unbind checkpoints |

## Implementing a Custom Connector

Register any Spring `@Component` implementing `com.eda.connector.DataSourceConnector`:

```java
@Component
public class MyToolConnector implements DataSourceConnector {
    @Override public String dataSourceId() { return "my-tool-prod"; }
    @Override public String sourceSystem() { return "my-tool"; }
    @Override public AccessMode accessMode() { return AccessMode.API; }

    @Override
    public ExtractionTask startExtraction(ExtractionRequest request, long runId) {
        // Fetch resources from your external system and write them with SnapshotRawWriter.write(...)
    }
    // ...
}
```

Spring automatically registers your bean into `DataSourceConnectorRegistry`.

## Database Schema (5 Core Tables)

Defined in `src/main/resources/db/schema.sql` (idempotent, PostgreSQL 15+ and H2 PG mode compatible):
1. `extraction_run` — Run lifecycle state machine and change counts
2. `snapshot` — Immutable snapshot catalog and content checksums
3. `extraction_checkpoint` — Per-`(data_source_id, scope_key, access_mode)` baseline & concurrency lock
4. `external_change` — Audited resource/relation change stream
5. `acquisition_request` — Scheduled/manual trigger audit log

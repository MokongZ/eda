# EDA — Engineering Data Acquisition

EDA is a Java 17 / Spring Boot 3.3 modular, vendor-independent data acquisition and reliable delivery platform. It does not edit or write back to source systems. Sources and delivery targets are pluggable; specific vendor SDKs are optional integrations.

**Current application release status: offline fixture implementation / production disabled.** This revision implements a durable, scope-bound file acquisition → immutable snapshot → independent resource/relation diff → bounded change staging → transactional receiver fixture → checkpoint pipeline. It also defines the authoritative read-only source and typed value contracts. No actual DOORS 9.6 DXL/OSLC adapter or AirEdge InternalDataReceiver/DataObjectFramework receiver has been verified or enabled. LoggingDelivery is the explicit offline fixture marker; the fixture database receiver provides its own idempotent transaction ledger, not real business writes.

Design baseline: [EDA V5 R3 design](https://chatgpt.com/space/page_48cd944eb3c88191b791e7917dfe4eff). The design passed independent Review before implementation. See [packaged design](docs/EDA-V5-R3-design.md) and the [validation and review record](docs/VALIDATION-STATUS.md). Real system acceptance and full build tests are separate gates below. The [P5 platform direction](docs/EDA-V5-P5-PLATFORM-ACCEPTANCE.md) supersedes the vendor-specific acceptance prerequisite of historical R3. See [P5 validation](docs/VALIDATION-P5.md) and [reference runners](reference/README.md).

**Historical P6 productization checkpoint (base 6b1df8f5):** see [P6 application integration and P7–P13 roadmap](docs/EDA-V5-P6-PRODUCTIZATION.md). Optional v2 reference Spring endpoints and durable request reservation are implemented, default disabled; actual Java17 Maven, PostgreSQL and Spring HTTP acceptance remain unverified. Do not enable on a real business database.

**Latest P6–P13 productization checkpoint:** [scope, implementation, guarded local verification and open acceptance gates](docs/EDA-V5-P7-P13-CHECKPOINT.md). Default-disabled managed registry, metadata and mapping services, reference UI, pure association/task/quality modules. Real full Java17/Maven, PostgreSQL, browser and remaining end-to-end productization gates are not verified. Do not treat this as production release.

**Stage 1 architecture realignment (unified control plane & Vue 3 console):** see [Stage 1 architecture specification](docs/STAGE-1-ARCHITECTURE.md) and [Gate 13 local hardening & PG verification](docs/GATE-13-HARDENING.md). Introduces `/api/control/**` (`PipelineCenter`), `ExecutionPort` unifying `drop` and `platform-v2` while preserving checkpoint isolation, and the Vue 3 + TypeScript console (`frontend/` → `/console/index.html`) under strict CSP.

**Stage 2 no-code ERP + PLM MVP:** see [Stage 2 MVP specification](docs/STAGE-2-MVP.md). Adds opt-in (`eda.mvp.enabled=true`) allowlisted `POSTGRES_JDBC` and `REST_JSON` connectors, live connection testing, metadata discovery, visual business models and field mapping (`LowCodeMappingV1` with dictionary/constants), canonical record storage, cross-system `BusinessAssociation` materialization, `BusinessTaskOccurrence`-backed interval scheduling, and dual-scope-authorized `/api/data/**` query APIs. Production remains disabled by default until Stage 3–5 enterprise gates complete.

## Architecture and semantics

```text
Authenticated request / configured scheduler / validated Drop ZIP
  -> durable run + frozen plan + per-lane acceptance order
  -> exact bound file extraction (offline fixture)
  -> validated private staging + immutable snapshot publication
  -> closable sorted resource cursors and two-pointer diff
  -> independent resource/relationship change records, bounded DB staging
  -> immutable batch digest manifest and receiver claim/apply/finish
  -> receiver final receipt + atomic EDA checkpoint/sequence/run success
```

- Lane key is (source instance, stable scope, delivery target). The offline target is fixed at `offline-fixture-v1`; target provenance is persisted in plan/lane/acquisition metadata. Unknown historical ownership is denied rather than attributed to the fixture.

- Per-lane durable FIFO acceptance and a single unresolved logical batch. Attempt epoch/lease fences stale workers; retry retains the logical batch and expected digest manifest. Nonterminal expired attempts are recoverable. No next batch passes an unresolved batch.

- Receiver terminal outcomes consume the sequence (FINISHED or ABORTED); only FINISHED advances the successful snapshot/cursor baseline. Local run, lane sequence, receipt and checkpoint update atomically. Receiver result uncertainty is reconciled from immutable receipt.

- Fixture v1 complete inputs are used for snapshot comparisons. The requested INCREMENTAL mode, once initialized, compares two full snapshots; it is not a verified upstream delta cursor. Missing/invalid baseline fails closed instead of silent all-CREATE. Only a trusted future source capability/coverage contract may enable authoritative FULL/DELTA.

- Snapshot ID is an opaque `snap-<sha256>`, not the user batch ID. Digest binds source/scope and exact bytes plus canonical hash version; staging validates strict JSON/counts and identity before atomic publication. Existing hash/source proof is checked on read. Old or missing proof requires explicit migration/rebaseline.

- Resource identity within a source/range is (containerKey, externalId, resourceType). Link identity includes stable link ID where available, direction, type and stable endpoint; duplicate link IDs within one owner observation or ambiguous tuple duplicates are rejected. IN/OUT observations from different owners remain distinct; a real ACL must define canonical business-edge mapping, not blindly double-write. Statistics count **change events**, including independent RESOURCE and RELATION CREATE/UPDATE/DELETE. V1 preserves string attributes; authoritative typed values and absence/null semantics belong to the v2 contract, not silently coerced into v1.

- Staging pages are ordered by resource upsert, link delete, link upsert, resource delete, then row ID. Real source parent/child ordering, source relation completeness and actual receiver graph semantics remain acceptance gates.

- Sort fan-in 16; byte/token-bounded record, 32 MiB/4096-row chunks, staged change batches ≤500 and ≤4 MiB; digest manifest bounded. Quota failure removes only unarmed partial changes; no successful baseline advance. No demonstrated million-record benchmark yet.

## Local build and isolated fixture run

Prerequisites: JDK 17+ and Maven 3.8+; ordinary authorized Maven dependency access. PostgreSQL is the candidate production metadata store; local integration tests default to H2 compatibility mode.

```bash
mvn --version
mvn -B -ntp test
mvn -B -ntp package
```

Default runtime is not a deployed acquisition service. HTTP binds to loopback by default and authentication denies all principals until configured. Fixture mode is disabled. To run an isolated local fixture, choose a throwaway H2 DB and dedicated directories; do not point it at business-source exports or an existing production volume.

Create a private external YAML configuration (restrict local permissions; do not commit). Store a SHA-256 hex digest of a long secret bearer token generated and kept by the operator; only the digest is configured. Replace every placeholder before startup.

```yaml
server:
  address: 127.0.0.1
  port: 8090
spring:
  datasource:
    url: "jdbc:h2:file:./fixture-db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH"
    driver-class-name: org.h2.Driver
    username: sa
    password: ""
eda:
  fixture-mode: true
  fixture-queue-auto: true
  security:
    allow-test-fixture: false
    tokens:
      - principal-id: local-fixture-operator
        sha256: "<64 lowercase hex token digest>"
        roles: [OBSERVER, INGESTOR, OPERATOR, MAINTAINER]
        grants:
          - source: local-drop
            scope: DEMO
            target: offline-fixture-v1
  snapshot:
    drop-dir: ./fixture-drop
    store-dir: ./fixture-snapshots
  schedule:
    enabled: false
  change-stage:
    max-rows: 50000000
    max-bytes: 2147483648
    max-batches: 100000
```

```bash
java -jar target/eda-0.1.0-SNAPSHOT.jar --spring.config.additional-location=file:/path/to/private-local.yml
```

The only real source in this runtime is LocalDropConnector and its receiver acts only on local fixture event receipts. Other connector/delivery types are refused even with fixture mode on. Plain HTTP is allowed only for authenticated loopback fixture requests; otherwise transport must be secure. The isolated Spring test profile may explicitly enable a synthetic test principal; never run that profile on sensitive or shared data. Do not bind externally, set wildcard grants or publish any real endpoint without a separate security/deployment review.

## DOORS export compatibility (isolated fixture only)

The repository includes a strict read-only GBK TSV converter derived from the authorized doors-demo format. See [DOORS DXL fixture conversion](docs/doors-dxl-fixture.md). The converter refuses incomplete or ambiguous relation identity and does not establish authoritative FULL completion; it is not a live DOORS or AirEdge adapter.

## Example non-sensitive fixture

Bundle ZIP contains exactly one top-level `snapshot_*` folder. The `metadata.json` and contiguous `part_N.json` array files are the v1 fixture contract.

```json
{"schemaVersion":1,"batchId":"fixture-a","scopeKey":"DEMO","partCount":1,"recordCount":1}
```

```json
[{"containerKey":"example-container","externalId":"example-1","resourceType":"Record","title":"Demo","content":"first value","deleted":false,"attributes":{"category":"sample"},"relations":[]}]
```

Zip the single folder (e.g. `snapshot_demo/metadata.json` and `snapshot_demo/part_0.json`). Set the token in your local shell without embedding it in the artifact or command history as appropriate for your environment.

```bash
curl -fsS -H "Authorization: Bearer $EDA_TOKEN" -F file=@fixture-a.zip http://127.0.0.1:8090/api/drop
curl -fsS -H "Authorization: Bearer $EDA_TOKEN" http://127.0.0.1:8090/api/extractions
```

Upload response contains opaque bundleRef, validated file count and the queued runId if auto-extract is enabled. A second ZIP of the same scope with a different valid batch is durably accepted, not dropped when the first run is busy. Read the two run states and audit pages. With a first snapshot of one resource, then a second of the same resource with changed content, expect one CREATE then one UPDATE; third identical snapshot yields zero changes. Failing a source acquisition before snapshot commit can be retried or safely aborted through its pending batch; failed authoritative/real-source operations are not supported here.

## REST API and authorization

| Method / path | Role | Behavior |
|---|---|---|
| POST /api/extractions | INGESTOR | Queue manual fixture run; optional Idempotency-Key |
| GET /api/extractions | OBSERVER | Recent allowed runs only; each resource ownership checked |
| GET /api/extractions/{id} | OBSERVER | State and statistics; cross-scope/target or unknown provenance denied |
| POST /api/extractions/{id}/retry or /replay | OPERATOR | Retry same failed logical run; no snapshot means same frozen plan path |
| POST /api/extractions/{id}/abort | OPERATOR | Abort failed run only with deterministic receiver terminal proof; uncertain/partial effects require reconciliation |
| GET /api/extractions/{id}/changes?afterPhase=-1&afterId=0&limit=100 | OBSERVER | Successful finalized audit, max 500, exclusive cursor headers X-Next-Change-Phase and X-Next-Change-Id |
| POST /api/acquisitions | INGESTOR | Manual trigger, same configured source/scope policy; scheduled triggers distinguish skipped/busy |
| GET /api/acquisitions | OBSERVER | Filter explicit target and linked run ownership |
| POST /api/drop | INGESTOR | Check any source/target grant before unpacking, verify actual manifest scope and strict fixture data before publish; one bundle per POST |
| GET /api/drop | OBSERVER | Only permitted bundle refs tied to valid plans; no filesystem path disclosure |
| GET /api/snapshots and /api/snapshots/{id} | OBSERVER | Catalog data only, owning run validates scope and target |
| DELETE /api/snapshots/{id} | MAINTAINER | Only unreferenced permitted snapshot; refuses any run/baseline reference |

Every incoming HTTP path is authenticated. An admitted principal needs the role and explicit source/scope/target grant. An unknown or unapproved object's target is not assumed. Errors use public codes, do not expose raw SQL, credentials, available sources or filesystem paths. List filtering is safe but a page of latest global records may contain fewer authorized results; per-grant pagination optimization remains deferred.

**HTTP idempotency boundary:** `POST /api/extractions` supports stable client Idempotency-Key scoped by authenticated principal, operation and durable lane, with request-body digest checked under FIFO lock. Same scope/key/body returns the same service UUID-associated run; same scope/key with different body returns 409; a different principal or lane is independent. `retry/replay/abort` are bound to run identity and receiver protocol, not arbitrary client HTTP keys; exact repeat HTTP response is not guaranteed (may return current state or 409). Do not assume an Idempotency-Key on `/api/drop` or `/api/acquisitions` provides deduplication: each such POST can submit a separate fixture request. A separate endpoint-specific key contract and tests are required before production. No real business receiver is connected.

## Database, migration and operational safety

Current metadata is in extraction_run, snapshot, extraction_checkpoint, acquisition_request and external_change plus durable fixture plan, lane/terminal request and receiver fixture tables. The development SQL is idempotent CREATE IF NOT EXISTS and compatibility ALTER scripts. This is not a fully versioned production migration system. Do not apply it to an existing production database as a one-step upgrade.

Before migration: stop fixture workers, retain immutable snapshot volume and DB backup, record SHA/version, export source/scope/target associations and unresolved batches, confirm existing terminal ledgers and actual receiver state. Legacy snapshot directories without source proof or current canonical hash version, old plans with no lane/order/target association, and incomplete pre-manifest receiver ledgers are explicitly unverified. They must be restored, migrated and independently reconciled, or new isolated fixture storage created. Never delete an existing successful baseline and treat the scope as NEW; never generate a synthetic terminal receipt or reset delivery sequence to make a failed ledger disappear. No automatic migration of pre-existing real source or receiver data is included.

Validate managed PostgreSQL on a separate environment: migration transaction/rollback and reference integrity; lease and crash recovery; receiver confirmation lost response and abort-before-claim; quotas, disk pressure, auth attribution, stable digest and paging, actual restart. Single-JVM fixture snapshot publication/cleanup is protected by a shared lifecycle lock; multi-process production storage/DB garbage collection still needs a durable coordinated policy. Per-run resource quotas are configured, shared DB/volume budget and production SLO remain subject to real load tests. Do not claim the current fixture is HA or unlimited.

## Validation and real-system acceptance gates

Implemented tests cover strict fixture metadata/identity and malformed/oversized JSON, snapshot isolation/corruption and immutability, canonical hash/relations, upload path and ZIP limits, FIFO/owner lease late claim and recovery, duplicate change/batch digest and terminal receipt consistency, quota cleanup and normal/aborted checkpoints, frozen-plan tamper, authenticated endpoint grants and extraction submit idempotency. The source and typed-value contract tests exercise completeness, authorization/permission-consistency requirements, source cursor capability, part digest and canonical typing. Test classes are in src/test/java.

**Evidence status when handed off:** the independent reviewers inspected staged implementation and defects were repaired; selected pure-Java logic compiled/executed with available JDK 21 compiler in the cloud. Full Maven dependency resolution/build and DB/API regression execution were blocked by network policy, so these integration tests are not represented as passed. No production deployment or real source SDK connection was attempted. See the separate implementation/review record for current detailed findings. Actual Java 17, H2 and PostgreSQL test results, failure-injection runs and million-record benchmark remain required.

### Independent platform acceptance (P5)

The independent Java v2 modules and reference runners demonstrate two replaceable source and target adapters under a common planner, without changing application core code:

- Validated CSV manifest export → immutable binary file source → Java planner → local atomic filesystem target.
- SQLite read-only transactional snapshot → authenticated local HTTP source → the same Java planner → a separate transactional SQLite HTTP target.

Actual synthetic reference runs validated four full observations and change counts 6/7/1/0, mapped scalar values and stable relationships, independent target checkpoint and partition separation, repeated apply, lost-reply reconciliation, terminal/projection reopen, real cross-JVM file locking and pre/post-rename fault handling. These demonstrate full-snapshot comparison, not native authoritative DELTA or physical power-loss/HA. In-process coordinator recovery is covered; PostgreSQL durable ledger and historical configuration restore are compiled only.

**The application platform acceptance is not yet complete:** the existing Spring application still exposes the fixture path, not v2 public acceptance/registry/coordinator wiring. Complete the following on the exact base plus reviewed patch:

1. Build and test with actual Java 17/Maven and authorized dependency access, run the Spring API conformance against isolated H2; separately verify the new PostgreSQL v2 ledger with actual JDBC/DDL, durable fenced transactions, restart and lost-commit reconciliation. Current cloud evidence is selected Java21 compiler -source17/-target17 and local reference execution only, not Java17 API or real PostgreSQL.
2. Integrate the versioned source/mapping/target registry, exact actor/route grants and durable scoped idempotency acceptance reservation **before** source read. Freeze authoritative snapshots/mapped projections, plans, immutable payload and historical bindings; integrate ledger, coordinator, recovery and terminal checkpoint confirmation into the actual application.
3. Run two distinct registered source and target types through the same application core; verify complete-snapshot comparison with explicit coverage, source/target checkpoint independence, mapping changes, typed identities/relationships, replay, retry, abort, fence, authorization, lost response and restart with actual data verification. Native DELTA is a separate capability: only enable it with an authenticated authoritative cursor, coverage/tombstone evidence and materialized full state lineage.
4. Verify real versioned DB migrations, retention/GC pins and quota/operational tests. Reference behavior is not a substitute for application integration.

### Optional vendor compatibility

DOORS DXL/OSLC and AirEdge receiver SDK integration are **not prerequisites** for the independent platform gate. A future optional connector must separately demonstrate its own supported version, authorized read-only access, complete typed data and relation coverage, permissions, mapping and transactional delivery/receipt contract with actual non-sensitive samples. The existing offline converter does not prove those live capabilities. Never infer authoritative deletion from partial reads or synthetic receipts; no unverified SDK calls and no source writeback.

### Production readiness

Production remains disabled. Before any release, independently validate security/transport, migration/rollback, multi-process storage coordination, true restart/lease/failover behavior, budget/rate/disk controls, performance/SLO at intended scale, and each enabled real connector's capability. No reference test, static review, configuration change or fixture mode establishes production readiness.

The handoff is a source-level reference platform evolution and explicit remaining acceptance gates, not a promise that the full Spring platform or production goals are implemented or tested.

# Medical Device AI Algorithm Trust Registry & Change Lineage

> When device vendors push an algorithm or firmware update, this resident Spring Boot service stands between the vendor's black box and the clinical floor: it gates every event through a four-stage validation chain, blocks it from the registry until two independent roles (device engineering + IT) each press confirm, and links every accepted change to the exams and reports it affected.

Built for hospitals running CT, MR, patient monitor, and anaesthesia equipment with embedded AI whose black-box updates must be auditable, interceptable, and traceable.

## Core Capabilities

- **Four-gate validation chain**: whitelist (algorithm ID on hospital-approved list) + param-drift (parameter delta ratio check) + firmware-hash (signed firmware verification) + call-pattern (7-day error-rate z-score). Failed events go straight to DLQ.
- **Hard two-person confirmation**: device engineer + IT engineer each independently confirm. Optimistic locking, SQLite transactions, composite idempotency key. Same operator clicking twice returns 409.
- **Auditable AI explanation**: parameter deltas are explained by an OpenAI-compatible model gateway as `why` / `improvement` / `suspicious_score`. If the model is unreachable, the system degrades to `_PENDING_MANUAL` and never silently writes to the registry.
- **Real-time SSE push**: a single-page browser panel with three tabs (live event stream / two-person confirm / lineage impact graph); reconnects replay the last 50 events with `Last-Event-ID`.
- **Algorithm change impact lineage**: registered updates link to HIS reports and PACS exams as a directed graph; export Markdown + CSV for medical affairs review.
- **Six-step structured audit log** from upload to commit (worker / event_id / algorithm_id / suspicious_score / operator / occurred_at), suitable for hospital grade review.

## Quick Start

Requirements: JDK ≥ 17, Maven ≥ 3.8 (a `mvnw` wrapper is bundled), Python ≥ 3.10 (for the local Flask HIS mock only), SQLite (auto-created at `data/ai_meta.db`).

```bash
cd device-ai-registry
cp .env.example .env                       # fill in HIS / PACS / OPENAI credentials
./mvnw -DskipTests dependency:resolve
./mvnw spring-boot:run                     # resident service on http://127.0.0.1:8080
```

Then open the browser panel at `http://127.0.0.1:8080/` — three tabs render live, the SSE indicator shows "subscribed", and an empty state explains how to push a vendor event.

Verify:

```bash
./mvnw clean verify                        # compile + unit + integration tests
./scripts/run-redteam.sh                   # red-team 4 cases with detection rate
./scripts/run.sh                           # end-to-end push -> two-man confirm -> commit
```

Push one vendor update, then have the device engineer and IT engineer each press their confirm button. The chip turns green when the algorithm version is registered.

## Repo Structure

```
device-ai-registry/
├── README.md                  # Chinese product manual (full)
├── pom.xml                    # Maven build (Spring Boot 3.2.x + Java 17)
├── .env.example               # 13 environment variables template
├── src/
│   ├── main/                  # Spring Boot main package + static SPA
│   └── test/                  # unit + integration + red-team + E2E
├── config/                    # whitelist, firmware hashes, thresholds, pipeline registry
├── scripts/                   # run.sh, run-redteam.sh, his-mock.py
├── data/                      # runtime SQLite (gitignored)
├── logs/                      # DLQ file (gitignored)
├── reports/                   # diff/ + lineage/ outputs
└── docs/
    ├── concepts/              # visual design target card
    └── screenshots/           # real running screenshots
```

Full documentation: see `README.md` (Chinese).

---

## Follow Us

Scan the QR code to follow our official account for updates and community access:

![Follow Us](qrcode.jpg)
# Test coverage plan: 70%, then 80%

Status: Phase 0 and Phase 1 done (2026-12-07): backend 71.9% and UI 70.7%. Phase 2 (80%) is the plan.

Related: [Testing](testing.md) (what is tested and how), [CHANGES.md](../CHANGES.md).

## Progress

| Date | Change | Backend lines | UI lines |
|---|---|---|---|
| 2026-12-07 | Phase 0 baseline (honest measurement) | 60.9% | 52.8% |
| 2026-12-07 | Phase 1 step 1: controllers and result processors (backend), grid, message explorer, connector grid, code templates (UI) | 64.6% (branches 56.4%) | 62.8% (branches 58.5%) |
| 2026-12-07 | Phase 1 step 2: core services (`SendInboundProcessor`, `MappingService`, `C8YAgent`, `ConnectorLifecycleService`, `NotificationSubscriber`, `SubscriptionQueryService`) and UI services/components (service configuration, extension and client-relation services, connector import and details, `custom-select`, monitoring) | 68.6% (branches 59.5%) | 70.7% (branches 65.5%) |
| 2026-12-07 | Phase 1 step 3 (backend only): `NotificationConnectionManager`, `WebHook`, `KafkaClientV2` | 71.9% (branches 62.9%) | 70.7% (unchanged) |

Step 1 beat its targets (63% and 57%) because a few classes went from almost nothing to over 90% in one go. The floors are now 71% / 62% (backend lines / branches) and 69 / 65 / 66 / 70 (UI statements / branches / functions / lines).

## Baseline (2026-12-07, `develop`, before Phase 1)

Coverage is measured on every build and uploaded as a CI artifact (`backend-coverage`, `ui-coverage`).

| | Lines | Branches | Notes |
|---|---|---|---|
| Backend (unit + integration tests, JaCoCo) | **60.9%** (17,777 / 29,181) | **54.0%** | |
| UI (Karma, every source file counted) | **52.8%** (5,334 / 10,093) | **50.3%** | statements 52.7%, functions 48.0% |

Lines still to cover:

| Target | Backend | UI |
|---|---|---|
| 65% | +1,190 | +1,227 |
| 70% | +2,649 | +1,731 |
| 75% | +4,108 | +2,236 |
| 80% | +5,567 | +2,740 |

### What Phase 0 changed in the measurement

The earlier figures (backend 59.6%, UI 68.1%) were not comparable to the targets:

- **UI:** the Angular Karma builder only instruments files that a spec imports. 75 of 223 source files were missing from the report, so 68.1% overstated the real coverage by about 15 points. `scripts/generate-coverage-all.js` (run as `pretest`) now generates a spec that imports every source file. The reported UI number dropped from 68.1% to 52.8%; that is a more honest baseline, not a regression.
- **Backend:** `InternalCustomAlarmOuter` (protoc output, 552 lines) and the unreferenced `ConnectorSpecificationBuilderExample` (84 lines) are excluded from JaCoCo. `lombok.config` marks Lombok-generated code with `@lombok.Generated`, which JaCoCo ignores. That changes branch and method counts more than line counts (Lombok attributes its generated methods to a few source lines).
- **Not excluded:** `core.mock` (the mock inventory used by dry runs, about 655 uncovered lines) stays in the measurement. It is product code.

### The ratchet

Coverage may not fall below the floors, which sit just below the baseline:

| | Where | Floor |
|---|---|---|
| Backend | `jacoco:check` in the `verify` phase (`mvn verify`, the dispatcher CI job); properties `coverage.min.line` / `coverage.min.branch` in `dynamic-mapper-service/pom.xml` | 71% lines, 62% branches |
| UI | `karma.conf.js` `check.global`, enforced when `CI=true` (GitHub sets it) | statements 69, branches 65, functions 66, lines 70 |

Raise the floors in the same PR that adds the coverage. Never lower them.

## Phase 1: 70%

Steps of about 3 points. Each step is a few PRs; each PR raises the floor.

| Step | Backend lines | UI lines |
|---|---|---|
| 1 (done) | 63% -> reached 64.6% | 57% -> reached 62.8% |
| 2 (done) | 67% -> reached 68.6% | 66% -> reached 70.7% |
| 3 (done) | 70% -> reached 71.9% | UI already at 70.7% |

The biggest gaps, by uncovered lines (the 30 largest backend classes hold 54% of everything uncovered):

**Backend**

| Area | Classes | Why |
|---|---|---|
| Controllers (about 650 lines, about 30% covered) | `MappingController`, `OperationController`, `ConfigurationController`, `NotificationSubscriptionController`, `ClientRelationController` | Cheap, and security relevant |
| Core services | `MappingService`, `C8YAgent`, `ConnectorLifecycleService`, `SendInboundProcessor`, `NotificationConnectionManager`, `NotificationSubscriber` | Highest risk |
| Connectors (about 2,500 lines) | `KafkaClientV2`, `WebHook`, `PulsarConnectorClient`, `MQTTServicePulsarClient`, `AMQP10Client`, `MQTT3Client`, `HttpPollingConnector`, `GooglePubSubClient` | Reconnect and error paths |
| Almost no coverage | `ExtensibleResultInboundProcessor` (169 lines at 1.7%), `FlowResultInboundProcessor` | Cheap wins |

**UI** (files with almost no coverage first)

`mapping/grid/mapping.component.ts`, `mapping/message-explorer/*`, `shared/connector-configuration/connector-grid.component.ts`, `configuration/code-template/code-template.component.ts`, `monitoring/event/mapping-service-event.component.ts`, `shared/component/select/custom-select.component.ts`, `mapping/core/client-relation.service.ts`, `extension/extension.service.ts`, `configuration/service-configuration.component.ts`, `mapping/step-transformation/mapping-substitution-step.component.ts`.

## Phase 2: 80%

Chasing lines stops paying off here, so set the target per area:

| Area | Target |
|---|---|
| Logic packages (`processor`, `mapping`, `model`, `util`, `controller`; UI services and utilities) | 80% lines, branches tracked |
| Connector glue and UI components | about 70% as the floor |
| Everything | 80% only if justified (see below) |

- Add **mutation testing** (pitest) on the logic packages, so higher coverage means tests that can fail. Run it on the packages, not the whole build.
- A global 80% probably needs tests against real brokers (Testcontainers), or merging in the coverage of the system tests under `tests/` (JaCoCo agent on the running service).
- The PR gate (below) matters more than the global number at this stage.

## Rules for new tests

These come from the review of the existing suite; they are what keeps coverage meaningful.

- Assert results, not only that a mock was called. Every test must be able to fail: break the production code once and check.
- No `Thread.sleep`: use latches, `TestWait` (`dynamic.mapper.util`) or an injectable clock.
- No `if` around assertions, no `assertNotNull`-only tests.
- Close every GraalVM `Context`, client and executor a test opens.
- If a test shows a production bug, fix it or pin it with a `// BUG:` comment and an issue; do not hide it.

## Open decisions

1. **Global or per-area targets** for 80% (proposed: per-area, above).
2. **PR gate:** require a minimum coverage on the lines a PR changes (for example 80%, with a tool such as diff-cover). Not added yet.
3. **`core.mock` and `ConnectorSpecificationBuilderExample`:** the example class should move out of `src/main` (it is excluded for now); `core.mock` stays measured.
4. **`dynamic-mapper-extension`** has no coverage tooling; it is outside these numbers.

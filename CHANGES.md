# Dynamic Mapper Service for Cumulocity

## Release 6.6.1 (in development)

### Combine many messages into one: `context.collect` (new feature)

A Smart Function can now turn several inbound messages into one object, for example 100 single-value messages of the
same timestamp from a Unified Namespace publisher into one measurement with 100 fragments.

- **Why a new method:** `getState`/`setState` work on a snapshot taken when a message starts, so of 100 concurrent
  messages none sees the others and a count never completes (all 20 groups were lost in a 100-message concurrent test).
- **`context.collect(groupKey, itemKey, value, expectedCount)`** adds a value to a named group and, atomically, returns
  the whole group once it holds `expectedCount` values. It returns `null` before that. Exactly one message receives a
  complete group.
- **Flexible completion:** the fourth argument is a number or an object with `count`, `keys` (all of these items are
  present), `last` (this message is the last) and `maxAgeSeconds` (drop stale incomplete groups when a call arrives). The
  first condition that holds completes the group.
- **Samples:** *IN-20* collects a fixed count per timestamp; *IN-21* (`uns-flush-on-next-timestamp.js`) flushes the
  previous timestamp when a newer one arrives, for publishers with a varying number of values.
- **`context.take(groupKey)`** removes a group as it is, even if partial, and **`context.openGroups(prefix)`** lists the
  open groups, so a function can flush the previous timestamp when a newer one arrives.
- **Limits:** groups are kept in memory (lost on restart, not shared between instances), a mapping keeps at most 1,000
  incomplete groups, and a test run buffers nothing.
- **Documentation and examples:** the Smart Function and Flow state references, the sample mapping *IN-20*
  (`resources/samples/uns/uns-group-by-timestamp.js`), and the integration test `test-inbound-smartfunction-uns-group`.

### Outbound payload formats: text and binary (new feature)

An outbound mapping can now send more than JSON. With the payload type **Any Payload** (now offered outbound) and the
transformation type **Smart Function** or **Java Extension**, the function or extension decides what goes on the wire,
for example a raw device command such as `AT+GTUPD=…$` or a binary protocol message.

- **New output fields on `DeviceMessage`:** `payloadEncoding` (`json`, `text`, `base64`, `hex`) and `contentType`. A string
  payload is sent as raw text, `base64` and `hex` are decoded to bytes, and a Java extension may also return a `byte[]`.
  An object is sent as JSON, as before. The TypeScript type of `payload` now includes `string`.
- **Connectors:** Kafka, AMQP 0-9-1, AMQP 1.0, the Webhook (external systems) and the native Pulsar connector send the
  bytes unchanged; MQTT, the MQTT Service and Pub/Sub already did. A content type is carried by the Webhook, AMQP, AMQP 1.0,
  MQTT 5 and Kafka (`content-type` header).
- **No change for existing mappings.** JSON objects, and strings or bytes that are JSON, are sent as before, with the same
  content type. A Java extension's string starting with `{` keeps its JSON handling.
- **Behavior changes to be aware of:** a Smart Function that returns a string no longer fails with "Failed to clone
  payload"; it is sent as given. A request with `binaryPayload` (Sparkplug B) is now sent as bytes by Kafka, AMQP, AMQP 1.0,
  the Webhook and native Pulsar, which used to send its JSON text. The Kafka producer value serializer is now
  `ByteArraySerializer` and cannot be overridden (the value is UTF-8 for text, so existing mappings are unchanged).
  `DeviceMessage` and `DynamicMapperRequest` keep their earlier all-args constructors.
- **Documentation and examples:** [outbound-payload-formats.md](docs/feature/outbound-payload-formats.md), the Smart Function
  and Java extension references, the code template *Send an operation as a raw text command*, the Java extension
  `OperationToTextCommand`, and the sample mappings *OUT-17 Any Payload - operation as a raw text command* (Smart Function)
  and *OUT-18* (the same with the Java extension).

### Upload Java extensions through the backend (new feature)

`POST /extension` (Admin role) takes the extension JAR as a multipart form, checks it,
  stores and registers it, loads it and rolls a new upload back if nothing loads; `overwrite=true` replaces an existing
  extension. The UI now uses it instead of writing to the binary repository directly, and its dialog shows the extension name
  and an *overwrite* option. The 50 MB limit is now also enforced by the service.

### Acknowledgement and retries (behaviour change)

A message is now acknowledged only after the mapping pipeline settled it. One rule applies to every connector:
acknowledge on success, on a client error (4xx), and on a mapping error without an HTTP status; do not acknowledge on
a server error (5xx), a timeout, a cancelled pipeline, or an exception, so the broker redelivers.

- **AMQP, Kafka, the HTTP connector.** Before, AMQP 0-9-1 never sent an ack for at-least-once subscriptions (the callback
  had no channel), AMQP 1.0 and the HTTP connector acknowledged before the pipeline finished, and Kafka could commit
  past a failed record. The HTTP connector now answers `500` when the pipeline fails or times out, so the sender can
  retry. Kafka seeks the partition back to the failed record.
- **Google Pub/Sub** no longer redelivers client errors and mapping errors without an HTTP status (it nacked every
  error before). A cancelled pipeline is nacked.
- **New setting `maxProcessingAttempts`** (Service configuration, Processing tab, default 5, minimum 1): after this many
  failures of the same message, MQTT, Pulsar, the Cumulocity MQTT Service, Kafka, AMQP 0-9-1, and Pub/Sub acknowledge
  and drop it, and the error stays in the mapping status. MQTT and Pulsar dropped after 5 before; MQTT now also drops
  when `reconnectOnProcessingError` is off. AMQP 1.0 now also uses this limit. Existing configurations get the default.
- **Outbound notifications (`CustomWebSocketClient`)** use the same rule and the same `maxProcessingAttempts`. A webhook
  answering 5xx is still retried and a 4xx is not. A timeout now waits for the worker to leave, as on every other
  connector.
- **REST polling skips a page that keeps failing.** Before, a polled page whose processing failed was retried forever
  and blocked the topic. Now, after `maxProcessingAttempts` failures of the same page, the connector skips it: the
  cursor moves on, the data of that page is not processed, and the skip is recorded as the mapping's last error and in
  the log. A failed HTTP fetch still escalates `RETRYING` to `FAILED` and is not counted, and neither is a failure
  with a server error (HTTP 5xx), so an outage of Cumulocity never skips data.
- A Smart Function leg cancelled by the pipeline timeout counts as a failure. An empty result from a Java extension is
  ignored, not a failure.

### State in Smart Functions and Java extensions (behaviour change)

- A message writes back only the state keys it changed, so a message that only reads state no longer reverts what
  concurrent messages wrote, and `setState(key, null)` no longer loses the whole update. Two messages writing the same
  key still race.
- **Java extension state is now saved** (`setNativeState`), for inbound and outbound extensions. It was loaded but
  never saved before. It is not saved when the extension throws.
- **The flow state lifetime is per mapping.** A mapping's state expires when that mapping has not written it for
  `flowStateRetention` minutes. Before, one timer covered the whole tenant. A read does not restart the timer.

### Telemetry export with OpenTelemetry (OTLP)

The service now exports logs, traces, and metrics over OTLP (`http/protobuf`). The default endpoint is
`http://cumulocity-grafana-alloy:4318`, configured in `application-prod.properties`.

- **Metrics.** All Micrometer meters (prefix `dynmapper_`) and the JVM runtime metrics (memory, GC, threads, CPU) are
  exported every 15 seconds. The inbound and outbound message, error, and processing-time meters carry the tags
  `tenant`, `connectorName`, and `connectorType`. Further meters cover Cumulocity request time, free Cumulocity
  connections, identity and inventory cache sizes and hits, and the connector status (`dynmapper_connector_status`,
  the `ConnectorStatus` ordinal).
- **Dashboards.** Two Grafana dashboards for these metrics are in `resources/grafana`.
- **Configuration.** Set `OTEL_EXPORTER_OTLP_ENDPOINT` to use another collector, add credentials with
  `otel.exporter.otlp.headers` for a hosted gateway such as Grafana Cloud, or set `OTEL_SDK_DISABLED=true` to turn the
  export off.
- **An unreachable collector does not affect message processing.** Export runs on its own threads. If the collector is
  down, for example while the Alloy microservice restarts, the service logs `Failed to export ... The request could not
  be executed` with a timeout and drops that batch.
- When a tenant unsubscribes, the service removes that tenant's meters.

### Other fixes

- **Multi-tenancy: complete cleanup when a sub-tenant unsubscribes.** Connectors now stop first, and the service waits
  for a running housekeeping cycle, which removes the `NullPointerException` ("Error during housekeeping: null") logged
  after an unsubscribe. A failing step no longer skips the later ones. The service now also removes the device-to-client
  maps, extension classloaders, notification callbacks and tokens, Explorer sessions, and per-tenant metrics.
- The `SHARED` code template cannot be deleted (answer `406`); engine creation tolerates a tenant without it.
- Creating a connector (for example by import) drops secrets still masked as `****`; they must be entered again.
- **Read access is consistent.** Every read except the message explorer and the next-version suggestion is open to any
  authenticated user, so read-only viewers (users without the Admin or Create role) can open mappings, their drafts and
  versions, and the extension list, which the UI already calls for them. Changing anything still needs the Admin or
  Create role (Admin only for connectors, service configuration, code templates and extension upload). The role of every
  endpoint is pinned by `ControllerGuardAuditTest`.
- An outbound mapping whose topic level (`_TOPIC_LEVEL_`) has no usable value, for example because the device identity is
  missing, now fails with an error naming the level. Before, the message was published to a topic ending in the text
  `null` or `NOT_DEFINED` (such as `evt/outbound/null`), or, with the repair strategy `REMOVE_IF_MISSING_OR_NULL` or
  `IGNORE`, to a shifted topic or one still containing the wildcard. These two strategies therefore cannot be used for a
  topic level. An explicit `_CONTEXT_DATA_.publishTopic` still decides the destination, and a missing topic level does
  not fail the message then. Ordinary body fields keep the visible `NOT_DEFINED` marker.
- `GET /configuration/service` answers `404` when the tenant has no service configuration. It used to answer `500`
  with the 404 text.
- A Smart Function or Java extension that returns a Cumulocity object with neither `sourceId` nor `externalSource`
  now gets the warning "no externalSource provided" and no request is created. Before, the request was addressed to
  the literal text `_IDENTITY_.externalId` (the mapping's generic device identifier, a path for the JSONata pipeline),
  and the warning could never appear.
- Notification connections: when the device WebSocket connections of a tenant were opened through
  `initializeConnectionsIfNeeded` (or the resume and reconnect-for-new-subscription paths) before the tenant's client
  maps existed, the connection was opened but could not be stored: it was never tracked and the connect was only
  marked failed. The maps are now created on demand.
- Kafka connector: `Consumer group ID` is optional, as the code always intended. Without one the connector uses
  `dynamic-mapper-<connector identifier>`. It was marked required, so that default could never apply.
- SparkplugB: when an `NBIRTH` creates its Edge Node device (`createNonExistingDevice`), the same message now also sets
  `sparkPlugB_isActive` on that device. The new device was not used for the follow-up update, which looked the external
  id up again and silently skipped it.
- Monitoring page: when the status stream fails, the error message now stays on the page next to the alert. It was
  cleared right after it was shown.
- Client relations: an error that mentions HTTP without a status code keeps its text instead of being reduced to
  "Failed to ...", and the two list calls report errors under their own names.
- `Mapping.equals` no longer throws a `NullPointerException` for a mapping that has no id yet.
- An unparseable custom SSL certificate (`trustCustomCertificate`) now fails the connector with a clear message instead of
  silently trusting only the default CAs.

## Release 6.5.3

### Mapping testing: Dry Run and Live Test (behaviour change)

The two test buttons of the mapping editor are renamed and their behaviour is tightened. Persisted data and
REST payloads are unchanged; `TestResult` gains optional fields.

- **Names.** *Transform Test Message* is now **Dry Run** (*Reset Transform* → **Reset Dry Run**), *Send Test
  Message* is now **Live Test**. The *Create test device* checkbox is gone.
- **An inbound Live Test always runs against a test device**, registered under the external ID
  `d11r_liveTest_` + the external ID the mapping produces — never under the mapping's own external ID, so the
  real device's first message later is not written to the test device. The device is created with the type and
  fragment `d11r_testDevice` if missing and reused afterwards. `TestContext.createTestDevice` is **deprecated and
  ignored**. A Live Test is refused for a mapping that names its device by Cumulocity ID (`_IDENTITY_.c8ySourceId`,
  a Smart Function `sourceId`) or does not identify it by an external ID; use a Dry Run for those.
- **An outbound Live Test** publishes to the real brokers with a mock external ID carrying the same
  `d11r_liveTest_` prefix, so the topic cannot address a real device.
- **A test run no longer changes the mapping's runtime state.** Before, an inbound Live Test (which uses real
  services) and several error paths counted as real failures: error counters and the consecutive-failure streak
  moved, and a failing test could deactivate a mapping with `maxFailureCount > 0`. Tests now leave the counters,
  statistics, failure streak, Smart Function state, processing alarms and the inbound/outbound message metrics
  untouched. A new `ProcessingContext.testRun` flag carries this (`affectsMappingStatus()`).
- **Dry Run isolation.** A Dry Run no longer reads or writes the production external-ID caches, the inventory
  cache or Notification 2.0 subscriptions, and the mock is cleared on the server before and after every run.
- A deleted test device is re-created by the next Live Test; a stale cached ID is evicted and the send retried once.
- A test that does not finish within the pipeline timeout is cancelled and answered with `504`.
- `TestResult` gains `testDeviceCreated`, `testDeviceExternalId` (new, optional) and documents `key`.
- Known limit: a Live Test of SparkPlug B NDATA/DDATA reads the alias map of the unprefixed node.

## Release 6.5.2

### Persisted data and REST payloads are unchanged

Mappings, connector configurations, the service configuration and the mapping-status fragment
(`d11r_mapping`) all keep their existing field names and types. Everything below is either
additive on the wire or a behaviour change in the service.

### `maxFailureCount` now actually deactivates a mapping (behaviour change)

`maxFailureCount` has always been documented — and described in the mapping editor — as "the
mapping is automatically deactivated when this is exceeded", but no code ever set the mapping
inactive; only a `MAPPING_FAILURE_EVENT` was raised. It now performs the deactivation.

**If you already have mappings with `maxFailureCount > 0`, they can now be deactivated where
previously nothing happened.** The counter is a *consecutive* failure streak — it is reset by the
first message that processes without an error — so a mapping with an occasional transient failure
is not affected. `maxFailureCount = 0` (the default) disables the check entirely.

### Mapping QoS is now enforced per connector (behaviour change)

Each connector declares the QoS levels it can honour, and a mapping asking for more is clamped to
the strongest level the connector actually implements (logged once per level). Previously the
declaration existed but was never applied outside of MQTT subscriptions. Notable effects:

- AMQP 0.9.1 / AMQP 1.0: a mapping set to `EXACTLY_ONCE` used to be published **non**-persistently
  (a stronger request produced a weaker guarantee); it is now clamped to `AT_LEAST_ONCE` and
  published persistently.
- Cumulocity MQTT Service: outbound publishing honours the mapping's QoS instead of always using
  `AT_LEAST_ONCE`. A mapping set to `AT_MOST_ONCE` is now sent fire-and-forget.
- `ConnectorSpecification` gained an optional `supportedQos` field (additive).

### Processing timeouts are bounded and consistent (behaviour change)

- A pipeline with no per-message budget (any non-Smart-Function mapping) previously waited
  **indefinitely** for its result; it is now bounded by a 120 s ceiling, after which the message
  is cancelled and — for QoS > 0 — redelivered.
- `pipelineTimeoutMS` must be greater than `maxCPUTimeMS`; a configuration that violates this is
  now raised at runtime instead of making the CPU budget unreachable. The service-configuration
  form rejects such a pair.
- Per-call-site fallbacks for these settings (5 000 / 8 000 / 30 000 ms for the same value) were
  unified on the configured value.

### Breaking API change for Java processor extensions

`MappingStatus.UNSPECIFIED_MAPPING_STATUS` has been **removed** from the
`dynamic-mapper-interface` artifact. It was a single mutable `static` shared by every subscribed
tenant, so each tenant reported the sum of all tenants' unmatched-message counters. Use
`MappingStatus.createUnspecified()` (a per-tenant instance) or `MappingStatus.isUnspecified()`
instead.

An extension compiled against an earlier interface jar that referenced this field fails with
`NoSuchFieldError` and must be recompiled. Extensions that do not reference it — which is the
expected case, since it is internal status bookkeeping — are unaffected.

`MappingStatus.equals`/`hashCode` now compare the mapping `identifier` rather than `id`, and
`reset()` additionally clears `currentFailureCount`.

### Export/import for the service configuration

Adds the counterpart of the connector export/import from 6.4.x, as a **snapshot restore**: the
whole service configuration can be written to a JSON file and put back later — the case being the
reset that replaces the document with a fresh default and loses the settings, the AI agent names
and any custom Smart Function `codeTemplates` along with them.

- *Export* writes `GET /configuration/service` to `service-configuration.json`, code templates
  included, since a snapshot that omitted them would not restore the tenant.
- *Import* replaces the current settings after an explicit confirmation showing what the file
  holds. There is no merge or per-field selection — this is a restore, not a promotion tool.
- Unlike the connector import, no credentials are involved, so a restored configuration is
  immediately complete. The settings take effect at once: enabling outbound mappings reconnects
  the connectors, which the confirmation states.

### Service configuration reorganised

The settings were split across General / AI Agent / Caching / Logging, which put unrelated things
together: *General* mixed feature switches with GraalVM engine internals, *Logging* mixed log
verbosity with the events published to Cumulocity, and *Caching* held retention policies that are
not caches.

- New **Processing** tab for the Smart Function execution limits and the GraalVM engine settings;
  the *Rotate GraalVM Engine* action moved with them.
- **Logging** is now **Monitoring**, split into "Events published to Cumulocity" and
  "Log verbosity". The old `/serviceConfiguration/logging` path still resolves.
- `mappingVersionRetention` moved from Caching to General; *Caching* now holds the caches plus
  flow-state retention, grouped by what they cache.
- New **Expert settings** toggle in the action bar hides the seven settings that require knowing
  the runtime internals (GraalVM engine sizing, alias-map caching, per-substitution logging).
  Off by default, remembered per browser; each tab states how many settings it is hiding.

### Multi-tenancy fixes

- The catch-all mapping status was a single mutable `static` shared by every subscribed tenant,
  so each tenant reported the sum of all tenants' unmatched-message counters (see the API note
  above).
- The external-ID resolution cache, its reverse index and its per-ID locks were **never** cleared
  on unsubscribe. They grew for the lifetime of the process, and a tenant that unsubscribed and
  re-subscribed resolved external IDs to managed objects that may have been deleted meanwhile.
- The cached `RestConnector` holding a tenant's service-user credentials was never dropped on
  unsubscribe, and `executeWithProcessingMode(mode, tenant, …)` could cache a connector built
  from one tenant's context under another tenant's key. It now refuses to cache a mismatch.
- `ConnectorRegistry` left an empty entry per unsubscribed tenant.

### Clearer errors for Smart Functions and JSONata (behaviour change)

Mistakes that used to be swallowed now fail the message with a specific error, which shows in the
test console and in `lastError` / the **Errors** counter. A mapping that was silently dropping
messages may therefore start reporting errors after the upgrade.

- **JSONata syntax error** in a substitution: the message now fails with the expression, the target
  and the position. Before, it was logged and treated as "no value". A *runtime* JSONata error that
  depends on one message's data (e.g. `$number("abc")`) still lets the message continue, but is now
  added to the warnings instead of only the log.
- **Smart Function returns the wrong shape** (neither an object nor an array) or **an invalid
  message** inside the returned array: now an error naming the index. Before, the message was
  dropped with a warning and counted as filtered.
- **Reported JavaScript location** is now `(line L, column C)` of the author's code, and only for
  errors that really came from JavaScript. Before, the line was one too high in flat-script mode,
  and a Java-side failure was reported with a Java source line.
- **A Smart Function that cannot be loaded** (syntax error, missing `onMessage`) now reports the real
  cause with its line and column, instead of only "Failed to create pooled GraalVM context".
- **A Smart Function that is stopped for running too long** reports the limit that was hit
  (`maxCPUTimeMS` or the pipeline timeout) and where it was stopped, instead of GraalVM's generic
  "cancelled" text.
- Result processors printed the mapping name where the error message belonged
  (`Error in X: <mapping name> for mapping: <message>`); fixed.
- **Test endpoint**: errors of every result are returned, not only the first; the full cause chain
  is shown; and a test that produced no result at all now says so instead of returning
  `success=false` with no error text.

### Richer mapping statistics

The mapping status now says what happened to a message, not only that it arrived. All additions
are additive fields on the `d11r_mapping` status fragment and the status REST payload; existing
fields are unchanged and older persisted statuses still load.

- New counters per mapping: `messagesProcessed`, `messagesFiltered` (dropped by a filter or by the
  mapping on purpose — not an error), `requestsCreated` / `requestsFailed`, `warnings`, and
  processing time (`timedMessages`, `processingTimeTotalMs`, `processingTimeMaxMs`).
- New per-mapping `lastMessageAt`, `lastErrorAt` and `lastError` for triage without the service events.
- **Monitoring → Statistic processed** gains Processed, Filtered, Status, Last message and Last error
  columns; Error rate, Requests and Time avg / max are available from the column menu. The
  **Current failures** column is replaced by **Status** (OK / Failing (N in a row) / Idle), which is
  the same consecutive-failure streak shown as a state.
- **Monitoring → Chart processed** shows messages by outcome (processed / filtered / errors) and the
  slowest mappings by average processing time. Failures raised before a mapping is resolved now have
  their own bar instead of being added to Inbound.
- Test runs from the mapping editor do not change these counters.

### Mapping status reporting

- Messages arriving on a topic that no mapping covers are now counted on the catch-all status
  instead of only being logged.
- That row is labelled **"Unmapped messages"** (previously "Unspecified") and is sorted to the end
  of the statistics list. Its identifier on the wire is unchanged (`UNSPECIFIED`).

## Release 6.4.0

### Removal of the Snooping feature (breaking change)

The **snooping** feature has been removed. Snooping previously allowed a mapping to passively
record sample messages from the broker so the recorded payloads could be copied into the source
template. This capability is superseded by the **Message Explorer**, which provides a dedicated,
more powerful interface to inspect incoming messages and build mappings from real payloads.

**Breaking API change:** the following service operations have been **removed** and will return an
error if invoked:

- `SNOOP_MAPPING`
- `SNOOP_RESET`
- `COPY_SNOOPED_SOURCE_TEMPLATE`

The `snoopStatus` / `snoopedTemplates` fields on mappings and the `snoopedTemplatesActive` /
`snoopedTemplatesTotal` fields on mapping status are no longer produced. Mappings persisted by
earlier versions that still contain these fields continue to load — the now-unknown properties are
ignored on deserialization and disappear the next time the mapping is saved.

## Release 5.5.0

In this release 5.5.0 of the Cumulocity Dynamic Mapper, there is a breaking change concerning the naming of roles and the enforcement of permissions for features.

### Name of the roles
The following roles have been renamed:

**Previous roles:**
```
    ROLE_DYNAMIC_MAPPING_ADMIN
    ROLE_DYNAMIC_MAPPING_CREATE
    ROLE_DYNAMIC_MAPPING_HTTP_CONNECTOR_CREATE
```

**New roles:**

```
    ROLE_DYNAMIC_MAPPER_ADMIN
    ROLE_DYNAMIC_MAPPER_CREATE
    ROLE_DYNAMIC_MAPPER_HTTP_CONNECTOR_CREATE
```

### Permission Enforcement
Permissions are now strictly enforced, whereas they were not enforced in previous versions.

**Default permissions:**
- Users without any assigned roles will have **read-only access** to:
  - Mappings
  - Service configuration
  - Connectors

**Enhanced permissions:**
- To create, modify, or delete resources, users must be granted the appropriate roles listed above
- Administrative functions require the `ROLE_DYNAMIC_MAPPER_ADMIN` role
- Creating new mappings requires the `ROLE_DYNAMIC_MAPPER_CREATE` role
- Creating HTTP connectors requires the `ROLE_DYNAMIC__HTTP_CONNECTOR_CREATE` role

To be able to use more feature additional roles have to be granted:
     <div class="table-responsive table-width-80">
      <table class="table _table-striped">
        <thead class="thead-light">
          <tr>
            <th style="width: 40%;">Dynamic Mapper Feature</th>
            <th class="text-center" style="width: 20%;">No role</th>
            <th class="text-center" style="width: 20%;">Create</th>
            <th class="text-center" style="width: 20%;">Admin</th>
          </tr>
        </thead>
        <tbody>
          <tr>
            <td><strong>Mapping Read</strong></td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr class="table-light">
            <td><strong>Mapping Create/Edit</strong></td>
            <td class="text-center text-muted">-</td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr>
            <td><strong>Mapping Delete</strong></td>
            <td class="text-center text-muted">-</td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr class="table-light">
            <td><strong>Mapping Activate/Deactivate</strong></td>
            <td class="text-center text-muted">-</td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr>
            <td><strong>Mapping Snoop/Debug/Filter</strong></td>
            <td class="text-center text-muted">-</td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr class="table-light">
            <td><strong>Connector Read</strong></td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr>
            <td><strong>Connector Create/Edit</strong></td>
            <td class="text-center text-muted">-</td>
            <td class="text-center text-muted">-</td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr class="table-light">
            <td><strong>Connector Delete</strong></td>
            <td class="text-center text-muted">-</td>
            <td class="text-center text-muted">-</td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr>
            <td><strong>Connector Activate/Deactivate</strong></td>
            <td class="text-center text-muted">-</td>
            <td class="text-center text-muted">-</td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr class="table-light">
            <td><strong>Service Configuration Read</strong></td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
          <tr>
            <td><strong>Service Configuration Edit</strong></td>
            <td class="text-center text-muted">-</td>
            <td class="text-center text-muted">-</td>
            <td class="text-center"><strong>X</strong></td>
          </tr>
        </tbody>
      </table>
    </div>
    
### Migration Notes
- Update any existing role assignments to use the new role names
- Review user permissions and assign appropriate roles to maintain existing functionality
- Users who previously had implicit access to create/modify features will need explicit role assignments

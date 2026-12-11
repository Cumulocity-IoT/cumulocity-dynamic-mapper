---
title: Troubleshooting
---

### Troubleshooting {#troubleshooting}

The following lists common problems and how to resolve them.

#### Start here

| Symptom | Look first | Section |
|---|---|---|
| Messages arrive, but no Cumulocity objects are created | **Monitoring → Statistic processed** | [Inbound mapping creates nothing](#inbound-nothing) |
| A mapping runs but reports errors, or the result is wrong | **Testing** tab, then **Last error** | [Transformation errors](#transformation-errors) |
| A Cumulocity change does not reach the broker | The mapping's **Source API** and the subscription | [Outbound mapping does not trigger](#outbound-nothing) |
| The same message is published twice | Other outbound mappings on the same topic | [Outbound messages are duplicated](#outbound-duplicates) |
| Outbound messages reach the wrong MQTT client | **Client relation outbound** | [Device isolation](#device-isolation) |
| Outbound messages arrive late | The connector status | [After a broker outage](#broker-outage) |
| The connector keeps disconnecting | The **Details & logs** page of the connector | [Connector disconnects](#connector-disconnects) |
| Nothing above explains it | The microservice log | [Reading the microservice log](#microservice-log) |

**Test before you dig.** Open the mapping, go to the **Testing** tab, paste a sample payload, and select **Dry Run**.
It runs the transformation and shows the resulting Cumulocity request without sending anything. Most template,
substitution, and Smart Function mistakes show up there in seconds. See
[Testing a Smart Function](/c8y-pkg-dynamic-mapper/introduction/define-mapping#testing-smart-function).

#### Inbound mapping creates nothing {#inbound-nothing}

Use this section when messages reach the broker but no Cumulocity objects appear. Each cause below stops a mapping
without an error on the mapping itself.

##### Step 1. Read the statistics {#inbound-step-1}

Open
[**Monitoring → Statistic processed**](/c8y-pkg-dynamic-mapper/node2/monitoring/statistic/inbound) and publish a
test message. The counters tell you which stage failed:

| What you see | Meaning | Go to |
|---|---|---|
| Neither **Received** nor **Unmapped messages** increases | The message does not reach the connector. | [Step 2](#inbound-step-2) |
| **Unmapped messages** increases, **Received** of your mapping does not | The message arrives, but no active, deployed mapping claims its topic. | [Steps 3 to 5](#inbound-step-3) |
| **Filtered** increases | A filter rejects the message. | [Step 6](#inbound-step-6) |
| **Errors** increases | The mapping runs and fails. | [Step 7](#inbound-step-7) |
| **Processed** increases, but nothing appears in Cumulocity | The transformation ran and built nothing. | [Transformation errors](#transformation-errors) |

![Statistic processed](../../../resources/image/Dynamic_Mapper_Monitoring_Statistic.png "The Statistic processed (Inbound) view. Two mappings show Failing in the Status column and the Errors counter. The GV350-GTHBM-Alarm row shows the text of its Last error. The bold Unmapped messages row counts messages that no active, deployed mapping claimed.")

In the view above, **GV350-GTHBM-Alarm** and **Mapping-05** show `Failing (2 in a row)` in **Status**, and the
first one shows the error text in **Last error**. The bold **Unmapped messages** row at the bottom counts messages
that no mapping claimed.

##### Step 2. Connector {#inbound-step-2}

Open [**Configuration → Connectors**](/c8y-pkg-dynamic-mapper/node3/connectorConfiguration).
The connector must be **Enabled** and its **Status** must be `CONNECTED`. A new or imported connector starts
disabled. Status `DISCONNECTED`, `FAILED`, or `RETRYING` means the connector does not deliver messages yet. Open the
connector and its **Details & logs** page. The page records changes only while **Send connector lifecycle** is on in
the service configuration. If the status is `CONNECTED` and still nothing arrives, check the broker side: the topic,
queue, or consumer group the connector reads from, and the credentials it uses.

##### Step 3. Deployment {#inbound-step-3}

A mapping runs only on the connectors it is deployed to. A new mapping is deployed
nowhere. Open the mapping and check the connector selection (**Add and select connector** step). Importing
mappings does not carry the deployment either. After **Reset deployment cache** (an Admin action) every mapping is
undeployed.

##### Step 4. Mapping active {#inbound-step-4}

Check that the mapping is activated (**Activate** in the mapping list). A mapping with
**Max failure count** set deactivates itself after that many failures in a row. See
[Reliability settings](/c8y-pkg-dynamic-mapper/introduction/reliability-settings). Activation also fails when the
mapping does not pass validation, for example because of an invalid template, a missing device identifier, or an
invalid topic. The editor lists the reasons.

##### Step 5. Topic {#inbound-step-5}

Verify that the **topic pattern** matches the topic your device is publishing to. Wildcards `#`
and `+` follow MQTT semantics. A topic that contains wildcards needs a connector that supports them. The HTTP
Endpoint uses the URL path after `/httpConnector/` as the topic.

##### Step 6. Filters {#inbound-step-6}

Check the **Execution filter** (**Filter execution mapping** on the *Select templates* step).
If set, it must evaluate to `true` for the incoming payload, otherwise the message is skipped without an error. For
outbound mappings, also check **Inventory filter**.

##### Step 7. Errors {#inbound-step-7}

Read **Last error** in the same view, and the
[Service logs](/c8y-pkg-dynamic-mapper/introduction/monitoring#service-logs) for the mapping. If the message is not
there either, [enable debug mode](#debug-mode) for the mapping and send the message again.

**Also check the role and the sender.**

- **Missing role.** Saving, activating, and deploying mappings needs `ROLE_DYNAMIC_MAPPER_CREATE`, and connector
  changes need `ROLE_DYNAMIC_MAPPER_ADMIN`. Controls appear disabled without the role, and the service refuses the
  call with `403`. See [Managing permissions](/c8y-pkg-dynamic-mapper/introduction/access-control).
- **Default HTTP Connector.** The sender needs the `ROLE_DYNAMIC_MAPPER_HTTP_CONNECTOR_CREATE` role. Without it, the
  endpoint answers `403`. A malformed request, for example an unreadable body, is answered with `400`. If the
  pipeline fails or times out, the endpoint answers `500`, and the sender should retry.

#### Transformation errors {#transformation-errors}

Per-message transformation errors do not appear under **Monitoring → Service events**. Read the **Last error**
column of **Monitoring → Statistic processed**, or the
[Service logs](/c8y-pkg-dynamic-mapper/introduction/monitoring#service-logs) filtered by the mapping. Service events
record connector, subscription, and mapping state changes, for example a mapping that was deactivated.

**Device and substitution problems**

- **Device not found in inventory and `createNonExistingDevice` is disabled** (log warning): the external ID
  returned by your mapping does not match any registered device, and no request is created. Enable **Create device**
  on the mapping or pre-register the device in Cumulocity.
- **A value is missing or fewer requests are created than expected**: a multi-value substitution that is shorter than
  the longest one is not padded. The missing positions are treated as not defined, and the service logs a warning. A
  single-value substitution is repeated for every request. See
  [How many Cumulocity requests one message produces](/c8y-pkg-dynamic-mapper/introduction/jsonata#substitution-cardinality).
- **A custom routing request fails**: the path must start with `/service/`. The log reads `Custom routing ... must
  start with /service/, got: ...`. See [Custom routing](/c8y-pkg-dynamic-mapper/introduction/custom-routing).

**JSONata**

- **JSONata expression errors**: the expression references a field that is missing or null in the source payload.
  Add a null-guard, for example `payload.value ? payload.value : 0`.

**Smart Functions**

- **A Smart Function throws a JavaScript exception**: the stack trace is in the microservice log and in the **Service
  logs** of the mapping. Use `console.log()` in your function to emit diagnostic output, which appears in the log
  and in the editor's console panel.
- **A Smart Function exceeds a time limit**: the service stops it, counts the message as a failure, and does not
  acknowledge the message, so the broker delivers it again until **Maximum processing attempts per message** is
  reached. Raise the limits under **Configuration → Service configuration → Processing** or simplify the function.
  See [Reliability settings](/c8y-pkg-dynamic-mapper/introduction/reliability-settings).
- **A Smart Function returns stale inventory data, or `context.getManagedObject()` logs `Device not found in
  inventory cache`**: the managed object or its fragment is not in the cache, or the cached copy is old.
  1. Add the exact fragment name or a matching glob pattern (for example `sparkPlugB_DBIRTH_*`) under
     [**Configuration → Service configuration → Caching → Fragments from inventory to cache**](/c8y-pkg-dynamic-mapper/node3/serviceConfiguration/caching).
     Only listed fragments are loaded into the cache.
  2. Select **Clear inventory cache** on the same page to force a refresh.
- **Code from a template behaves differently than the shipped one**: system templates stay as they were stored on your
  tenant. After an upgrade, use **Restore factory templates** in the **⋮** menu of the code templates page. Your own
  templates are not changed.

**Java extensions**

- **A Java extension returns an empty result**: the service ignores the message. This is not a failure and does
  not count toward **Max failure count**.

**Repeated failures**

- **A message disappears after repeated failures**: when a message fails the number of times set in **Maximum
  processing attempts per message** (**Configuration → Service configuration → Processing**, default 5), the connector
  acknowledges and drops it, so it does not block the subscription. The error stays in **Last error** of the mapping
  statistics. Fix the cause, or raise the setting if the cause is temporary, such as a short Cumulocity outage.
- **Mapping deactivated after repeated failures**: the mapping reached **Max failure count**. Fix the cause, then
  activate the mapping again, which resets the count. A `d11r_mappingFailureEvent` in **Service events** shows when
  it happened.

#### Outbound mapping does not trigger {#outbound-nothing}

Work through the following checks in order.

1. **Outbound is enabled.** **Outbound mappings** must be on under **Configuration → Service configuration → General**
   (Expert settings). When it is off, the outbound pages are hidden and no outbound message is processed.
2. **Mapping state.** The mapping must be active and deployed to the connector, as described for inbound mappings
   above.
3. **Connector.** The mapping's connector must be enabled and `CONNECTED` under
   [**Configuration → Connectors**](/c8y-pkg-dynamic-mapper/node3/connectorConfiguration).
4. **Source API.** It selects which mappings apply when a notification arrives. If it does not match the API of the
   incoming notification (for example **Measurement** vs. **Event**), the mapping is silently ignored for that
   notification.
5. **Subscription.** A subscription must exist for the device (**Mapping → Subscription outbound**). Without a
   subscription, no outbound messages are processed regardless of mapping state.
6. **Inventory filter.** If set, it must evaluate to `true` for the device's managed object.
7. **Execution filter.** If set, it must evaluate to `true` for the triggering payload. Notifications can be partial
   updates, so this filter runs against the changed fields of a notification, not the full object. Put checks that
   need the complete managed object into **Inventory filter**.
8. **Stale external ID.** If the mapping has **useExternalId** enabled and reads `context.getConfig().externalId` in
   its Smart Function/Flow code, a stale entry in the **Outbound ID Cache** (for example after re-enrolling the device
   under a different external ID) can route the message using the old external ID. Clear it under
   [**Monitoring → Cache statistic**](/c8y-pkg-dynamic-mapper/node2/monitoring/cache) using
   **Clear outbound external ID cache**.

#### Outbound messages are duplicated {#outbound-duplicates}

The Dynamic Mapper does not remove duplicates across mappings. Every active, deployed outbound mapping whose filters
pass publishes its own message. A message that appears twice usually has two mappings behind it.

- Open the outbound mapping list and look for a second mapping with the same **Source API** and the same publish
  topic. A leftover test or debug mapping is the usual cause.
- Check the **Filter execution mapping** of both. A mapping whose filter is `true`, or empty, matches every
  notification.
- Deactivate or delete the extra mapping, or tighten its filter.
- After a broker outage, messages can also arrive more than once. See [below](#broker-outage).

#### Outbound messages do not reach the expected MQTT client (device isolation) {#device-isolation}

- With **Device Isolation Cumulocity MQTT Service** on, only the MQTT client that owns the device receives its
  outbound messages. A client owns a device after the mapper has resolved an inbound message from that client to
  the device. A device that never published through the mapper has no owner.
- Open **Mapping → Client relation outbound** to see and edit the relations. A new or changed relation can take up to
  an hour to take effect, because the mapper writes the relations to Cumulocity MQTT Service about once an hour.
- The setting needs an unsubscribe and subscribe of the microservice to take effect. See
  [Service configuration](/c8y-pkg-dynamic-mapper/introduction/service-configuration).

#### Outbound messages arrive late after a broker outage {#broker-outage}

- While the connector has no broker connection, the Dynamic Mapper leaves outbound messages in Cumulocity. They are
  published after the connector is connected again. Check the connector status under
  **Configuration → Connectors**.
- Search the microservice log for `paused its device WebSockets` and `resuming its device WebSockets` to see when a
  connector was held and released. See [Reading the microservice log](#microservice-log).
- If the messages never arrive after the connector is connected again, the outage was probably longer than
  Cumulocity keeps waiting Notification 2.0 messages. The messages are lost, and the Dynamic Mapper cannot recover
  them.
- Messages can arrive more than once after an outage. Make the receiving system tolerate duplicates.
- For the background and the list of connectors, see
  [Reliability settings](/c8y-pkg-dynamic-mapper/introduction/reliability-settings#broker-outage).

#### Connector disconnects repeatedly {#connector-disconnects}

- Check the broker's access logs for authentication or authorization errors.
- Verify the connector credentials, host, and port in the connector configuration. After an import, enter the
  secrets again, because exports contain `****` instead of passwords and tokens.
- For TLS connections, ensure the broker's certificate is trusted and the CA certificate is correctly configured
  in the connector.
- For MQTT connectors, use a unique client ID for each connector that connects to the same broker.
- Check the **Details & logs** page of the connector and **Monitoring → Service events** for TLS handshake or
  connection timeout errors. Both record entries only while **Send connector lifecycle** is on in the service
  configuration.
- A connector with status `RETRYING` is connected and retries a delayed subscription start automatically.

#### Enabling debug mode for a mapping {#debug-mode}

Debug mode logs detailed processing information for one mapping without enabling verbose logging globally. On a busy
tenant, raising the level globally buries the messages you care about.

In the mapping list, use the context menu (three-dot icon) to select **Enable debug** for a mapping. The entries of
that mapping then include the full payload at each stage, the individual substitutions applied, and `JS DEBUG:`
output from `console.debug()` in Smart Functions, which is otherwise suppressed. The **debug** label in the mapping
list opens the Service logs filtered to that mapping. The output also appears in the
[microservice log](#microservice-log). Disable debug mode after troubleshooting to avoid excessive log volume.

:::caution
Debug mode logs full payload content. Do not leave it enabled in production if payloads contain personally
identifiable information (PII) or secrets.
:::

#### Reading the microservice log {#microservice-log}

When the **Last error** column, Service events, and the monitoring counters do not explain a failure, the microservice log is the last and most
detailed source: it records every message the mapper processed, the decisions it took, and the stack trace of
anything that threw.

Open it in the **Administration** application under **Ecosystem → Microservices → dynamic-mapper-service → Logs**.

**Your tenant only subscribes to the Dynamic Mapper?** Then the microservice belongs to another tenant and you cannot
open its log in Administration. Open **Monitoring → Service logs** in the Dynamic Mapper instead (it needs
`ROLE_DYNAMIC_MAPPER_ADMIN`). It shows the lines that were logged for your tenant, provided the operator and the
tenant switched the collection on under **Service configuration → Monitoring**. See
[Service logs](/c8y-pkg-dynamic-mapper/introduction/monitoring#service-logs).

![Microservice log](../../../resources/image/Dynamic_Mapper_Monitoring_Microservice_Log.png "The Logs tab of the dynamic-mapper-service microservice in the Administration application, showing inbound processing, JS LOG lines from a Smart Function, and a WARN explaining why no request was created.")

Useful controls on that page:

- **From**: jump to the time the message arrived, rather than scrolling back through the buffer.
- **Auto refresh**: follow the log live while you publish a test message.
- **Download**: save the log for a bug report, or to search it with your own tools.

Every line is tagged with the tenant ID, so on a shared instance you can filter the log down to your own tenant.
The lines most worth looking for:

| Log line | What it tells you |
|---|---|
| `PROCESSING: message on topic: [...]` | The message reached the mapper and a mapping matched that topic. If this is missing, the problem is the connector or the topic, not the transformation. |
| `Incoming payload (patched) in onMessage()` | The payload as your Smart Function actually received it, after the mapper added its metadata. |
| `JS LOG: …` | Output from `console.log()` in your Smart Function, the same lines shown in the Console output panel of the mapping editor. See [Testing a Smart Function](/c8y-pkg-dynamic-mapper/introduction/define-mapping#testing-smart-function). |
| `onMessage function returned N complete message(s)` | How many Cumulocity objects your transformation produced. `0` means the transformation ran but built nothing. |
| `No requests generated from flow result` | Nothing was sent to Cumulocity, usually paired with a `WARN` above it giving the reason. |
| `JS CPU time limit exceeded` | A Smart Function hit the CPU limit and was stopped. See [Transformation errors](#transformation-errors). |

The `WARN` lines are normally the answer. For example, a mapping that produces nothing because the device does not
exist yet logs exactly that, and names the mapping it applies to:

```text
WARN  d.m.p.i.p.FlowResultInboundProcessor - Device with externalId 'ctrlx-48FC8D56…' (type 'c8y_Serial')
      not found in inventory and createNonExistingDevice is disabled - no request created for mapping
      'a9gzy85q'. Enable createNonExistingDevice or use an existing externalId.
```

By default the log records the processing steps above but not the full detail of each one. To see more, use
[debug mode](#debug-mode) for the one mapping you are investigating.

#### Reporting a problem {#reporting}

If you cannot resolve the problem, collect the following before you contact support or open an issue. It saves a
round trip.

- The Dynamic Mapper version and the connector type.
- The exported mapping (**Export all mappings** in the mapping list, or export the single mapping). Remove secrets first.
- A sample payload that reproduces the problem, and what you expected.
- The microservice log for the time of the test, taken with [debug mode](#debug-mode) on for that mapping, from
  the **Download** button.
- The statistic row of the mapping (**Received**, **Filtered**, **Errors**, **Last error**).

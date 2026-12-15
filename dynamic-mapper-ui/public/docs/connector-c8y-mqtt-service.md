---
title: Cumulocity MQTT Service connector
---

### Cumulocity MQTT Service connector {#c8y-mqtt-service-connector}

The **Cumulocity MQTT-Service** connector connects the mapper to the Cumulocity MQTT Service of the same tenant. It supports
inbound and outbound mappings. You can create only one instance per tenant.

The connection is preconfigured. The service fills in the service URL, the authentication, the timeouts, and the Pulsar
tenant and namespace from the microservice credentials when the connector connects. These values are hidden and read-only,
so creating a connector needs only a type, an identifier, and a name.

MQTT Service supports the QoS levels at most once and at least once. Exactly once is reduced to at least once. The connector
always processes inbound messages at least once, whatever QoS the mapping has.

| Property | Default | Description |
|---|---|---|
| **Redelivery delay (s)** | 60 | Seconds before a message that the mapper rejected is delivered again. |
| **Sparkplug host** | Off | Publishes Birth and Death certificates when the connector connects and disconnects. |
| **Sparkplug host ID** | tenant name | The host ID used in those certificates. Shown only when **Sparkplug host** is on. |
| **Wildcards in inbound topics** | On, read-only | `+` and `#` are allowed in inbound mapping topics. |
| **Wildcards in outbound topics** | On, read-only | `+` and `#` are allowed in outbound publish topics. |

Cumulocity MQTT Service supports Sparkplug B only partially, because it does not provide retained messages. See
[SparkPlug B](/c8y-pkg-dynamic-mapper/introduction/sparkplugb).

#### Will messages (inbound) {#c8y-mqtt-service-will-messages}

A device can connect to the MQTT Service with a will message. If the device disconnects unexpectedly, the MQTT Service
publishes that message for it. The connector delivers a will message like any other inbound message, on the topic the
device chose for it, so a mapping on that topic receives it. A clean disconnect sends no will message.

To treat a will message differently from regular data, use `$isWillMessage()` in the **Filter execution mapping** of an
inbound mapping. It returns `true` for a will message and `false` for every other message.

| Goal | Filter execution mapping |
|---|---|
| Handle only will messages, for example to set a device to unavailable | `$isWillMessage()` |
| Ignore will messages in a regular mapping | `$not($isWillMessage())` |
| Handle the will messages of one device | `$isWillMessage() and deviceId = "sensor01"` |

A common setup is two mappings on the same topic: one with `$not($isWillMessage())` that maps the regular data, and one
with `$isWillMessage()` that maps the will message, for example to an alarm or an event.

Things to know:

- `$isWillMessage()` works in the filter of inbound mappings only. A test message is never a will message, so a Dry
  Run or Live Test does not apply this filter. The mapping runs anyway, and the result shows a warning that the filter
  is active and whether it would pass or ignore the message in production. The editor's filter preview always
  evaluates `$isWillMessage()` as `false`. Test the filter itself with a real disconnect of a device that has a will message.
- In a Smart Function, use the filter to separate will messages from regular ones, as above. The Pulsar message
  properties, such as MQTT 5 user properties, are available as `property.<name>` in `msg.transportFields`. At most 50
  properties are passed on, so do not rely on `property.tx.lastWillMessage` there.
- The will message payload is whatever the device registered. The mapping reads it like any other payload.

#### Text and binary payloads (outbound)

A Smart Function or Java Extension can send text or binary instead of JSON (see [Any Payload](/c8y-pkg-dynamic-mapper/introduction/payload-types)). The message is
delivered to the device as bytes, unchanged. A content type is not sent.

# MQTT Service will messages

A device can connect to the Cumulocity MQTT Service with a will message. When it disconnects unexpectedly, the
MQTT Service publishes that message on the device's behalf and marks it with the Pulsar property
`tx.lastWillMessage`. The MQTT Service connector delivers it like any other message and flags it on the processing context. It also passes
the Pulsar properties (at most 50) as transport fields (`property.<name>`); the will marker is not guaranteed to be
among them, so use `$isWillMessage()` rather than reading it.

## Filtering in a mapping

The inbound execution filter has the function `$isWillMessage()`. It is true for a will message and false for every
other message and connector.

| Goal | Filter |
|------|--------|
| Handle only will messages, for example to set a device unavailable | `$isWillMessage()` |
| Ignore will messages in a regular mapping | `$not($isWillMessage())` |
| Will messages of one device | `$isWillMessage() and deviceId = "sensor01"` |

Use the same topic in two mappings, one with each filter, to treat a will message differently from regular data.
The function works in the execution filter of inbound mappings only. A test message is never a will message, so a Dry
Run or Live Test skips this filter, runs the mapping and adds a warning saying whether the filter would pass or ignore
the message in production. The editor's filter preview always evaluates it as false.

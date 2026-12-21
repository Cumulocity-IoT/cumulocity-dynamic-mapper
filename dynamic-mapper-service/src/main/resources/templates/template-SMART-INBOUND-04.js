// @ts-check
/**
 * @name Create either measurement or event
 * @description Create either measurement or event, with persistent state for message counting and error deduplication
 * @templateType INBOUND_SMART_FUNCTION
 * @targetAPI MEASUREMENT
 * @sampleTopic flowState/sensor-berlin-01
 * @mappingTopic flowState/+
 * @samplePayload
 *   {
 *     "messageId": "msg-001",
 *     "externalId": "sensor-berlin-01",
 *     "payloadType": "telemetry",
 *     "sensorData": {
 *       "temp_val": 23.5
 *     }
 *   }
 *
 * Demonstrates two state use cases:
 * 1. Message counters — telemetryCount counts every telemetry message; errorCount counts the error events the
 *    mapping emits, so a suppressed duplicate is not counted
 * 2. Error deduplication — suppress consecutive duplicate error events
 *
 * Sample payload (telemetry)
 * {
 *     "messageId": "msg-001",
 *     "externalId": "sensor-berlin-01",
 *     "payloadType": "telemetry",
 *     "sensorData": {
 *         "temp_val": 23.5
 *     }
 * }
 * Sample payload (error)
 * {
 *     "messageId": "msg-002",
 *     "externalId": "sensor-berlin-01",
 *     "payloadType": "error",
 *     "logMessage": "Sensor malfunction detected"
 * }
 * topic 'flowState/sensor-berlin-01'
*/

/**
 * @param {import('@c8y/dynamic-mapper-smart-function').DynamicMapperDeviceMessage} msg
 * @param {import('@c8y/dynamic-mapper-smart-function').SmartFunctionContext} context
 */
function onMessage(msg, context) {
    var payload = msg.payload;

    console.log("Payload Raw: " + JSON.stringify(payload));
    console.log("Payload messageId: " + payload["messageId"]);

    // Prefer context clientId (MQTT client id), fall back to payload field
    var externalId = context.getClientId() || payload["externalId"];
    // Prefer timestamp from payload; fall back to connector receive time
    var time = payload["time"] || msg.time;

    // --- Load persistent state ---
    var telemetryCount = context.getState("telemetryCount") || 0;
    var errorCount     = context.getState("errorCount")     || 0;
    var lastErrorMsg   = context.getState("lastErrorMsg")   || null;

    const payloadType = payload["payloadType"];
    var result;

    if (payloadType == "telemetry") {
        // --- Update telemetry counter ---
        telemetryCount = telemetryCount + 1;
        context.setState("telemetryCount", telemetryCount);

        console.log("Telemetry message #" + telemetryCount);

        result = {
            cumulocityType: "measurement",
            action: "create",
            payload: {
                "time": time,
                "type": "c8y_TemperatureMeasurement",
                "c8y_Steam": {
                    "Temperature": {
                        "unit": "C",
                        "value": payload["sensorData"]["temp_val"]
                    }
                }
            },
            externalSource: [{"type": "c8y_Serial", "externalId": externalId}]
        };

    } else {
        // --- Error deduplication: suppress if same message as last time ---
        var currentErrorMsg = payload["logMessage"];

        if (currentErrorMsg === lastErrorMsg) {
            console.log("Suppressing duplicate error event: '" + currentErrorMsg +
                "' (errorCount=" + errorCount + ")");
            return [];
        }

        // --- Update error state ---
        errorCount = errorCount + 1;
        context.setState("errorCount",   errorCount);
        context.setState("lastErrorMsg", currentErrorMsg);

        console.log("Error message #" + errorCount + ": " + currentErrorMsg);

        result = {
            cumulocityType: "event",
            action: "create",
            payload: {
                "time":     time,
                "type":     "c8y_ErrorEvent",
                "text":     currentErrorMsg,
                "severity": "MAJOR",
                "status":   "ACTIVE"
            },
            externalSource: [{"type": "c8y_Serial", "externalId": externalId}]
        };
    }

    console.log("State: telemetryCount=" + telemetryCount + ", errorCount=" + errorCount +
        ", lastErrorMsg=" + lastErrorMsg);

    return result;
}

export {onMessage};

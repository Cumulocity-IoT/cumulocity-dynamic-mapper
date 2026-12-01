#!/bin/bash
#
# test-outbound-extension-anypayload.sh
#
# Integration test for an outbound mapping of type ANY_PAYLOAD with a Java extension
# (ProcessorExtensionSmartOutbound07, event "OperationToTextCommand").
# A Cumulocity operation carries a device command; the extension returns it as a RAW TEXT string
# (a Queclink "AT+GTUPD=...$"). The broker must receive the exact bytes: no quotes and no JSON
# wrapping. The payload is compared as hex (mosquitto_sub -F %x), so any added quote, newline or
# re-encoding fails the test.
#
# Prerequisites: mapper service running, MQTT connector active, c8y CLI authenticated,
#                mosquitto_sub, jq, and the dynamic-mapper-extension package deployed with the
#                OperationToTextCommand extension (the test is skipped if it is missing).
# Usage: ./test-outbound-extension-anypayload.sh [--keep]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
INTEGRATION_DIR="$(cd "${SCRIPT_DIR}/../../.." && pwd)"
# shellcheck source=../../../test-harness.sh
source "${INTEGRATION_DIR}/test-harness.sh"

TEST_TITLE="Any Payload outbound Java extension: Operation → raw text"

SUBSCRIPTION_NAME="DynamicMapperStaticDeviceSubscription"
DEVICE_NAME="dmtest-out-anyp-ext-$(date +%s)"
DEVICE_TYPE="dmtest-out-type"
EXT_ID="$DEVICE_NAME"
DEVICE_ID=""
MAPPING_ID=""
TEXT_FILE=""
ERR_FILE=""
TEXT_PID=""

# A command that would be damaged by any JSON handling: it ends with "$", has commas and a URL.
# The extension adds the "AT+" prefix.
COMMAND_BODY='GTUPD=gv300,0,,,http://example.com/fw.bin,,,$'
EXPECTED_TEXT="AT+${COMMAND_BODY}"

cleanup() {
    dm_info "Cleaning up ..."
    [ -n "$TEXT_PID" ] && kill "$TEXT_PID" 2>/dev/null || true
    [ -n "$TEXT_FILE" ] && rm -f "$TEXT_FILE" || true
    [ -n "$ERR_FILE" ] && rm -f "$ERR_FILE" || true
    [ -n "$MAPPING_ID" ] && dm_delete_mapping "$MAPPING_ID" 2>/dev/null || true
    [ -n "$DEVICE_ID" ] && dm_delete_static_subscription "$DEVICE_ID" "$SUBSCRIPTION_NAME" 2>/dev/null || true
    if [ -n "${EXT_ID:-}" ]; then
        c8y identity delete --name "$EXT_ID" --type "c8y_Serial" 2>/dev/null || true
    fi
    [ -n "$DEVICE_ID" ] && dm_delete_device "$DEVICE_ID" || true
    dm_info "Cleanup complete"
}

dm_parse_args "$@"
dm_register_cleanup cleanup

dm_banner "$TEST_TITLE"

dm_step 1 "Validating environment"
dm_test_setup_and_validate
dm_validate_only_exit
dm_require_extension "OperationToTextCommand" "OUTBOUND"

dm_step 2 "Creating test device (with agent fragment for operations)"
dm_create_device "$DEVICE_NAME" "$DEVICE_TYPE"
DEVICE_ID=$_DM_LAST_DEVICE_ID
dm_info "Device id: $DEVICE_ID"

c8y identity create \
    --name "$EXT_ID" \
    --type "c8y_Serial" \
    --device "$DEVICE_ID" \
    --output json >/dev/null 2>&1 || dm_warn "External id may already exist: $EXT_ID"
# Operations require the com_cumulocity_model_Agent fragment on the device
c8y inventory update --id "$DEVICE_ID" \
    --data '{"com_cumulocity_model_Agent":{}}' \
    --output json >/dev/null

dm_step 3 "Creating static OPERATION subscription for the device"
dm_create_static_subscription_must "OPERATION" "$DEVICE_ID" "$DEVICE_NAME"
dm_wait 3

dm_step 4 "Creating the outbound ANY_PAYLOAD Java extension mapping"
MAPPING_JSON=$(jq -cn \
    --arg name       "test-outbound-anyp-ext-$$" \
    --arg identifier "obape$$" \
    --argjson extension "$_DM_RESOLVED_EXTENSION" \
    '{
      name: $name,
      identifier: $identifier,
      publishTopic: "command/+",
      publishTopicSample: "command/berlin_01",
      targetAPI: "OPERATION",
      direction: "OUTBOUND",
      mappingType: "ANY_PAYLOAD",
      transformationType: "EXTENSION_JAVA",
      filterMapping: "$exists(c8y_Command)",
      extension: $extension,
      sourceTemplate: "{}",
      targetTemplate: "{}",
      substitutions: [],
      active: false,
      debug: false,
      useExternalId: true,
      externalIdType: "c8y_Serial",
      qos: "AT_LEAST_ONCE"
    }')

dm_create_mapping "$MAPPING_JSON"
MAPPING_ID="$_DM_LAST_MAPPING_ID"
dm_success "Outbound ANY_PAYLOAD Java extension mapping created: $MAPPING_ID"

dm_step 5 "Deploying and activating the mapping"
dm_deploy_mapping_to_mqtt_connector "$MAPPING_ID"
dm_activate_mapping "$MAPPING_ID"

dm_step 6 "Verifying the mapping configuration"
MAPPING_CONFIG=$(dm_api GET "/mapping/$MAPPING_ID" 2>/dev/null || echo '{}')
EXT_EVENT=$(echo "$MAPPING_CONFIG" | jq -r '.extension.eventName // empty')
EXT_FQN=$(echo "$MAPPING_CONFIG" | jq -r '.extension.fqnClassName // empty')
_ext_match=false
if [ "$EXT_EVENT" = "OperationToTextCommand" ] || [[ "$EXT_FQN" == *".ProcessorExtensionSmartOutbound07" ]]; then
    _ext_match=true
fi
dm_assert_eq "Text-command extension configured (event=${EXT_EVENT:-n/a} fqn=${EXT_FQN:-n/a})" "true" "$_ext_match"
BASELINE=$(dm_mapping_received_count "$MAPPING_ID")
dm_info "Baseline messagesReceived=$BASELINE"

TEXT_TOPIC="command/$EXT_ID"

# In C8Y MQTT Service mode the connector and mosquitto_sub share one certificate CN (one connection
# allowed), so a subscriber would disconnect the connector. Only messagesReceived is verified there.
_SKIP_MQTT_CHECK=false
if [ "${_DM_MQTT_SVC_MODE:-false}" = "true" ]; then
    dm_info "MQTT Service mode: skipping mosquitto_sub (cert-CN conflict); will verify via messagesReceived only"
    _SKIP_MQTT_CHECK=true
fi

TEXT_FILE=$(mktemp)
ERR_FILE=$(mktemp)

dm_step 7 "Subscribing to the output topic"
READY_TEXT="subscriber-ready"
if [ "$_SKIP_MQTT_CHECK" = "false" ]; then
    # One subscriber for several messages, hex output: the exact bytes of every payload (mosquitto_sub ends
    # each message with a newline; blank lines are ignored below).
    _host="${MQTT_HOST:-broker.hivemq.com}"; _port="${MQTT_PORT:-1883}"
    _sub_args=(-h "$_host" -p "$_port" -t "$TEXT_TOPIC" -q 1 -W 60 -F "%x")
    _dm_mqtt_append_auth_args _sub_args "dmtest-sub-$$-${RANDOM}"
    _dm_mqtt_append_tls_args _sub_args
    mosquitto_sub "${_sub_args[@]}" >"$TEXT_FILE" 2>>"$ERR_FILE" &
    TEXT_PID=$!
    # A public broker can take several seconds to accept the subscriber, and a message published before
    # that is not delivered to it: publish a marker until the subscriber receives it.
    SUB_READY=false
    for _i in $(seq 1 20); do
        _DM_MQTT_SKIP_CONNECTOR_CHECK=true dm_mqtt_publish "$TEXT_TOPIC" "$READY_TEXT" 1 >/dev/null 2>&1 || true
        sleep 1
        if grep -q "^$(dm_hex_of "$READY_TEXT")\$" "$TEXT_FILE"; then SUB_READY=true; break; fi
    done
    [ "$SUB_READY" = "true" ] || dm_error "Test subscriber did not connect to ${MQTT_HOST:-broker.hivemq.com}"
fi

dm_step 8 "Creating the operation that carries the command"
c8y operations create \
    --device "$DEVICE_ID" \
    --description "Any Payload command (Java extension)" \
    --data "$(jq -cn --arg text "$COMMAND_BODY" '{c8y_Command:{text:$text}}')" \
    --output json >/dev/null
dm_success "Operation created"

dm_step 9 "Verifying the outbound result"
if [ "$_SKIP_MQTT_CHECK" = "true" ]; then
    dm_wait 8 "outbound notification processing"
    dm_assert_mapping_received_gt "Outbound mapping processed the operation" "$MAPPING_ID" "$BASELINE"
    dm_info "MQTT Service mode: payload content check skipped (cert-CN conflict with connector)"
else
    # Wait for the command (the marker lines are not it), then stop the subscriber
    for _i in $(seq 1 30); do
        grep -v -e "^$(dm_hex_of "$READY_TEXT")\$" -e '^[[:space:]]*$' "$TEXT_FILE" | grep -q . && break
        sleep 1
    done
    kill "$TEXT_PID" 2>/dev/null || true
    wait "$TEXT_PID" 2>/dev/null || true
    TEXT_PID=""

    dm_assert_mapping_received_gt "Outbound mapping processed the operation" "$MAPPING_ID" "$BASELINE"

    # The first message that is not a readiness marker
    ACTUAL_TEXT_HEX=$(grep -v -e "^$(dm_hex_of "$READY_TEXT")\$" -e '^[[:space:]]*$' "$TEXT_FILE" | head -1 | tr -d '[:space:]')
    dm_info "Text payload (hex): $ACTUAL_TEXT_HEX"

    # The command must arrive byte for byte: a JSON-wrapped string would start with a quote (0x22),
    # and a payload serialized by the mapper would differ in length.
    dm_assert_eq "Raw text command arrives exactly as returned" "$(dm_hex_of "$EXPECTED_TEXT")" "$ACTUAL_TEXT_HEX"
    dm_assert_ne "Text payload is not JSON-quoted" "22" "${ACTUAL_TEXT_HEX:0:2}"
fi

dm_done "$TEST_TITLE"
dm_print_summary

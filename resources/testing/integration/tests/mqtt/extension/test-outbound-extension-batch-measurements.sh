#!/bin/bash
#
# test-outbound-extension-batch-measurements: outbound batching from a Java extension (context.collectNative)
#
# Extension under test: ProcessorExtensionBatchMeasurements (event "BatchMeasurements"). Each Cumulocity
# measurement of a device is held back until 3 have arrived, then ONE message with a JSON array of all
# three, ordered by time, is published to measurements/batch/<device id>.
#
#   1. 2 measurements                  → nothing is published (the batch is not full)
#   2. a 3rd measurement               → exactly one message: an array of 3 readings, ordered by time,
#                                        with the right values and unit
#
# In c8y-mqtt-service mode the connector and mosquitto_sub share one certificate CN, so a subscriber would
# disconnect the connector: the test is skipped there.
#
# Prerequisites: mapper service running with the extension deployed, MQTT connector active,
#                c8y CLI authenticated, mosquitto_sub and jq installed
# Usage: ./test-outbound-extension-batch-measurements.sh [--cleanup|--keep|--validate-only]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
INTEGRATION_DIR="$(cd "${SCRIPT_DIR}/../../.." && pwd)"
# shellcheck source=../../../test-harness.sh
source "${INTEGRATION_DIR}/test-harness.sh"

TEST_TITLE="Extension: outbound batch (context.collectNative) → one message with 3 measurements"

SUBSCRIPTION_NAME="DynamicMapperStaticDeviceSubscription"
DEVICE_NAME="dmtest-out-batch-ext-$(date +%s)"
DEVICE_TYPE="dmtest-out-type"
EXT_ID="$DEVICE_NAME"
DEVICE_ID=""
MAPPING_ID=""
OUT_FILE=""
ERR_FILE=""
SUB_PID=""

cleanup() {
    dm_info "Cleaning up ..."
    [ -n "$SUB_PID" ] && kill "$SUB_PID" 2>/dev/null || true
    [ -n "$OUT_FILE" ] && rm -f "$OUT_FILE" || true
    [ -n "$ERR_FILE" ] && rm -f "$ERR_FILE" || true
    [ -n "$MAPPING_ID" ] && dm_delete_mapping "$MAPPING_ID" 2>/dev/null || true
    [ -n "$DEVICE_ID" ] && dm_delete_static_subscription "$DEVICE_ID" "$SUBSCRIPTION_NAME" 2>/dev/null || true
    c8y identity delete --name "$EXT_ID" --type "c8y_Serial" 2>/dev/null || true
    [ -n "$DEVICE_ID" ] && dm_delete_device "$DEVICE_ID" || true
    dm_info "Cleanup complete"
}

dm_parse_args "$@"
dm_register_cleanup cleanup

dm_banner "$TEST_TITLE"

dm_step 1 "Validating environment"
dm_test_setup_and_validate
dm_validate_only_exit
if [ "${_DM_MQTT_SVC_MODE:-false}" = "true" ]; then
    dm_skip_exit "mosquitto_sub shares the connector's certificate CN in c8y-mqtt-service mode"
fi
command -v mosquitto_sub >/dev/null 2>&1 || dm_skip_exit "mosquitto_sub is required"
dm_require_extension "BatchMeasurements" "OUTBOUND"

dm_step 2 "Creating test device"
dm_create_device "$DEVICE_NAME" "$DEVICE_TYPE"
DEVICE_ID=$_DM_LAST_DEVICE_ID
dm_info "Device id: $DEVICE_ID"
c8y identity create --name "$EXT_ID" --type "c8y_Serial" --device "$DEVICE_ID" \
    --output json >/dev/null 2>&1 || dm_warn "External id may already exist: $EXT_ID"

dm_step 3 "Creating static MEASUREMENT subscription for the device"
dm_create_static_subscription_must "MEASUREMENT" "$DEVICE_ID" "$DEVICE_NAME"
dm_wait 3

dm_step 4 "Creating the outbound Java extension mapping"
MAPPING_JSON=$(jq -cn \
    --arg name "test-outbound-batch-ext-$$" --arg identifier "obbe$$" --arg dev "$DEVICE_ID" \
    --argjson extension "$_DM_RESOLVED_EXTENSION" \
    '{
      name: $name,
      identifier: $identifier,
      publishTopic: "measurements/batch/+",
      publishTopicSample: ("measurements/batch/" + $dev),
      targetAPI: "MEASUREMENT",
      direction: "OUTBOUND",
      mappingType: "ANY_PAYLOAD",
      transformationType: "EXTENSION_JAVA",
      filterMapping: "$exists(c8y_TemperatureMeasurement)",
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

dm_step 5 "Deploying and activating"
dm_deploy_mapping_to_mqtt_connector "$MAPPING_ID"
dm_activate_mapping "$MAPPING_ID"
dm_wait 3

TOPIC="measurements/batch/$DEVICE_ID"
OUT_FILE=$(mktemp)
ERR_FILE=$(mktemp)

create_measurement() {   # <time> <value>
    c8y measurements create --device "$DEVICE_ID" --type "c8y_TemperatureMeasurement" --time "$1" \
        --data "$(jq -cn --argjson v "$2" '{c8y_TemperatureMeasurement:{T:{value:$v,unit:"C"}}}')" \
        --output json >/dev/null
}

subscribe() {   # <timeout> : background subscriber for one message on the batch topic
    : >"$OUT_FILE"
    ( dm_mqtt_subscribe_one "$TOPIC" "$1" >"$OUT_FILE" 2>>"$ERR_FILE" ) &
    SUB_PID=$!
    sleep 2
}

STAMP_S="$(date -u +%Y-%m-%dT%H:%M:%S)"
T1="${STAMP_S}.100Z"; T2="${STAMP_S}.200Z"; T3="${STAMP_S}.300Z"

dm_step 6 "Two measurements: the batch is not full"
subscribe 15
create_measurement "$T1" 21.5
create_measurement "$T2" 22.5
set +e; wait "$SUB_PID"; set -e
SUB_PID=""
dm_assert_eq "Nothing is published for a partial batch" "0" "$(grep -c . "$OUT_FILE" || true)"

dm_step 7 "A third measurement completes the batch"
subscribe 40
create_measurement "$T3" 23.5
set +e; wait "$SUB_PID"; SUB_RC=$?; set -e
SUB_PID=""
if [ "$SUB_RC" -ne 0 ]; then
    dm_warn "mosquitto_sub exit code $SUB_RC; stderr: $(tr '\n' ' ' <"$ERR_FILE" | head -c 400)"
fi
BATCH=$(cat "$OUT_FILE")
dm_info "Batch payload: $BATCH"
dm_assert_eq "A message was published for the full batch" "0" "$SUB_RC"
dm_assert_eq "The payload is an array of 3 readings" "3" "$(printf '%s' "$BATCH" | jq 'length' 2>/dev/null || echo 0)"
dm_assert_eq "Readings are ordered by time" "21.5,22.5,23.5" \
    "$(printf '%s' "$BATCH" | jq -r '[.[].value] | join(",")' 2>/dev/null || true)"
dm_assert_eq "Reading unit" "C" "$(printf '%s' "$BATCH" | jq -r '.[0].unit // empty' 2>/dev/null || true)"
dm_assert_eq "First reading carries its time (to the second)" "${T1:0:19}" \
    "$(printf '%s' "$BATCH" | jq -r '.[0].time // empty' 2>/dev/null | cut -c1-19)"

dm_done "$TEST_TITLE"
dm_print_summary

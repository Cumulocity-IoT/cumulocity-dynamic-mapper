#!/bin/bash
#
# test-inbound-extension-collect-measurement: N:1 collection from a Java extension (context.collectNative)
#
# Extension under test: ProcessorExtensionCollectMeasurement. A device reports temperature and humidity
# in separate messages with the same timestamp; the extension holds the first back and creates one
# measurement with both fragments when the second arrives.
#
#   1. temperature + humidity of timestamp T1, published at the same time → exactly ONE measurement
#      with c8y_Temperature.T and c8y_Humidity.H (collectNative is atomic: one message gets the group)
#   2. temperature of timestamp T2 only                                   → no measurement yet
#   3. humidity of timestamp T2                                           → a second measurement
#   4. temperature of T1 again                                            → opens a new group, no measurement
#
# The extension takes the client id from the MQTT context when there is one. With a fixed client id
# (c8y-mqtt-service mode) the device would not be the one named in the payload, so the test is skipped there.
#
# Prerequisites: mapper service running with the extension deployed, MQTT connector active,
#                c8y CLI authenticated, mosquitto_pub and jq installed
# Usage: ./test-inbound-extension-collect-measurement.sh [--cleanup|--keep|--validate-only]

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
INTEGRATION_DIR="$(cd "${SCRIPT_DIR}/../../.." && pwd)"
# shellcheck source=../../../test-harness.sh
source "${INTEGRATION_DIR}/test-harness.sh"

TEST_TITLE="Extension: N:1 collect (context.collectNative) → one Measurement"

EXT_ID="dmtest-ext-collect-$(date +%s)"
MAPPING_ID=""

dm_parse_args "$@"

cleanup() {
    dm_info "Cleaning up test resources ..."
    [ -n "$MAPPING_ID" ] && dm_delete_mapping "$MAPPING_ID" 2>/dev/null || true
    local _id
    _id=$(dm_lookup_device_by_ext_id "$EXT_ID" "c8y_Serial") || true
    if [ -n "${_id:-}" ]; then
        c8y identity delete --name "$EXT_ID" --type "c8y_Serial" 2>/dev/null || true
        c8y inventory delete --id "$_id" 2>/dev/null || true
    fi
}

dm_register_cleanup cleanup

dm_banner "$TEST_TITLE"

dm_step 1 "Validating environment"
dm_test_setup_and_validate
dm_validate_only_exit
if [ "${_DM_MQTT_SVC_MODE:-false}" = "true" ]; then
    dm_skip_exit "The client id is fixed by the certificate in c8y-mqtt-service mode"
fi
dm_require_extension "CollectMeasurement" "INBOUND"

dm_step 2 "Creating mapping with the CollectMeasurement extension"
MAPPING_JSON=$(jq -cn \
    --arg name "test-ext-collect-$$" --arg identifier "ext-collect-$$" --arg extId "$EXT_ID" \
    --argjson extension "$_DM_RESOLVED_EXTENSION" \
    '{
      name: $name,
      identifier: $identifier,
      mappingTopic: "dmtest/ext/collect/+",
      mappingTopicSample: ("dmtest/ext/collect/" + $extId),
      targetAPI: "MEASUREMENT",
      direction: "INBOUND",
      mappingType: "ANY_PAYLOAD",
      transformationType: "EXTENSION_JAVA",
      extension: $extension,
      sourceTemplate: "{}",
      targetTemplate: "{}",
      active: false,
      debug: false,
      createNonExistingDevice: true,
      useExternalId: true,
      externalIdType: "c8y_Serial",
      genericDeviceIdentifier: "_IDENTITY_.externalId",
      qos: "AT_LEAST_ONCE"
    }')
dm_create_mapping "$MAPPING_JSON"
MAPPING_ID="$_DM_LAST_MAPPING_ID"

dm_step 3 "Deploying and activating"
dm_deploy_mapping_to_mqtt_connector "$MAPPING_ID"
dm_activate_mapping "$MAPPING_ID"
dm_assert_mqtt_topics_active "$MAPPING_ID"

STAMP_S="$(date -u +%Y-%m-%dT%H:%M:%S)"
T1="${STAMP_S}.000Z"
T2="${STAMP_S}.500Z"

publish_item() {   # <time> <sensor> <value>
    dm_mqtt_publish "dmtest/ext/collect/$EXT_ID" \
        "$(jq -cn --arg c "$EXT_ID" --arg t "$1" --arg s "$2" --argjson v "$3" \
            '{clientId:$c,time:$t,sensor:$s,value:$v}')" 1
}

measurements() {   # number of collected measurements of the device
    local _id
    _id=$(dm_lookup_device_by_ext_id "$EXT_ID" "c8y_Serial" 2>/dev/null) || true
    [ -z "${_id:-}" ] && { echo 0; return; }
    c8y measurements list --device "$_id" --type "c8y_TemperatureMeasurement" --pageSize 50 --output json 2>/dev/null | jq -s 'length'
}

dm_step 4 "Publishing temperature and humidity of ${T1} at the same time"
publish_item "$T1" temperature 22.5 >/dev/null &
publish_item "$T1" humidity 55 >/dev/null &
wait
dm_assert_measurement_present "One measurement for the complete group" "$EXT_ID" "c8y_Serial" 1 40
sleep 5   # a second measurement, if both messages had received the group, has arrived by now
dm_assert_eq "Exactly one measurement, not one per message" "1" "$(measurements)"

dm_step 5 "Checking the fragments"
LATEST=$(dm_get_latest_measurement "$EXT_ID" "c8y_Serial" "c8y_TemperatureMeasurement")
# Numeric comparison: the extension stores doubles, so the measurement holds 55.0 for a published 55
dm_assert_num_eq "Temperature value" "22.5" "$(printf '%s' "$LATEST" | jq -r '.c8y_Temperature.T.value // empty')"
dm_assert_num_eq "Humidity value" "55" "$(printf '%s' "$LATEST" | jq -r '.c8y_Humidity.H.value // empty')"
dm_assert_eq "Humidity unit" "%" "$(printf '%s' "$LATEST" | jq -r '.c8y_Humidity.H.unit // empty')"

dm_step 6 "Publishing only the temperature of ${T2}"
publish_item "$T2" temperature 23.5
sleep 8
dm_assert_eq "An incomplete group creates no measurement" "1" "$(measurements)"

dm_step 7 "Publishing the humidity of ${T2}"
publish_item "$T2" humidity 60
dm_assert_measurement_present "Second measurement after the group completed" "$EXT_ID" "c8y_Serial" 2 40
dm_assert_eq "Two measurements in total" "2" "$(measurements)"

dm_step 8 "Temperature of the first timestamp again"
publish_item "$T1" temperature 99
sleep 8
dm_assert_eq "A handed-out group is not completed again by one value" "2" "$(measurements)"

dm_done "$TEST_TITLE"
dm_print_summary

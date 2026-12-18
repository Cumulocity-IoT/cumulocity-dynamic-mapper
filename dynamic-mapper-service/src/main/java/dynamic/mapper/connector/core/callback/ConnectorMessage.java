/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *  @authors Christof Strack, Stefan Witschel
 *
 */

package dynamic.mapper.connector.core.callback;

import java.util.Map;

import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Builder
public class ConnectorMessage {
    private byte[] payload;

    private String key;

    private String[] headers;

    /**
     * Broker-specific message metadata (Kafka headers, Pulsar properties, AMQP headers, ...), see
     * {@link TransportMetadata}. Delivered to Smart Functions and extensions as transport fields.
     * Null if the connector has none.
     */
    private Map<String, String> metadata;

    @NotNull
    private String tenant;

    private String topic;

    private String clientId;

    @NotNull
    private String connectorIdentifier;

    private Boolean sendPayload;

    /**
     * True if the connector knows the message is the will message of a device that disconnected unexpectedly.
     * Set by the MQTT Service callback only, from the Pulsar property {@code tx.lastWillMessage}; a separate
     * field because {@link #metadata} is capped and carries untrusted properties of any Pulsar connector.
     */
    private Boolean willMessage;

    /** True for a message created by the mapping editor's test panel (Dry Run or Live Test). */
    private Boolean testRun;

    /**
     * Set only for a live test (send=true) of an inbound mapping: prefix added to every external ID
     * the mapping produces, so the test runs against a device registered under "d11r_liveTest_" + externalId and
     * can never write to the real device that owns the unprefixed external ID.
     */
    private String testExternalIdPrefix;

    /**
     * Set only for the dry run that finds the external ID of a Live Test: the inventory lookups of a Smart Function
     * (getManagedObject, getManagedObjectByExternalId) or Java extension (getManagedObjectAsMap) then read the real
     * inventory instead of the mock, so a mapping that enriches from the inventory can tell which device it
     * addresses. Everything else of the run
     * stays a dry run: nothing is created or written.
     */
    private Boolean readRealInventory;

    /** C8Y source device ID carried for outbound explorer filtering. */
    private String sourceId;
}

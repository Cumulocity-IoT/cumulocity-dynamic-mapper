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

package dynamic.mapper.connector.webhook;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.connector.core.ConnectorPropertyBuilder;
import dynamic.mapper.connector.core.ConnectorPropertyGroup;
import dynamic.mapper.connector.core.ConnectorSpecification;
import dynamic.mapper.connector.core.ConnectorSpecificationBuilder;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.core.ConnectorClientServices;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.Direction;
import dynamic.mapper.processor.inbound.InboundMessageDispatcher;
import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.List;

/**
 * WebHookInternal Connector Client.
 * Specialized webhook connector for internal Cumulocity REST API communication.
 * Automatically configured with microservice credentials and internal endpoints.
 * Supports POST, PUT, PATCH, and DELETE methods for Cumulocity API operations.
 */
@Slf4j
public class WebHookInternal extends WebHook {

    /** Targets the platform itself with preconfigured values; there is nothing for a user to verify. */
    @Override
    public boolean supportsConnectionTest() {
        return false;
    }

    /**
     * Default constructor
     */
    public WebHookInternal() {
        super();
        this.connectorType = ConnectorType.WEB_HOOK_INTERNAL;
        this.connectorSpecification = createConnectorSpecification();
    }

    /**
     * Full constructor with dependencies
     */
    public WebHookInternal(ServiceRegistry serviceRegistry,
            ConnectorClientServices services,
            ConnectorRegistry connectorRegistry,
            ConnectorConfiguration connectorConfiguration,
            InboundMessageDispatcher dispatcher,
            String additionalSubscriptionIdTest,
            String tenant) {
        super(serviceRegistry, services, connectorRegistry, connectorConfiguration,
                dispatcher, additionalSubscriptionIdTest, tenant);
        this.connectorType = ConnectorType.WEB_HOOK_INTERNAL;
        // Update the specification name and description without replacing the entire specification
        // The parent constructor already configured all properties via configureCumulocityInternal()
        updateConnectorSpecificationMetadata();
    }

    /**
     * Update the connector specification metadata (name and description)
     * without replacing the entire specification that was configured by the parent
     */
    private void updateConnectorSpecificationMetadata() {
        if (this.connectorSpecification != null) {
            // Use reflection or create a new specification with the existing properties
            String name = "Cumulocity API";
            String description = "Internal connector to use the Cumulocity REST API. " +
                    "Automatically configured with microservice credentials and internal endpoints. " +
                    "This connector enables direct communication with Cumulocity platform services " +
                    "for creating, updating, and deleting managed objects, events, alarms, and measurements. " +
                    "Supports POST, PUT, PATCH, and DELETE methods.";

            // Create new specification with updated metadata but keeping existing properties
            this.connectorSpecification = new ConnectorSpecification(
                    name,
                    description,
                    ConnectorType.WEB_HOOK_INTERNAL,
                    this.connectorSpecification.isSingleton(),
                    this.connectorSpecification.getProperties(),
                    this.connectorSpecification.isSupportsMessageContext(),
                    this.connectorSpecification.getSupportedDirections());
        }
    }

    /**
     * Create WebHookInternal connector specification
     * This connector is pre-configured for internal Cumulocity communication
     */
    private ConnectorSpecification createConnectorSpecification() {
        return ConnectorSpecificationBuilder
                .create("Cumulocity API", ConnectorType.WEB_HOOK_INTERNAL)
                .description("Internal connector to use the Cumulocity REST API. " +
                        "Automatically configured with microservice credentials and internal endpoints. " +
                        "This connector enables direct communication with Cumulocity platform services " +
                        "for creating, updating, and deleting managed objects, events, alarms, and measurements. " +
                        "Supports POST, PUT, PATCH, and DELETE methods.")
                .supportsMessageContext(true)
                .supportedDirections(supportedDirections())

                // Hidden property that is always true for internal connector
                .property("cumulocityInternal", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.CONNECTION)
                        .order(0)
                        .description("This connector automatically connects to the Cumulocity instance the mapper is deployed to.")
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(true))

                // Wildcard support (read-only and hidden)
                .property("supportsWildcardInTopicInbound", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.ADVANCED)
                        .order(1)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(true))

                .property("supportsWildcardInTopicOutbound", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.ADVANCED)
                        .order(2)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(true))

                .build();
    }

    @Override
    public List<Direction> supportedDirections() {
        return Collections.singletonList(Direction.OUTBOUND);
    }
}

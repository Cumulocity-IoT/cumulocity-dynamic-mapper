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

package dynamic.mapper.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.model.Agent;
import com.cumulocity.model.ID;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.sdk.client.SDKException;
import com.cumulocity.sdk.client.inventory.InventoryFilter;

import dynamic.mapper.core.facade.IdentityFacade;
import dynamic.mapper.core.facade.InventoryFacade;
import dynamic.mapper.model.device.DeviceToClientMapRepresentation;
import dynamic.mapper.model.MapperServiceRepresentation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
@RequiredArgsConstructor
public class DeviceBootstrapService {

    private final InventoryFacade inventoryApi;
    private final IdentityFacade identityApi;
    private final MicroserviceSubscriptionsService subscriptionsService;

    @Value("${application.version}")
    private String version;

    public ManagedObjectRepresentation initializeMapperServiceRepresentation(String tenant, 
            IdentityResolver identityResolver) {
        ExternalIDRepresentation mapperServiceIdRepresentation = identityResolver.resolveExternalId2GlobalId(
                tenant, new ID(null, MapperServiceRepresentation.AGENT_ID), false);

        ManagedObjectRepresentation amo = new ManagedObjectRepresentation();

        if (mapperServiceIdRepresentation != null) {
            amo = inventoryApi.get(mapperServiceIdRepresentation.getManagedObject().getId(), false);
            log.info("{} - Agent with external ID [{}] already exists, sourceId: {}", tenant,
                    MapperServiceRepresentation.AGENT_ID, amo.getId().getValue());
        } else {
            amo = createMapperServiceAgent(tenant);
        }
        return amo;
    }

    private ManagedObjectRepresentation createMapperServiceAgent(String tenant) {
        ManagedObjectRepresentation amo = new ManagedObjectRepresentation();
        amo.setName(MapperServiceRepresentation.AGENT_NAME);
        amo.setType(MapperServiceRepresentation.AGENT_TYPE);
        amo.set(new Agent());
        
        HashMap<String, String> agentFragments = new HashMap<>();
        agentFragments.put("name", "Dynamic Mapper");
        agentFragments.put("version", version);
        agentFragments.put("url", "https://github.com/Cumulocity-IoT/cumulocity-dynamic-mapper");
        agentFragments.put("maintainer", "Open-Source");
        amo.set(agentFragments, "c8y_Agent");
        
        amo.setProperty(MapperServiceRepresentation.MAPPING_FRAGMENT, new ArrayList<>());
        amo = inventoryApi.create(amo, false);
        
        log.info("{} - Agent has been created with ID {}", tenant, amo.getId());
        
        ExternalIDRepresentation externalAgentId = identityApi.create(amo,
                new ID("c8y_Serial", MapperServiceRepresentation.AGENT_ID), false);
        log.debug("{} - ExternalId created: {}", tenant, externalAgentId.getExternalId());
        
        return amo;
    }

    public ManagedObjectRepresentation initializeDeviceToClientMapRepresentation(String tenant,
            IdentityResolver identityResolver) {
        ExternalIDRepresentation deviceToClientMapRepresentation = identityResolver.resolveExternalId2GlobalId(
                tenant, new ID(null, DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_ID), false);

        ManagedObjectRepresentation amo = new ManagedObjectRepresentation();

        if (deviceToClientMapRepresentation != null) {
            amo = inventoryApi.get(deviceToClientMapRepresentation.getManagedObject().getId(), false);
            log.info("{} - Dynamic Mapper Device To Client Map with external ID [{}] already exists, sourceId: {}",
                    tenant, DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_ID, amo.getId().getValue());
        } else {
            amo = createDeviceToClientMap(tenant);
        }
        return amo;
    }

    private ManagedObjectRepresentation createDeviceToClientMap(String tenant) {
        ManagedObjectRepresentation amo = new ManagedObjectRepresentation();
        amo.setName(DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_NAME);
        amo.setType(DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_TYPE);
        amo.setProperty(DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_FRAGMENT, new HashMap<>());

        amo = inventoryApi.create(amo, false);
        log.info("{} - Dynamic Mapper Device To Client Map has been created with ID {}", tenant, amo.getId());

        ExternalIDRepresentation externalAgentId = identityApi.create(amo,
                new ID("c8y_Serial", DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_ID), false);
        log.debug("{} - ExternalId created: {}", tenant, externalAgentId.getExternalId());

        return amo;
    }

    public ManagedObjectRepresentation getManagedObjectForId(String tenant, String deviceId, Boolean testing) {
        return getManagedObjectForId(tenant, deviceId, testing, false);
    }

    public ManagedObjectRepresentation getManagedObjectForId(String tenant, String deviceId, Boolean testing,
            boolean withParents) {
        return subscriptionsService.callForTenant(tenant, () -> {
            try {
                return inventoryApi.get(GId.asGId(deviceId), testing, withParents);
            } catch (SDKException e) {
                log.warn("{} - Device with id {} not found!", tenant, deviceId);
            }
            return null;
        });
    }

    public List<ManagedObjectRepresentation> getManagedObjectsByType(String tenant, String type, Boolean testing) {
        return subscriptionsService.callForTenant(tenant, () -> {
            try {
                InventoryFilter filter = new InventoryFilter().byType(type);
                List<ManagedObjectRepresentation> result = new ArrayList<>();
                for (ManagedObjectRepresentation mor : inventoryApi.getManagedObjectsByFilter(filter, testing)
                        .get().allPages()) {
                    result.add(mor);
                }
                return result;
            } catch (SDKException e) {
                log.warn("{} - Error querying devices of type {}: {}", tenant, type, e.getMessage());
                return Collections.emptyList();
            }
        });
    }

    /**
     * Streaming variant of {@link #getManagedObjectsByType} for bulk callers (e.g. resyncing a
     * type subscription) that would otherwise pay the memory cost of materializing a full
     * inventory scan into a {@link List} before processing a single device. The whole paged scan
     * is consumed inside the tenant-scoped callable — as with every other paged-iterator use in
     * this service — so lazily-fetched later pages still run with the correct tenant context.
     *
     * @throws IllegalStateException if the scan fails part-way (devices already passed to
     *                               {@code consumer} stay processed)
     */
    public void forEachManagedObjectByType(String tenant, String type, Boolean testing,
            Consumer<ManagedObjectRepresentation> consumer) {
        AtomicReference<RuntimeException> failure =
                new AtomicReference<>();
        subscriptionsService.runForTenant(tenant, () -> {
            try {
                InventoryFilter filter = new InventoryFilter().byType(type);
                for (ManagedObjectRepresentation mor : inventoryApi.getManagedObjectsByFilter(filter, testing)
                        .get().allPages()) {
                    consumer.accept(mor);
                }
            } catch (SDKException e) {
                log.warn("{} - Error querying devices of type {}: {}", tenant, type, e.getMessage());
                failure.set(new IllegalStateException(
                        "Inventory scan for type '" + type + "' failed: " + e.getMessage(), e));
            }
        });
        // Surface a part-way scan failure instead of letting the caller treat it as a complete scan
        if (failure.get() != null) {
            throw failure.get();
        }
    }
}

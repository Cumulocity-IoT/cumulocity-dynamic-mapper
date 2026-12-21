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

package dynamic.mapper.mapping.status;

import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;

import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.core.facade.InventoryFacade;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.mapping.cache.MappingCacheManager;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import dynamic.mapper.model.MapperServiceRepresentation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * The consecutive-failure counter behind {@code Mapping.maxFailureCount}.
 */
@ExtendWith(MockitoExtension.class)
class MappingStatusServiceFailureCountTest {

    private static final String TENANT = "t1";
    private static final String IDENTIFIER = "abc";

    @Mock private InventoryFacade inventoryApi;
    @Mock private ServiceRegistry serviceRegistry;
    @Mock private MappingCacheManager cacheManager;
    @Mock private MicroserviceSubscriptionsService subscriptionsService;
    @Mock private C8YAgent c8yAgent;

    private MappingStatusService service;

    @BeforeEach
    void setUp() {
        service = new MappingStatusService(inventoryApi, serviceRegistry, cacheManager, subscriptionsService);
        lenient().when(serviceRegistry.getC8yAgent()).thenReturn(c8yAgent);
        lenient().when(serviceRegistry.getMapperServiceRepresentation(anyString()))
                .thenReturn(mock(MapperServiceRepresentation.class));
    }

    private Mapping mapping(long maxFailureCount) {
        return Mapping.builder()
                .id("mo-1")
                .identifier(IDENTIFIER)
                .name("Failing")
                .direction(Direction.INBOUND)
                .targetAPI(API.MEASUREMENT)
                .mappingType(MappingType.JSON)
                .transformationType(TransformationType.JSONATA)
                .active(true)
                .debug(false)
                .maxFailureCount(maxFailureCount)
                .sourceTemplate("{}")
                .targetTemplate("{}")
                .build();
    }

    @Test
    @DisplayName("reports the breach only on the failure that reaches the threshold")
    void reportsThresholdOnlyWhenReached() {
        Mapping mapping = mapping(3);
        MappingStatus status = service.getOrCreateStatus(TENANT, mapping);

        assertFalse(service.incrementFailureCount(TENANT, mapping, status), "1st failure");
        assertFalse(service.incrementFailureCount(TENANT, mapping, status), "2nd failure");
        assertTrue(service.incrementFailureCount(TENANT, mapping, status), "3rd failure reaches maxFailureCount");
        assertEquals(3, status.getCurrentFailureCount());
    }

    @Test
    @DisplayName("maxFailureCount 0 disables the check entirely")
    void zeroThresholdNeverTrips() {
        Mapping mapping = mapping(0);
        MappingStatus status = service.getOrCreateStatus(TENANT, mapping);

        for (int i = 0; i < 50; i++) {
            assertFalse(service.incrementFailureCount(TENANT, mapping, status));
        }
        assertEquals(50, status.getCurrentFailureCount());
    }

    @Test
    @DisplayName("the counter is consecutive: a successful message clears the streak")
    void successClearsStreak() {
        Mapping mapping = mapping(3);
        MappingStatus status = service.getOrCreateStatus(TENANT, mapping);

        service.incrementFailureCount(TENANT, mapping, status);
        service.incrementFailureCount(TENANT, mapping, status);
        service.resetFailureCountOnSuccess(TENANT, mapping);
        assertEquals(0, status.getCurrentFailureCount());

        // Two further failures must therefore not trip a threshold of 3.
        assertFalse(service.incrementFailureCount(TENANT, mapping, status));
        assertFalse(service.incrementFailureCount(TENANT, mapping, status));
    }

    @Test
    @DisplayName("a successful message clears the streak even for mappings without a threshold")
    void successClearsStreakWhenCheckDisabled() {
        Mapping mapping = mapping(0);
        MappingStatus status = service.getOrCreateStatus(TENANT, mapping);
        service.incrementFailureCount(TENANT, mapping, status);
        assertEquals(1, status.getCurrentFailureCount());

        service.resetFailureCountOnSuccess(TENANT, mapping);

        // The statistics page shows this counter as the health state: left at 1 it would say "Failing" forever.
        assertEquals(0, status.getCurrentFailureCount());
    }

    @Test
    @DisplayName("an unknown mapping does not blow up the success path")
    void successResetToleratesMissingStatus() {
        service.resetFailureCountOnSuccess(TENANT, mapping(3));
        service.resetFailureCountOnSuccess(TENANT, null);
        service.resetFailureCountOnSuccess(null, mapping(3));
    }

    @Test
    @DisplayName("each tenant gets its own catch-all status")
    void unspecifiedStatusIsNotSharedBetweenTenants() {
        service.initializeTenant("tenant-a", true);
        service.initializeTenant("tenant-b", true);

        MappingStatus a = service.getAllStatuses("tenant-a").stream()
                .filter(MappingStatus::isUnspecified).findFirst().orElseThrow();
        MappingStatus b = service.getAllStatuses("tenant-b").stream()
                .filter(MappingStatus::isUnspecified).findFirst().orElseThrow();

        a.incrementErrors();
        a.incrementMessagesReceived();

        assertEquals(1, a.getErrors());
        assertEquals(0, b.getErrors(), "tenant-b must not see tenant-a's unmatched-message errors");
        assertEquals(0, b.getMessagesReceived());
    }
}

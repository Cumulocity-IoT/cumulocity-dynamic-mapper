/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.UserCredentials;

import dynamic.mapper.core.CacheManager;

class CacheControllerTest {

    private CacheManager cacheManager;
    private CacheController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ContextService<UserCredentials> contextService = mock(ContextService.class);
        UserCredentials credentials = mock(UserCredentials.class);
        when(credentials.getTenant()).thenReturn("tenantA");
        when(contextService.getContext()).thenReturn(credentials);
        cacheManager = mock(CacheManager.class);
        when(cacheManager.getSizeInventoryCache("tenantA")).thenReturn(11);
        when(cacheManager.getSizeInboundExternalIdCache("tenantA")).thenReturn(22);
        when(cacheManager.getSizeOutboundExternalIdCache("tenantA")).thenReturn(33);
        when(cacheManager.getSizeInventoryCache("tenantB")).thenReturn(99);
        controller = new CacheController(cacheManager, contextService);
    }

    @Test
    void eachKnownCacheIdReturnsItsOwnSizeForCallersTenant() {
        assertEquals(11, controller.getCacheSize("INVENTORY_CACHE").getBody());
        assertEquals(22, controller.getCacheSize("INBOUND_ID_CACHE").getBody());
        assertEquals(33, controller.getCacheSize("OUTBOUND_ID_CACHE").getBody());
        assertEquals(HttpStatus.OK, controller.getCacheSize("INVENTORY_CACHE").getStatusCode());
    }

    @Test
    void unknownCacheIdIs400() {
        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.getCacheSize("inventory_cache"));

        assertEquals(400, e.getStatusCode().value());
        assertEquals("Unknown cacheId: inventory_cache", e.getReason());
    }
}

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

package dynamic.mapper.processor.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dynamic.mapper.core.GraalHostAccessPolicy;
import dynamic.mapper.core.InventoryEnrichmentClient;
import dynamic.mapper.processor.model.ExternalId;

/**
 * The dry run that finds the external ID of a Live Test reads the real inventory, so a mapping that enriches
 * from it can name its device; every other test run keeps the mock.
 */
class SmartFunctionContextReadRealInventoryTest {

    private final List<Boolean> testingSeen = new ArrayList<>();
    private Context js;

    @BeforeEach
    void setUp() {
        js = Context.newBuilder("js").allowHostAccess(GraalHostAccessPolicy.hostAccess()).build();
    }

    @AfterEach
    void tearDown() {
        js.close();
    }

    private SmartFunctionContext context(boolean testing, boolean readRealInventory) {
        InventoryEnrichmentClient inventory = new InventoryEnrichmentClient() {
            @Override
            public Map<String, Object> getMOFromInventoryCache(String tenant, String sourceId, Boolean testing) {
                testingSeen.add(testing);
                return Map.of("id", sourceId);
            }

            @Override
            public Map<String, Object> getMOFromInventoryCacheByExternalId(String tenant, ExternalId externalId,
                    Boolean testing) {
                testingSeen.add(testing);
                return Map.of("id", externalId.getExternalId());
            }
        };
        SmartFunctionContext ctx = new SmartFunctionContext(js, "t", inventory, testing, readRealInventory, null,
                null, null, null);
        js.getBindings("js").putMember("context", ctx);
        return ctx;
    }

    private void lookups() {
        js.eval("js", "context.getManagedObject('42'); "
                + "context.getManagedObjectByExternalId({externalId: 'x', type: 'c8y_Serial'});");
    }

    @Test
    void aDryRunUsesTheMockInventory() {
        context(true, false);
        lookups();
        assertEquals(List.of(true, true), testingSeen);
    }

    @Test
    void theExternalIdDryRunOfALiveTestReadsTheRealInventory() {
        SmartFunctionContext ctx = context(true, true);
        lookups();
        assertEquals(List.of(false, false), testingSeen);
        // A function that branches on getTesting() still sees a test.
        assertEquals(true, ctx.getTesting());
    }

    @Test
    void aProductionRunIsUnaffected() {
        context(false, true);
        lookups();
        assertEquals(List.of(false, false), testingSeen);
    }
}

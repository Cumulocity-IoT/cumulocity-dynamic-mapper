package dynamic.mapper.processor.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.model.API;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.processor.model.MappingAction;

/** The log lines name a custom route, so a reader can tell that a microservice was called. */
class CustomRouteLogTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private DynamicMapperRequest custom(MappingAction action) throws Exception {
        return CustomRoute.request("/service/my-processor/execute", "targetPath", action, java.util.Map.of("a", 1), objectMapper);
    }

    @Test
    void describesTheCallWithMethodAndPath() throws Exception {
        assertEquals("POST /service/my-processor/execute", CustomRoute.describe(custom(MappingAction.CREATE)));
        assertEquals("DELETE /service/my-processor/execute", CustomRoute.describe(custom(MappingAction.DELETE)));
    }

    @Test
    void summaryListsOnlyCustomRoutes() throws Exception {
        DynamicMapperRequest measurement = DynamicMapperRequest.builder().api(API.MEASUREMENT).build();
        assertEquals(" (custom route: POST /service/my-processor/execute)",
                CustomRoute.summary(List.of(measurement, custom(MappingAction.CREATE))));
    }

    @Test
    void summaryIsEmptyWithoutCustomRoutes() {
        DynamicMapperRequest measurement = DynamicMapperRequest.builder().api(API.MEASUREMENT).build();
        assertTrue(CustomRoute.summary(List.of(measurement)).isEmpty());
        assertTrue(CustomRoute.summary(List.of()).isEmpty());
    }
}

/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.explorer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.UserCredentials;

import dynamic.mapper.connector.core.registry.ConnectorRegistryException;

class ExplorerControllerTest {

    private ExplorerService service;
    private ExplorerController controller;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        service = mock(ExplorerService.class);
        ContextService<UserCredentials> ctx = mock(ContextService.class);
        UserCredentials creds = mock(UserCredentials.class);
        when(creds.getTenant()).thenReturn("t1");
        when(creds.getUsername()).thenReturn("alice");
        when(ctx.getContext()).thenReturn(creds);
        controller = new ExplorerController(service, ctx);
    }

    private static StartSessionRequest request(String direction, String connector, String source, String type) {
        StartSessionRequest r = new StartSessionRequest();
        r.setDirection(direction);
        r.setConnectorIdentifier(connector);
        r.setSourceId(source);
        r.setDeviceType(type);
        r.setTopic("a/#");
        return r;
    }

    @Test
    void inboundWithoutConnectorIsRejectedBeforeReachingTheService() throws Exception {
        ResponseEntity<?> r = controller.startSession(request("INBOUND", "  ", null, null));

        assertEquals(HttpStatus.BAD_REQUEST, r.getStatusCode());
        assertEquals(Map.of("error", "connectorIdentifier is required for INBOUND sessions"), r.getBody());
        verify(service, never()).startSession(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
    }

    @Test
    void outboundWithoutSourceOrDeviceTypeIsRejected() throws Exception {
        ResponseEntity<?> r = controller.startSession(request("outbound", null, " ", ""));

        assertEquals(HttpStatus.BAD_REQUEST, r.getStatusCode());
        verify(service, never()).startSession(any(), any(), any(), any(), anyInt(), any(), any(), any(), any());
    }

    @Test
    void outboundWithDeviceTypeOnlyIsAccepted() throws Exception {
        when(service.startSession("t1", "alice", null, "a/#", 50, "outbound", null, "pump", null)).thenReturn("sid");

        ResponseEntity<?> r = controller.startSession(request("outbound", null, null, "pump"));

        assertEquals(HttpStatus.CREATED, r.getStatusCode());
        assertEquals(Map.of("sessionId", "sid"), r.getBody());
    }

    @Test
    void startReturnsSessionIdAndSubscriptionWarning() throws Exception {
        when(service.startSession("t1", "alice", "c1", "a/#", 50, "INBOUND", null, null, null)).thenReturn("sid");
        when(service.getSubscriptionWarning("t1", "sid")).thenReturn("denied");

        ResponseEntity<?> r = controller.startSession(request("INBOUND", "c1", null, null));

        assertEquals(HttpStatus.CREATED, r.getStatusCode());
        assertEquals(Map.of("sessionId", "sid", "subscriptionWarning", "denied"), r.getBody());
    }

    @Test
    void unknownConnectorIs404AndUnexpectedFailureIs500() throws Exception {
        when(service.startSession(anyString(), anyString(), anyString(), anyString(), anyInt(), anyString(),
                isNull(), isNull(), isNull())).thenThrow(new ConnectorRegistryException("x"))
                .thenThrow(new IllegalStateException("boom"));

        ResponseEntity<?> notFound = controller.startSession(request("INBOUND", "c9", null, null));
        ResponseEntity<?> failure = controller.startSession(request("INBOUND", "c9", null, null));

        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatusCode());
        assertEquals(Map.of("error", "Connector not found: c9"), notFound.getBody());
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, failure.getStatusCode());
        assertEquals(Map.of("error", "boom"), failure.getBody());
    }

    @Test
    void pollOfUnknownSessionIs404WithoutTouchingTheBuffer() {
        when(service.sessionExists("t1", "nope")).thenReturn(false);

        assertEquals(HttpStatus.NOT_FOUND, controller.getMessages("nope").getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, controller.stopSession("nope").getStatusCode());
        assertEquals(HttpStatus.NOT_FOUND, controller.clearMessages("nope").getStatusCode());
        verify(service, never()).getMessages(any(), any());
        verify(service, never()).stopSession(any(), any());
        verify(service, never()).clearMessages(any(), any());
    }

    @Test
    void pollReturnsMessagesAndUrlEncodedWarningHeader() {
        List<ExplorerMessage> msgs = List.of(ExplorerMessage.builder().payload("p").build());
        when(service.sessionExists("t1", "s")).thenReturn(true);
        when(service.getMessages("t1", "s")).thenReturn(msgs);
        when(service.getSubscriptionWarning("t1", "s")).thenReturn("ws lost: ä&b");

        ResponseEntity<List<ExplorerMessage>> r = controller.getMessages("s");

        assertEquals(HttpStatus.OK, r.getStatusCode());
        assertSame(msgs, r.getBody());
        assertEquals("ws+lost%3A+%C3%A4%26b", r.getHeaders().getFirst(ExplorerController.SUBSCRIPTION_WARNING_HEADER));
    }

    @Test
    void pollWithoutWarningSetsNoHeader() {
        when(service.sessionExists("t1", "s")).thenReturn(true);
        when(service.getMessages("t1", "s")).thenReturn(List.of());

        ResponseEntity<List<ExplorerMessage>> r = controller.getMessages("s");

        assertNull(r.getHeaders().getFirst(ExplorerController.SUBSCRIPTION_WARNING_HEADER));
    }

    @Test
    void stopAndClearDelegateWithTheCallersTenant() {
        when(service.sessionExists("t1", "s")).thenReturn(true);

        assertEquals(HttpStatus.NO_CONTENT, controller.stopSession("s").getStatusCode());
        assertEquals(HttpStatus.NO_CONTENT, controller.clearMessages("s").getStatusCode());

        verify(service).stopSession("t1", "s");
        verify(service).clearMessages("t1", "s");
    }
}

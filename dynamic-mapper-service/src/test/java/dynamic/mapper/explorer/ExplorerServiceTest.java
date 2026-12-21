/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.explorer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.junit.jupiter.api.Assertions;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.cumulocity.microservice.subscription.model.MicroserviceSubscriptionRemovedEvent;

import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;

import dynamic.mapper.connector.core.callback.ConnectorMessage;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.connector.core.registry.ConnectorRegistryException;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.model.device.Device;
import dynamic.mapper.notification.NotificationSubscriber;
import dynamic.mapper.notification.service.DeviceDiscoveryService;

/**
 * Behaviour of {@link ExplorerService}: session lifecycle, message buffering, filtering,
 * de-duplication, TTL expiry and tenant isolation.
 *
 * <p>Time is read through {@code System.currentTimeMillis()} with no injectable clock, so expiry is
 * exercised by back-dating {@code lastPolledAt} on the session held in the service's session map.
 */
class ExplorerServiceTest {

    private static final String T1 = "t1";
    private static final String T2 = "t2";

    private ConnectorRegistry registry;
    private C8YAgent c8yAgent;
    private NotificationSubscriber notificationSubscriber;
    private DeviceDiscoveryService discovery;
    private ExplorerService service;
    private AConnectorClient client;

    @BeforeEach
    void setUp() throws Exception {
        registry = mock(ConnectorRegistry.class);
        c8yAgent = mock(C8YAgent.class);
        notificationSubscriber = mock(NotificationSubscriber.class);
        discovery = mock(DeviceDiscoveryService.class);
        service = new ExplorerService(registry, null, notificationSubscriber, c8yAgent, discovery);
        client = mock(AConnectorClient.class);
        when(client.getConnectorName()).thenReturn("My broker");
        when(registry.getClientForTenant(T1, "c1")).thenReturn(client);
    }

    // ---- inbound session lifecycle -------------------------------------------------------

    @Test
    void inboundSessionRegistersListenerSubscribesTopicAndBuffersMessagesWithConnectorContext() throws Exception {
        String id = service.startSession(T1, "u", "c1", "a/#", 10, "INBOUND", null, null, null);

        verify(client).subscribeExplorerTopic("a/#");
        Consumer<ConnectorMessage> listener = captureInboundListener(client);
        Map<String, String> meta = Map.of("header.x", "1");
        listener.accept(ConnectorMessage.builder().topic("a/b").payload("{\"v\":1}".getBytes(StandardCharsets.UTF_8))
                .clientId("dev1").key("k").metadata(meta).build());

        List<ExplorerMessage> msgs = service.getMessages(T1, id);
        assertEquals(1, msgs.size());
        ExplorerMessage m = msgs.get(0);
        assertEquals("a/b", m.getTopic());
        assertEquals("{\"v\":1}", m.getPayload());
        assertFalse(m.isBinary());
        assertEquals("JSON", m.getPayloadType());
        assertEquals(7, m.getPayloadSize());
        assertEquals("INBOUND", m.getDirection());
        assertEquals("c1", m.getConnectorIdentifier());
        assertEquals("My broker", m.getConnectorName());
        assertEquals("dev1", m.getClientId());
        assertEquals("k", m.getKey());
        assertEquals(meta, m.getMetadata());
    }

    @Test
    void brokerSubscribeFailureIsExposedAsWarning() throws Exception {
        when(client.subscribeExplorerTopic("a/#")).thenReturn("not allowed");

        String id = service.startSession(T1, "u", "c1", "a/#", 10, "INBOUND", null, null, null);

        assertEquals("not allowed", service.getSubscriptionWarning(T1, id));
        assertNull(service.getSubscriptionWarning(T2, id), "other tenant must not see the warning");
    }

    @Test
    void unknownConnectorPropagatesRegistryException() throws Exception {
        when(registry.getClientForTenant(T1, "nope")).thenThrow(new ConnectorRegistryException("nope"));

        Assertions.assertThrows(ConnectorRegistryException.class,
                () -> service.startSession(T1, "u", "nope", "a", 10, "INBOUND", null, null, null));
    }

    @Test
    void bufferKeepsOnlyTheNewestMessagesInOrder() throws Exception {
        String id = service.startSession(T1, "u", "c1", "#", 3, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);

        for (int i = 1; i <= 5; i++) {
            listener.accept(msg("t", "p" + i));
        }

        assertEquals(List.of("p3", "p4", "p5"), payloads(service.getMessages(T1, id)));
    }

    @ParameterizedTest
    @CsvSource({ "0,50", "-4,50", "1,1", "500,500", "9999,500" })
    void maxMessagesIsDefaultedAndCapped(int requested, int effective) throws Exception {
        String id = service.startSession(T1, "u", "c1", "#", requested, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);

        for (int i = 0; i < 600; i++) {
            listener.accept(msg("t", "p" + i));
        }

        assertEquals(effective, service.getMessages(T1, id).size());
    }

    @Test
    void messagesNotMatchingTheTopicFilterAreDropped() throws Exception {
        String id = service.startSession(T1, "u", "c1", "a/+/c", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);

        listener.accept(msg("a/b/c", "match"));
        listener.accept(msg("a/b/d", "no"));
        listener.accept(msg("a/b/c/d", "no2"));

        assertEquals(List.of("match"), payloads(service.getMessages(T1, id)));
    }

    @Test
    void identicalMessageDeliveredTwiceByOverlappingSubscriptionsIsCapturedOnce() throws Exception {
        String id = service.startSession(T1, "u", "c1", "#", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);

        listener.accept(msg("a/b", "same"));
        listener.accept(msg("a/b", "same"));
        listener.accept(msg("a/b", "other"));
        listener.accept(msg("a/c", "same"));

        assertEquals(List.of("same", "other", "same"), payloads(service.getMessages(T1, id)));
    }

    @Test
    void binaryPayloadIsBase64EncodedAndFlagged() throws Exception {
        String id = service.startSession(T1, "u", "c1", "#", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);
        byte[] gzip = { 0x1f, (byte) 0x8b, 0x08, 0x00, (byte) 0xff, (byte) 0xfe };

        listener.accept(ConnectorMessage.builder().topic("t").payload(gzip).build());

        ExplorerMessage m = service.getMessages(T1, id).get(0);
        assertTrue(m.isBinary());
        assertEquals("BINARY", m.getPayloadType());
        assertEquals(Base64.getEncoder().encodeToString(gzip), m.getPayload());
        assertEquals(gzip.length, m.getPayloadSize());
        assertEquals("GZIP", m.getBinaryFormat());
    }

    @Test
    void nullPayloadIsCapturedAsEmpty() throws Exception {
        String id = service.startSession(T1, "u", "c1", "#", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);

        listener.accept(ConnectorMessage.builder().topic("t").payload(null).build());

        ExplorerMessage m = service.getMessages(T1, id).get(0);
        assertEquals("EMPTY", m.getPayloadType());
        assertEquals(0, m.getPayloadSize());
        assertFalse(m.isBinary());
    }

    @Test
    void clearMessagesEmptiesBufferButKeepsSessionRunning() throws Exception {
        String id = service.startSession(T1, "u", "c1", "#", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);
        listener.accept(msg("t", "one"));

        service.clearMessages(T1, id);
        assertTrue(service.getMessages(T1, id).isEmpty());
        listener.accept(msg("t", "two"));

        assertTrue(service.sessionExists(T1, id));
        assertEquals(List.of("two"), payloads(service.getMessages(T1, id)));
    }

    @Test
    void stopSessionRemovesSessionUnregistersListenerAndUnsubscribesTopic() throws Exception {
        String id = service.startSession(T1, "u", "c1", "a/#", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);

        service.stopSession(T1, id);

        assertFalse(service.sessionExists(T1, id));
        assertTrue(service.getMessages(T1, id).isEmpty());
        verify(client).removeExplorerListener(listener);
        verify(client).unsubscribeExplorerTopic("a/#");
    }

    @Test
    void restartingSameUserConnectorAndTopicReplacesTheStaleSession() throws Exception {
        String first = service.startSession(T1, "u", "c1", "a/#", 10, "INBOUND", null, null, null);
        ArgumentCaptor<Consumer<ConnectorMessage>> captor = listenerCaptor();
        verify(client).addExplorerListener(captor.capture());
        Consumer<ConnectorMessage> firstListener = captor.getValue();

        String second = service.startSession(T1, "u", "c1", "a/#", 10, "INBOUND", null, null, null);

        assertFalse(service.sessionExists(T1, first));
        assertTrue(service.sessionExists(T1, second));
        verify(client).removeExplorerListener(firstListener);
    }

    @Test
    void sessionsOfDifferentUsersOnSameTopicCoexistAndTopicIsUnsubscribedOnlyWithTheLast() throws Exception {
        String a = service.startSession(T1, "alice", "c1", "a/#", 10, "INBOUND", null, null, null);
        String b = service.startSession(T1, "bob", "c1", "a/#", 10, "INBOUND", null, null, null);
        assertTrue(service.sessionExists(T1, a));
        assertTrue(service.sessionExists(T1, b));

        service.stopSession(T1, a);
        verify(client, never()).unsubscribeExplorerTopic(anyString());
        assertTrue(service.sessionExists(T1, b));

        service.stopSession(T1, b);
        verify(client).unsubscribeExplorerTopic("a/#");
    }

    // ---- tenant isolation ------------------------------------------------------------------

    @Test
    void otherTenantCannotSeePollClearOrStopASession() throws Exception {
        String id = service.startSession(T1, "u", "c1", "#", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);
        listener.accept(msg("t", "secret"));

        assertFalse(service.sessionExists(T2, id));
        assertTrue(service.getMessages(T2, id).isEmpty());
        service.clearMessages(T2, id);
        service.stopSession(T2, id);

        assertTrue(service.sessionExists(T1, id));
        assertEquals(List.of("secret"), payloads(service.getMessages(T1, id)));
        verify(client, never()).removeExplorerListener(any());
    }

    @Test
    void tenantUnsubscribeStopsItsSessionsAndLeavesOthers() throws Exception {
        AConnectorClient client2 = mock(AConnectorClient.class);
        when(client2.getConnectorName()).thenReturn("n2");
        when(registry.getClientForTenant(T2, "c1")).thenReturn(client2);
        String s1 = service.startSession(T1, "u", "c1", "a", 10, "INBOUND", null, null, null);
        String s2 = service.startSession(T2, "u", "c1", "a", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> l1 = captureInboundListener(client);

        MicroserviceSubscriptionRemovedEvent ev =
                mock(MicroserviceSubscriptionRemovedEvent.class);
        when(ev.getTenant()).thenReturn(T1);
        service.onTenantUnsubscribed(ev);

        assertFalse(service.sessionExists(T1, s1));
        assertTrue(service.sessionExists(T2, s2));
        verify(client).removeExplorerListener(l1);
        verify(client2, never()).removeExplorerListener(any());
    }

    // ---- TTL expiry ------------------------------------------------------------------------

    @Test
    void idleSessionBeyondDefaultTtlIsExpiredAndItsListenerRemoved() throws Exception {
        String id = service.startSession(T1, "u", "c1", "a", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);
        backdate(T1, id, ExplorerService.SESSION_TTL_MS + 1_000);

        service.expireIdleSessions();

        assertFalse(service.sessionExists(T1, id));
        verify(client).removeExplorerListener(listener);
        verify(client).unsubscribeExplorerTopic("a");
    }

    @Test
    void sessionWithinTtlSurvivesWatchdog() throws Exception {
        String id = service.startSession(T1, "u", "c1", "a", 10, "INBOUND", null, null, null);
        backdate(T1, id, ExplorerService.SESSION_TTL_MS - 60_000);

        service.expireIdleSessions();

        assertTrue(service.sessionExists(T1, id));
    }

    @Test
    void pollingRefreshesTheTtl() throws Exception {
        String id = service.startSession(T1, "u", "c1", "a", 10, "INBOUND", null, null, null);
        backdate(T1, id, ExplorerService.SESSION_TTL_MS + 1_000);

        service.getMessages(T1, id);
        service.expireIdleSessions();

        assertTrue(service.sessionExists(T1, id));
    }

    @Test
    void perSessionTtlOverridesDefault() throws Exception {
        String shortLived = service.startSession(T1, "u", "c1", "a", 10, "INBOUND", null, null, 1);
        String dflt = service.startSession(T1, "u", "c1", "b", 10, "INBOUND", null, null, null);
        // 2 minutes idle: beyond the 1 minute session TTL, well within the 10 minute default
        backdate(T1, shortLived, 120_000);
        backdate(T1, dflt, 120_000);

        service.expireIdleSessions();

        assertFalse(service.sessionExists(T1, shortLived));
        assertTrue(service.sessionExists(T1, dflt));
    }

    @Test
    void expiryToleratesConnectorRemovedWhileSessionWasOpen() throws Exception {
        String id = service.startSession(T1, "u", "c1", "a", 10, "INBOUND", null, null, null);
        when(registry.getClientForTenant(T1, "c1")).thenReturn(null);
        backdate(T1, id, ExplorerService.SESSION_TTL_MS + 1_000);

        service.expireIdleSessions();

        assertFalse(service.sessionExists(T1, id));
    }

    @Test
    void expiryToleratesRegistryException() throws Exception {
        String id = service.startSession(T1, "u", "c1", "a", 10, "INBOUND", null, null, null);
        when(registry.getClientForTenant(T1, "c1")).thenThrow(new ConnectorRegistryException("gone"));
        backdate(T1, id, ExplorerService.SESSION_TTL_MS + 1_000);

        service.expireIdleSessions();

        assertFalse(service.sessionExists(T1, id));
    }

    @Test
    void watchdogPurgesDedupCachesSoRepeatedMessagesAreCapturedAgain() throws Exception {
        String id = service.startSession(T1, "u", "c1", "#", 10, "INBOUND", null, null, null);
        Consumer<ConnectorMessage> listener = captureInboundListener(client);
        listener.accept(msg("t", "same"));
        Map<String, Long> cache = field(service, "inboundDedupCache");
        assertEquals(1, cache.size());
        cache.replaceAll((k, v) -> v - ExplorerService.INBOUND_DEDUP_WINDOW_MS - 1);

        service.expireIdleSessions();

        assertTrue(cache.isEmpty());
        listener.accept(msg("t", "same"));
        assertEquals(2, service.getMessages(T1, id).size());
    }

    // ---- outbound ----------------------------------------------------------------------------

    @Test
    void outboundSessionListensOnAllConnectorsAndFiltersBySubscribedGroupMembers() throws Exception {
        AConnectorClient other = mock(AConnectorClient.class);
        when(registry.getClientsForTenant(T1)).thenReturn(Map.of("c1", client, "c2", other));
        ManagedObjectRepresentation group = mor("g");
        when(c8yAgent.getManagedObjectForId(T1, "g", false)).thenReturn(group);
        when(c8yAgent.getManagedObjectForId(T1, "d1", false)).thenReturn(mor("d1"));
        when(c8yAgent.getManagedObjectForId(T1, "d2", false)).thenReturn(mor("d2"));
        when(discovery.findAllRelatedDevicesByMO(T1, group, null, false)).thenReturn(List.of(device("d1"), device("d2")));

        String id = service.startSession(T1, "u", null, "out/#", 10, "OUTBOUND", " g ", null, null);

        ArgumentCaptor<Consumer<ConnectorMessage>> captor = listenerCaptor();
        verify(client).addOutboundExplorerListener(captor.capture());
        verify(other).addOutboundExplorerListener(captor.getValue());
        Consumer<ConnectorMessage> listener = captor.getValue();
        listener.accept(ConnectorMessage.builder().topic("out/1").payload("a".getBytes()).sourceId("d1").build());
        listener.accept(ConnectorMessage.builder().topic("out/1").payload("b".getBytes()).sourceId("d3").build());
        listener.accept(ConnectorMessage.builder().topic("out/1").payload("c".getBytes()).sourceId(null).build());
        listener.accept(ConnectorMessage.builder().topic("out/2").payload("d".getBytes()).sourceId("d2").build());

        List<ExplorerMessage> msgs = service.getMessages(T1, id);
        assertEquals(List.of("a", "d"), payloads(msgs));
        assertEquals("OUTBOUND", msgs.get(0).getDirection());
        assertEquals("*", msgs.get(0).getConnectorIdentifier());
        assertEquals("source:g", msgs.get(0).getConnectorName());
        assertEquals("d1", msgs.get(0).getSourceId());
    }

    @Test
    void stoppingOutboundSessionRemovesListenersAndTearsDownItsNotificationSubscriptions() throws Exception {
        AConnectorClient other = mock(AConnectorClient.class);
        when(registry.getClientsForTenant(T1)).thenReturn(Map.of("c1", client, "c2", other));
        ManagedObjectRepresentation dev = mor("d1");
        when(c8yAgent.getManagedObjectForId(T1, "d1", false)).thenReturn(dev);
        when(discovery.findAllRelatedDevicesByMO(T1, dev, null, false)).thenReturn(List.of(device("d1")));
        String id = service.startSession(T1, "u", null, "#", 10, "OUTBOUND", "d1", null, null);
        ArgumentCaptor<Consumer<ConnectorMessage>> captor = listenerCaptor();
        verify(client).addOutboundExplorerListener(captor.capture());

        service.stopSession(T1, id);

        verify(client).removeOutboundExplorerListener(captor.getValue());
        verify(other).removeOutboundExplorerListener(captor.getValue());
        verify(notificationSubscriber).closeExplorerDeviceClient(id);
        verify(notificationSubscriber).unsubscribeDeviceAndDisconnect(eq(T1), eq(dev), anyString());
    }

    @Test
    void outboundSessionWithUnresolvableDeviceFallsBackToSubscribingTheSourceDirectly() throws Exception {
        when(registry.getClientsForTenant(T1)).thenReturn(Map.of("c1", client));
        ManagedObjectRepresentation mo = mor("x");
        when(c8yAgent.getManagedObjectForId(T1, "x", false)).thenReturn(mo);
        when(discovery.findAllRelatedDevicesByMO(T1, mo, null, false)).thenReturn(List.of());
        when(notificationSubscriber.initializeExplorerDeviceClient(eq(T1), anyString(), any())).thenReturn("ws down");

        String id = service.startSession(T1, "u", null, "#", 10, "OUTBOUND", "x", null, null);

        verify(notificationSubscriber).subscribeDeviceAndConnect(eq(T1), eq(mo), any(), anyString());
        assertEquals("ws down", service.getSubscriptionWarning(T1, id));
    }

    @Test
    void outboundDeviceTypeSessionKeepsOnlyMessagesOfDevicesOfThatType() throws Exception {
        when(registry.getClientsForTenant(T1)).thenReturn(Map.of("c1", client));
        ManagedObjectRepresentation pump = mor("p1");
        pump.setType("pump");
        ManagedObjectRepresentation fan = mor("f1");
        fan.setType("fan");
        when(c8yAgent.getManagedObjectsByType(T1, "pump", false)).thenReturn(List.of(pump));
        when(c8yAgent.getManagedObjectForId(T1, "p1", false)).thenReturn(pump);
        when(c8yAgent.getManagedObjectForId(T1, "f1", false)).thenReturn(fan);
        when(c8yAgent.getManagedObjectForId(T1, "unknown", false)).thenReturn(null);

        String id = service.startSession(T1, "u", null, "#", 10, "OUTBOUND", null, " pump ", null);

        ArgumentCaptor<Consumer<ConnectorMessage>> captor = listenerCaptor();
        verify(client).addOutboundExplorerListener(captor.capture());
        Consumer<ConnectorMessage> l = captor.getValue();
        l.accept(ConnectorMessage.builder().topic("t").payload("1".getBytes()).sourceId("p1").build());
        l.accept(ConnectorMessage.builder().topic("t").payload("2".getBytes()).sourceId("f1").build());
        l.accept(ConnectorMessage.builder().topic("t").payload("3".getBytes()).sourceId("unknown").build());
        l.accept(ConnectorMessage.builder().topic("t").payload("4".getBytes()).sourceId("p1").build());

        assertEquals(List.of("1", "4"), payloads(service.getMessages(T1, id)));
        verify(notificationSubscriber).subscribeDeviceAndConnect(eq(T1), eq(pump), any(), anyString());
    }

    @Test
    void newOutboundSessionForSameUserAndSourceReplacesTheOldOne() throws Exception {
        when(registry.getClientsForTenant(T1)).thenReturn(Map.of("c1", client));
        when(c8yAgent.getManagedObjectForId(T1, "d1", false)).thenReturn(null);

        String first = service.startSession(T1, "u", null, "#", 10, "OUTBOUND", "d1", null, null);
        String otherUser = service.startSession(T1, "v", null, "#", 10, "OUTBOUND", "d1", null, null);
        String second = service.startSession(T1, "u", null, "#", 10, "OUTBOUND", "d1", null, null);

        assertFalse(service.sessionExists(T1, first));
        assertTrue(service.sessionExists(T1, second));
        assertTrue(service.sessionExists(T1, otherUser));
    }

    // ---- topic matching ----------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource(nullValues = "NULL", value = {
            "NULL,x/y,true", "'',x/y,true", "#,x/y,true", "x/y,x/y,true", "x/y,x/z,false",
            "x/+,x/y,true", "x/+,x/y/z,false", "x/+/z,x/y/z,true", "x/#,x/y/z,true", "x/#,x,true",
            "+,x,true", "+,x/y,false", "x/+,x,false", "x/y,x/y/z,false" })
    void topicMatches(String filter, String topic, boolean expected) {
        assertEquals(expected, ExplorerService.topicMatches(filter, topic));
    }

    // ---- helpers -----------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Consumer<ConnectorMessage>> listenerCaptor() {
        return ArgumentCaptor.forClass(Consumer.class);
    }

    private static Consumer<ConnectorMessage> captureInboundListener(AConnectorClient c) {
        ArgumentCaptor<Consumer<ConnectorMessage>> captor = listenerCaptor();
        verify(c, Mockito.atLeastOnce()).addExplorerListener(captor.capture());
        return captor.getValue();
    }

    private static ConnectorMessage msg(String topic, String payload) {
        return ConnectorMessage.builder().topic(topic).payload(payload.getBytes(StandardCharsets.UTF_8)).build();
    }

    private static List<String> payloads(List<ExplorerMessage> msgs) {
        List<String> out = new ArrayList<>();
        msgs.forEach(m -> out.add(m.getPayload()));
        return out;
    }

    private static ManagedObjectRepresentation mor(String id) {
        ManagedObjectRepresentation m = new ManagedObjectRepresentation();
        m.setId(GId.asGId(id));
        return m;
    }

    private static Device device(String id) {
        Device d = new Device();
        d.setId(id);
        return d;
    }

    /** Pretends the session was last polled {@code idleMs} ago. */
    private void backdate(String tenant, String sessionId, long idleMs) throws Exception {
        ConcurrentHashMap<String, ConcurrentHashMap<String, ExplorerSession>> sessions = field(service, "sessions");
        sessions.get(tenant).get(sessionId).setLastPolledAt(System.currentTimeMillis() - idleMs);
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return (T) f.get(target);
    }
}

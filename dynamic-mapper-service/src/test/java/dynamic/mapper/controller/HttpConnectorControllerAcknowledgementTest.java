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

package dynamic.mapper.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import jakarta.servlet.ReadListener;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.cumulocity.microservice.context.credentials.UserCredentials;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.connector.http.HttpClient;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.model.Qos;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.processor.util.ProcessingResultHelper;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;

import com.cumulocity.microservice.context.ContextService;

/**
 * The HTTP connector answers 200 only after the pipeline succeeded, and 500 otherwise, so the sender can
 * retry. It used to answer 200 as soon as the message was handed over.
 */
class HttpConnectorControllerAcknowledgementTest {

    private HttpClient client;
    private HttpConnectorController controller;
    private HttpServletRequest request;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        ConnectorRegistry registry = mock(ConnectorRegistry.class);
        client = mock(HttpClient.class);
        when(registry.getHttpConnectorForTenant("t1")).thenReturn(client);
        ConnectorConfiguration configuration = new ConnectorConfiguration();
        configuration.setProperties(Map.of(HttpClient.PROPERTY_CUTOFF_LEADING_SLASH, true));
        when(client.getConnectorConfiguration()).thenReturn(configuration);

        ContextService<UserCredentials> contextService =
                mock(ContextService.class);
        UserCredentials credentials = mock(UserCredentials.class);
        when(credentials.getTenant()).thenReturn("t1");
        when(contextService.getContext()).thenReturn(credentials);
        controller = new HttpConnectorController(registry, contextService);

        request = mock(HttpServletRequest.class);
        when(request.getContextPath()).thenReturn("");
        when(request.getRequestURI()).thenReturn(HttpClient.HTTP_CONNECTOR_ABSOLUTE_PATH + "/device/1");
        when(request.getInputStream()).thenReturn(new ServletInputStream() {
            private final ByteArrayInputStream in = new ByteArrayInputStream("{}".getBytes());

            @Override public int read() { return in.read(); }
            @Override public boolean isFinished() { return in.available() == 0; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener l) { }
        });
    }

    @Test
    void answers200AfterASuccessfulPipeline() {
        doReturn(ProcessingResultHelper.success(List.<ProcessingContext<Object>>of())).when(client).onMessage(any());

        ResponseEntity<?> response = controller.processGenericMessage(request);

        assertEquals(HttpStatus.OK, response.getStatusCode());
    }

    @Test
    void answers500WhenThePipelineFailedSoTheSenderCanRetry() {
        CompletableFuture<List<ProcessingContext<Object>>> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("boom"));
        ProcessingResultWrapper<Object> result = ProcessingResultHelper.successAsync(failed, Qos.AT_LEAST_ONCE, 1000);
        doReturn(result).when(client).onMessage(any());

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.processGenericMessage(request));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, thrown.getStatusCode());
    }

    @Test
    void answers500WhenThePipelineTimesOut() {
        ProcessingResultWrapper<Object> result = ProcessingResultHelper.successAsync(
                new CompletableFuture<List<ProcessingContext<Object>>>(), Qos.AT_LEAST_ONCE, 50);
        doReturn(result).when(client).onMessage(any());

        ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
                () -> controller.processGenericMessage(request));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, thrown.getStatusCode());
    }
}

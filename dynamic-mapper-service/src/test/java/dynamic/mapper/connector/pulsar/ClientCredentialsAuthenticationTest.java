/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.connector.pulsar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import org.apache.pulsar.client.api.AuthenticationDataProvider;
import org.junit.jupiter.api.Test;

class ClientCredentialsAuthenticationTest {

    @Test
    void authMethodIsClientCreds() {
        assertEquals("client_creds", new ClientCredentialsAuthentication("id", "secret").getAuthMethodName());
    }

    @Test
    void commandDataIsBase64OfClientIdColonSecret() {
        AuthenticationDataProvider data = new ClientCredentialsAuthentication("my-client", "s3cr:et").getAuthData();

        assertTrue(data.hasDataFromCommand());
        assertEquals("my-client:s3cr:et",
                new String(Base64.getDecoder().decode(data.getCommandData()), StandardCharsets.UTF_8));
    }

    @Test
    void nonAsciiCredentialsAreEncodedAsUtf8() {
        AuthenticationDataProvider data = new ClientCredentialsAuthentication("clïent", "pässwörd").getAuthData();

        assertEquals(Base64.getEncoder().encodeToString("clïent:pässwörd".getBytes(StandardCharsets.UTF_8)),
                data.getCommandData());
    }

    @Test
    void lifecycleAndConfigureCallsKeepTheConstructorCredentials() throws Exception {
        ClientCredentialsAuthentication auth = new ClientCredentialsAuthentication("a", "b");

        auth.configure(Map.of("clientId", "other"));
        auth.start();
        auth.close();

        assertEquals(Base64.getEncoder().encodeToString("a:b".getBytes(StandardCharsets.UTF_8)),
                auth.getAuthData().getCommandData());
    }
}

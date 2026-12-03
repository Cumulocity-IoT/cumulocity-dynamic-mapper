/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.Callable;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.sdk.client.Platform;
import com.cumulocity.sdk.client.RestConnector;

import dynamic.mapper.configuration.TrustedCertificateCollectionRepresentation;
import dynamic.mapper.configuration.TrustedCertificateRepresentation;
import dynamic.mapper.connector.core.client.Certificate;

/** Lookup of a tenant's trusted certificate by name and fingerprint, across paginated REST results. */
class CertificateServiceTest {

    private static final String TENANT = "t1";
    private static final String URL = "/tenant/tenants/t1/trusted-certificates";
    private static final String BODY = "MIIBAAAA";

    private RestConnector rest;
    private CertificateService service;

    @BeforeEach
    void setUp() throws Exception {
        rest = mock(RestConnector.class);
        Platform platform = mock(Platform.class);
        when(platform.rest()).thenReturn(rest);
        MicroserviceSubscriptionsService subscriptions = mock(MicroserviceSubscriptionsService.class);
        when(subscriptions.callForTenant(eq(TENANT), any(Callable.class))).thenAnswer(inv -> {
            Callable<?> c = inv.getArgument(1);
            return c.call();
        });
        service = new CertificateService(platform, subscriptions);
    }

    private static TrustedCertificateRepresentation cert(String name, String fingerprint, String pem) {
        TrustedCertificateRepresentation c = new TrustedCertificateRepresentation();
        c.setName(name);
        c.setFingerprint(fingerprint);
        c.setCertInPemFormat(pem);
        return c;
    }

    private static TrustedCertificateCollectionRepresentation page(String next,
            TrustedCertificateRepresentation... certs) {
        TrustedCertificateCollectionRepresentation p = new TrustedCertificateCollectionRepresentation();
        p.setCertificates(List.of(certs));
        p.setNext(next);
        return p;
    }

    private void serve(String url, TrustedCertificateCollectionRepresentation page) {
        when(rest.get(eq(url), any(jakarta.ws.rs.core.MediaType.class), eq(TrustedCertificateCollectionRepresentation.class))).thenReturn(page);
    }

    @Test
    void findsCertificateByNameAndFingerprintIgnoringColonsSpacesAndCase() {
        serve(URL, page(null, cert("other", "AA", BODY), cert("ca", "aa:BB:cc:01", BODY)));

        Certificate result = service.loadCertificateByName("ca", "AA BB CC 01", TENANT, "conn");

        assertEquals("aa:BB:cc:01", result.getFingerprint());
        assertTrue(result.getCertInPemFormat().contains("-----BEGIN CERTIFICATE-----"));
        assertTrue(result.getCertInPemFormat().contains(BODY));
    }

    @Test
    void sameNameWithDifferentFingerprintIsNotAMatch() {
        serve(URL, page(null, cert("ca", "AA:BB", BODY)));

        assertNull(service.loadCertificateByName("ca", "CC:DD", TENANT, "conn"));
    }

    @Test
    void sameFingerprintWithDifferentNameIsNotAMatch() {
        serve(URL, page(null, cert("ca", "AA:BB", BODY)));

        assertNull(service.loadCertificateByName("other", "AA:BB", TENANT, "conn"));
    }

    @Test
    void followsNextLinkToFindCertificateOnALaterPage() {
        serve(URL, page("/next?page=2", cert("a", "11", BODY)));
        serve("/next?page=2", page(null, cert("ca", "22", BODY)));

        Certificate result = service.loadCertificateByName("ca", "22", TENANT, "conn");

        assertEquals("22", result.getFingerprint());
        verify(rest).get(eq("/next?page=2"), any(jakarta.ws.rs.core.MediaType.class), eq(TrustedCertificateCollectionRepresentation.class));
    }

    @Test
    void stopsAtAnEmptyPageEvenWhenANextLinkIsPresent() {
        serve(URL, page("/next?page=2", cert("a", "11", BODY)));
        serve("/next?page=2", page("/next?page=3"));

        assertNull(service.loadCertificateByName("ca", "22", TENANT, "conn"));

        verify(rest, times(2)).get(anyString(), any(jakarta.ws.rs.core.MediaType.class), eq(TrustedCertificateCollectionRepresentation.class));
    }

    @Test
    void paginationIsCappedAt100PagesWhenTheServerKeepsReturningANextLink() {
        serve(URL, page(URL, cert("a", "11", BODY)));

        assertNull(service.loadCertificateByName("ca", "22", TENANT, "conn"));

        verify(rest, times(100)).get(eq(URL), any(jakarta.ws.rs.core.MediaType.class), eq(TrustedCertificateCollectionRepresentation.class));
    }

    @Test
    void restFailureYieldsNullInsteadOfThrowing() {
        when(rest.get(anyString(), any(jakarta.ws.rs.core.MediaType.class), eq(TrustedCertificateCollectionRepresentation.class)))
                .thenThrow(new RuntimeException("503"));

        assertNull(service.loadCertificateByName("ca", "22", TENANT, "conn"));
    }

    @Test
    void barePemBodyGetsCertificateMarkers() {
        serve(URL, page(null, cert("ca", "22", BODY)));

        String pem = service.loadCertificateByName("ca", "22", TENANT, "conn").getCertInPemFormat();

        assertEquals("-----BEGIN CERTIFICATE-----\n" + BODY + "\n-----END CERTIFICATE-----", pem);
    }

    @Test
    void pemThatAlreadyHasMarkersIsKeptAsIs() {
        String full = "-----BEGIN CERTIFICATE-----\n" + BODY + "\n-----END CERTIFICATE-----";
        serve(URL, page(null, cert("ca", "22", full)));

        assertEquals(full, service.loadCertificateByName("ca", "22", TENANT, "conn").getCertInPemFormat());
    }

    @Test
    void matchingCertificateWithoutPemContentYieldsNull() {
        serve(URL, page(null, cert("ca", "22", ""), cert("nopem", "33", null)));

        assertNull(service.loadCertificateByName("ca", "22", TENANT, "conn"));
        assertNull(service.loadCertificateByName("nopem", "33", TENANT, "conn"));
    }

    @Test
    void trustedCertificateWithoutNameIsSkippedAndLaterMatchesAreStillFound() {
        serve(URL, page(null, cert(null, "11", BODY), cert("ca", "22", "VALIDBODY")));

        var found = service.loadCertificateByName("ca", "22", TENANT, "conn");

        assertTrue(found != null, "a name-less certificate must not hide the valid one listed after it");
        assertTrue(found.getCertInPemFormat().contains("VALIDBODY"), found.getCertInPemFormat());
    }

    @Test
    void trustedCertificateWithoutNameIsNeverReturnedForANamedLookup() {
        serve(URL, page(null, cert(null, "11", BODY)));

        assertNull(service.loadCertificateByName("ca", "11", TENANT, "conn"));
    }
}

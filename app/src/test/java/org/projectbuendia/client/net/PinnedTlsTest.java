// Copyright 2026 The Project Buendia Authors
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not
// use this file except in compliance with the License.  You may obtain a copy
// of the License at: http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software distrib-
// uted under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES
// OR CONDITIONS OF ANY KIND, either express or implied.  See the License for
// specific language governing permissions and limitations under the License.

package org.projectbuendia.client.net;

import org.junit.Test;

import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLSession;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PinnedTlsTest {
    // SHA-256 of each test certificate's public key, from
    // openssl x509 -pubkey -noout | openssl pkey -pubin -outform DER | sha256sum
    private static final String A_SPKI = "DC144142ECAF5CF5B18EF226C254E2C740A88E1ABAA7CA639ABC5F81686F7FB4";
    private static final String B_SPKI = "2EBDD104B38EC177D961F4D50AFA7440DB6424B41A1A651623DA16B59001962D";

    private static X509Certificate cert(String name) throws Exception {
        try (InputStream in = PinnedTlsTest.class.getResourceAsStream("/tls/" + name + ".crt")) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    @Test public void spkiMatchesOpenssl() throws Exception {
        assertEquals(A_SPKI, PinnedTls.spkiSha256(cert("a")));
        assertEquals(B_SPKI, PinnedTls.spkiSha256(cert("b")));
    }

    @Test public void matchingKeyIsTrusted() throws Exception {
        PinnedTls.verifyPin(A_SPKI, cert("a"));
    }

    @Test public void otherKeyIsRefused() throws Exception {
        try {
            PinnedTls.verifyPin(A_SPKI, cert("b"));
            fail("another key was trusted");
        } catch (CertificateException expected) {
            assertTrue(expected.getMessage().contains("does not match"));
        }
    }

    @Test public void noPinTrustsNothing() throws Exception {
        try {
            PinnedTls.verifyPin("", cert("a"));
            fail("a server was trusted with no fingerprint set");
        } catch (CertificateException expected) {
            assertTrue(expected.getMessage().contains("no server key fingerprint"));
        }
    }

    @Test public void emptyChainIsRefused() {
        try {
            new PinnedTls.PinTrustManager(A_SPKI).checkServerTrusted(new X509Certificate[0], "RSA");
            fail("an empty chain was trusted");
        } catch (CertificateException expected) {
            // refused
        }
    }

    /** The hostname verifier re-checks the pin on every connection, a resumed TLS session included. */
    @Test public void verifierRechecksThePeerKey() throws Exception {
        PinnedTls.PinTrustManager manager = new PinnedTls.PinTrustManager(A_SPKI);
        assertTrue(manager.verify("10.0.0.5", session(cert("a"))));
        assertFalse(manager.verify("10.0.0.5", session(cert("b"))));
        assertFalse(manager.verify("10.0.0.5", session()));
    }

    /** An SSLSession that only answers getPeerCertificates, as the verifier needs. */
    private static SSLSession session(Certificate... peer) {
        return (SSLSession) Proxy.newProxyInstance(PinnedTlsTest.class.getClassLoader(),
            new Class<?>[] {SSLSession.class}, (proxy, method, args) -> {
                if (method.getName().equals("getPeerCertificates")) return peer;
                throw new UnsupportedOperationException(method.getName());
            });
    }

    @Test public void fingerprintAsTypedIsNormalised() {
        String typed = "dc:14:41:42 ec:af:5c:f5:b1:8e:f2:26:c2:54:e2:c7:40:a8:8e:1a:ba:a7:ca:63:9a:bc:5f:81:68:6f:7f:b4";
        assertEquals(A_SPKI, PinnedTls.normalise(typed));
        assertTrue(PinnedTls.isValid(PinnedTls.normalise(typed)));
        assertEquals("", PinnedTls.normalise(null));
    }

    @Test public void shortOrNonHexFingerprintIsInvalid() {
        assertFalse(PinnedTls.isValid(A_SPKI.substring(1)));
        assertFalse(PinnedTls.isValid(A_SPKI.substring(1) + "G"));
        assertFalse(PinnedTls.isValid(""));
    }
}

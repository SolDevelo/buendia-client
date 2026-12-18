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

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import org.projectbuendia.client.App;
import org.projectbuendia.client.DevTools;
import org.projectbuendia.client.utils.Logger;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Locale;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.ConnectionSpec;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;

/**
 * The HTTPS client every connection to the site server uses. A site server has its own self-signed certificate,
 * so no certificate authority is trusted: the server is accepted only when the SHA-256 of its certificate's
 * public key (SPKI) equals the fingerprint set on the tablet. With no fingerprint set, nothing is trusted.
 */
public final class PinnedTls {
    private static final Logger LOG = Logger.create();

    private static OkHttpClient sClient;
    private static String sClientPin;

    private PinnedTls() {}

    /**
     * Returns the client for the fingerprint currently set. A changed fingerprint gets a new client, with a new
     * TLS context and connection pool, so no connection or resumed TLS session from the old one is reused.
     */
    public static synchronized OkHttpClient client() {
        String pin = App.getSettings().getServerKeySha256();
        if (sClient == null || !pin.equals(sClientPin)) {
            sClient = build(pin);
            sClientPin = pin;
        }
        return sClient;
    }

    private static OkHttpClient build(String pin) {
        PinTrustManager trustManager = new PinTrustManager(pin);
        SSLContext context;
        try {
            context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {trustManager}, null);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TLS is not available", e);
        }
        // In debug builds, DevTools lets Stetho inspect all our network requests.
        return DevTools.addNetworkInspector(new OkHttpClient.Builder())
            .sslSocketFactory(context.getSocketFactory(), trustManager)
            .hostnameVerifier(trustManager)
            .connectionSpecs(Collections.singletonList(ConnectionSpec.MODERN_TLS))
            .protocols(Collections.singletonList(Protocol.HTTP_1_1))
            .build();
    }

    /** Removes separators and spaces and upper-cases a fingerprint as typed. */
    public static @NonNull String normalise(String fingerprint) {
        return fingerprint == null ? "" : fingerprint.replaceAll("[:\\s]", "").toUpperCase(Locale.ROOT);
    }

    /** Whether a normalised fingerprint is a SHA-256 in hex. */
    public static boolean isValid(String normalised) {
        return normalised.matches("[0-9A-F]{64}");
    }

    /** The upper-case hex SHA-256 of a certificate's DER-encoded public key (SubjectPublicKeyInfo). */
    public static @NonNull String spkiSha256(X509Certificate certificate) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getPublicKey().getEncoded());
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02X", b));
            return hex.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Throws unless the certificate's public key matches the pin; an empty pin matches nothing. */
    @VisibleForTesting static void verifyPin(String pin, X509Certificate leaf) throws CertificateException {
        if (pin.isEmpty()) throw new CertificateException("no server key fingerprint is set");
        if (!spkiSha256(leaf).equals(pin)) {
            throw new CertificateException("the server's key does not match the fingerprint");
        }
    }

    /**
     * Trusts exactly the server whose public key matches the pin. Also the hostname verifier: the certificate is
     * for an address the user typed, so the name is not checked, but the pin is checked again on every
     * connection, including one whose TLS session was resumed without a new certificate check.
     */
    @VisibleForTesting static class PinTrustManager implements X509TrustManager, HostnameVerifier {
        private final String pin;

        PinTrustManager(String pin) {
            this.pin = pin;
        }

        void check(X509Certificate leaf) throws CertificateException {
            try {
                verifyPin(pin, leaf);
            } catch (CertificateException e) {
                LOG.w("TLS: %s (the server's key is %s)", e.getMessage(), spkiSha256(leaf));
                throw e;
            }
        }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("no server certificate");
            check(chain[0]);
        }

        @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
            throw new CertificateException("client certificates are not accepted");
        }

        @Override public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        @Override public boolean verify(String hostname, SSLSession session) {
            try {
                Certificate[] chain = session.getPeerCertificates();
                if (chain.length == 0 || !(chain[0] instanceof X509Certificate)) return false;
                verifyPin(pin, (X509Certificate) chain[0]);  // the handshake's check already logged a refusal
                return true;
            } catch (SSLPeerUnverifiedException | CertificateException e) {
                return false;
            }
        }
    }
}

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

import androidx.annotation.Nullable;

import java.util.Locale;

import okhttp3.HttpUrl;

/** Turns the server address a user types (a host or IP, optionally with a port) into the site's HTTPS URLs. */
public final class ServerAddress {
    private ServerAddress() {}

    /**
     * Returns {@code https://<host>[:port]/openmrs} for an address such as {@code 10.0.0.5}, {@code 10.0.0.5:8443},
     * {@code https://site.local} or {@code fe80::1}; {@code null} if it is empty, malformed, carries a path, or
     * asks for plain HTTP.
     */
    public static @Nullable String openmrsRootUrl(String typed) {
        HttpUrl base = parse(typed);
        return base == null ? null : base.newBuilder().encodedPath("/openmrs").build().toString();
    }

    private static @Nullable HttpUrl parse(String typed) {
        String text = typed == null ? "" : typed.trim();
        String lower = text.toLowerCase(Locale.ROOT);
        if (text.isEmpty() || lower.startsWith("http://")) return null;
        if (lower.startsWith("https://")) text = text.substring("https://".length());
        // A bare IPv6 address has more than one colon and no brackets yet.
        if (text.indexOf(':') != text.lastIndexOf(':') && !text.startsWith("[")) text = "[" + text + "]";
        HttpUrl url = HttpUrl.parse("https://" + text);
        if (url == null) return null;
        if (!url.encodedPath().equals("/") || url.encodedQuery() != null || url.encodedFragment() != null) return null;
        if (!url.username().isEmpty() || !url.password().isEmpty()) return null;  // no credentials in the address
        return url;
    }
}

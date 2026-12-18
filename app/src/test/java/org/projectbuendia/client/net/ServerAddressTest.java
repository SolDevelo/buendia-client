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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class ServerAddressTest {
    @Test public void ipBecomesHttpsOpenmrsUrl() {
        assertEquals("https://10.0.0.5/openmrs", ServerAddress.openmrsRootUrl(" 10.0.0.5 "));
    }

    @Test public void portIsKept() {
        assertEquals("https://10.0.0.5:9431/openmrs", ServerAddress.openmrsRootUrl("10.0.0.5:9431"));
    }

    @Test public void httpsSchemeIsAccepted() {
        assertEquals("https://site.local/openmrs", ServerAddress.openmrsRootUrl("https://site.local"));
        assertEquals("https://site.local/openmrs", ServerAddress.openmrsRootUrl("HTTPS://site.local/"));
    }

    @Test public void plainHttpIsRefused() {
        assertNull(ServerAddress.openmrsRootUrl("http://10.0.0.5"));
        assertNull(ServerAddress.openmrsRootUrl("HTTP://10.0.0.5:9430"));
    }

    @Test public void bareIpv6IsBracketed() {
        assertEquals("https://[fe80::1]/openmrs", ServerAddress.openmrsRootUrl("fe80::1"));
        assertEquals("https://[fe80::1]:9431/openmrs", ServerAddress.openmrsRootUrl("[fe80::1]:9431"));
    }

    @Test public void emptyOrJunkIsRefused() {
        assertNull(ServerAddress.openmrsRootUrl(""));
        assertNull(ServerAddress.openmrsRootUrl(null));
        assertNull(ServerAddress.openmrsRootUrl("10.0.0.5/openmrs"));
        assertNull(ServerAddress.openmrsRootUrl("bad host"));
        assertNull(ServerAddress.openmrsRootUrl("user:pass@10.0.0.5"));
    }
}

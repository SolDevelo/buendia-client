package org.projectbuendia.client.sync.outbox;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class OutboxUrlTest {
    @Test public void trailingSlashAndHostCaseAreIgnored() {
        assertEquals("http://10.0.2.2:9400/openmrs",
            Outbox.normalizeUrl(" HTTP://10.0.2.2:9400/openmrs// "));
    }

    @Test public void pathCaseIsKept() {
        assertEquals("http://buendia/OpenMRS", Outbox.normalizeUrl("http://Buendia/OpenMRS/"));
    }

    @Test public void nullIsEmpty() {
        assertEquals("", Outbox.normalizeUrl(null));
    }
}

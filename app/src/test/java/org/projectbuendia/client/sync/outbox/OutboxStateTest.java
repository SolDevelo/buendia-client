package org.projectbuendia.client.sync.outbox;

import org.junit.Test;
import org.projectbuendia.client.sync.outbox.OutboxState.ErrorKind;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
import static org.projectbuendia.client.sync.outbox.OutboxState.FAILED;
import static org.projectbuendia.client.sync.outbox.OutboxState.PENDING;
import static org.projectbuendia.client.sync.outbox.OutboxState.SENDING;
import static org.projectbuendia.client.sync.outbox.OutboxState.SENT;

public class OutboxStateTest {
    @Test public void claimOnlyFromPending() {
        assertEquals(SENDING, PENDING.claim());
        for (OutboxState s : new OutboxState[] {SENDING, SENT, FAILED}) {
            assertThrows(s::claim);
        }
    }

    @Test public void successFromSendingIsSent() {
        assertEquals(SENT, SENDING.onSuccess());
        assertThrows(PENDING::onSuccess);
    }

    @Test public void networkErrorReturnsToPending() {
        assertEquals(PENDING, SENDING.onError(ErrorKind.NETWORK));
    }

    @Test public void refusedGoesToFailed() {
        assertEquals(FAILED, SENDING.onError(ErrorKind.REFUSED));
    }

    @Test public void failedIsNotClaimable() {
        assertThrows(FAILED::claim);
    }

    @Test public void recoverSendingToPending() {
        assertEquals(PENDING, SENDING.recover());
        assertEquals(PENDING, PENDING.recover());
        assertEquals(SENT, SENT.recover());
        assertEquals(FAILED, FAILED.recover());
    }

    @Test public void illegalTransitionThrows() {
        assertThrows(() -> SENT.onError(ErrorKind.NETWORK));
        assertThrows(() -> FAILED.onSuccess());
    }

    @Test public void classifyNoResponseIsNetwork() {
        assertEquals(ErrorKind.NETWORK, OutboxState.classify(null));
    }

    @Test public void classify5xxIsNetwork() {
        assertEquals(ErrorKind.NETWORK, OutboxState.classify(500));
        assertEquals(ErrorKind.NETWORK, OutboxState.classify(503));
    }

    @Test public void classify401And404AreNetwork() {
        assertEquals(ErrorKind.NETWORK, OutboxState.classify(401));
        assertEquals(ErrorKind.NETWORK, OutboxState.classify(404));
    }

    @Test public void classify400And409AreRefused() {
        assertEquals(ErrorKind.REFUSED, OutboxState.classify(400));
        assertEquals(ErrorKind.REFUSED, OutboxState.classify(409));
        assertEquals(ErrorKind.REFUSED, OutboxState.classify(422));
    }

    private static void assertThrows(Runnable r) {
        try {
            r.run();
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
        }
    }
}

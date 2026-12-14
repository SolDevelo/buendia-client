package org.projectbuendia.client.sync.outbox;

import com.android.volley.NetworkResponse;
import com.android.volley.NoConnectionError;
import com.android.volley.ServerError;
import com.android.volley.VolleyError;

import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** Outbox.statusOf must see through OpenMrsServer.wrapErrorListener, which rewraps the Volley error. */
public class OutboxStatusTest {
    private static VolleyError wrapped(VolleyError original) {
        return new VolleyError("server message", original);  // as wrapErrorListener does
    }

    @Test public void statusOfWrapped409() {
        VolleyError e = wrapped(new ServerError(
            new NetworkResponse(409, new byte[0], Collections.emptyMap(), false)));
        assertEquals(Integer.valueOf(409), Outbox.statusOf(e));
        assertEquals(OutboxState.ErrorKind.REFUSED, OutboxState.classify(Outbox.statusOf(e)));
    }

    @Test public void statusOfWrapped500IsAnsweredNetwork() {
        VolleyError e = wrapped(new ServerError(
            new NetworkResponse(500, new byte[0], Collections.emptyMap(), false)));
        assertEquals(Integer.valueOf(500), Outbox.statusOf(e));  // answered: the flush skips it
        assertEquals(OutboxState.ErrorKind.NETWORK, OutboxState.classify(500));
    }

    @Test public void statusOfNoConnectionIsNull() {
        assertNull(Outbox.statusOf(wrapped(new NoConnectionError())));
    }
}

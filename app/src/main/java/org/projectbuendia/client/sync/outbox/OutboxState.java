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

package org.projectbuendia.client.sync.outbox;

/**
 * The states of an outbox item and the rules for moving between them.  Pure Java, so that
 * the rules can be unit-tested without a device.
 *
 * <pre>
 *   PENDING --claim--> SENDING --success--> SENT
 *                         |--network error--> PENDING (sent again later)
 *                         |--refused-------> FAILED  (not sent again)
 *   SENDING --recover (app start)--> PENDING
 * </pre>
 *
 * Resending is safe because every item carries its own uuids and the server returns the
 * stored record for a repeated create.
 */
public enum OutboxState {
    PENDING, SENDING, SENT, FAILED;

    /** How a failed send is treated. */
    public enum ErrorKind {
        /** No answer, a timeout, or an answer that may change on retry: keep the item queued. */
        NETWORK,
        /** The server refused the item itself: retrying will not help. */
        REFUSED
    }

    public OutboxState claim() {
        return move(PENDING, SENDING);
    }

    public OutboxState onSuccess() {
        return move(SENDING, SENT);
    }

    public OutboxState onError(ErrorKind kind) {
        return move(SENDING, kind == ErrorKind.REFUSED ? FAILED : PENDING);
    }

    /** At app start, an item left SENDING by a killed process is queued again. */
    public OutboxState recover() {
        return this == SENDING ? PENDING : this;
    }

    private OutboxState move(OutboxState from, OutboxState to) {
        if (this != from) {
            throw new IllegalStateException("Outbox item is " + this + ", expected " + from);
        }
        return to;
    }

    /**
     * Classifies a failed send by its HTTP status (null when there was no answer).  Only a
     * validation or conflict answer is final; 401/403 (credentials), 404 (OpenMRS still
     * starting), 408, 429 and 5xx may succeed later.
     */
    public static ErrorKind classify(Integer status) {
        if (status == null) return ErrorKind.NETWORK;
        switch (status) {
            case 400:
            case 409:
            case 422:
                return ErrorKind.REFUSED;
            default:
                return ErrorKind.NETWORK;
        }
    }
}

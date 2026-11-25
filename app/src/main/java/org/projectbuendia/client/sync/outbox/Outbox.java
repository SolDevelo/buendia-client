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

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.android.volley.VolleyError;
import com.android.volley.toolbox.RequestFuture;
import com.google.common.base.Joiner;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.projectbuendia.client.App;
import org.projectbuendia.client.events.data.OutboxChangedEvent;
import org.projectbuendia.client.json.JsonEncounter;
import org.projectbuendia.client.net.OpenMrsServer;
import org.projectbuendia.client.providers.Contracts.Observations;
import org.projectbuendia.client.sync.outbox.OutboxState.ErrorKind;
import org.projectbuendia.client.utils.Logger;
import org.projectbuendia.models.Encounter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Writes made on this tablet that the server has not confirmed yet (EVO-48 tasks 48.3/48.4).
 * Kept in its own file, outbox.db, because the cache (buendia.db) is dropped on every
 * schema upgrade and on App.reset.  Only encounters go through it so far.
 *
 * <p>Each row belongs to the server it was saved against: rows of another server are kept
 * but neither sent nor shown as pending.  Sending is minimal: once right after the save, and
 * again at the start of every sync (stopping at the first network failure).  The full sender
 * (order per patient, backoff, "needs attention") is task 48.8.
 */
public class Outbox extends SQLiteOpenHelper {
    private static final Logger LOG = Logger.create();

    public static final String FILENAME = "outbox.db";
    private static final int VERSION = 1;
    private static final String TABLE = "outbox";
    public static final String OP_ADD_ENCOUNTER = "encounter.add";

    /** Sends run here, off the app's serial AsyncTask queue, so a slow server blocks no UI task. */
    private final ExecutorService mSender = Executors.newSingleThreadExecutor();

    public Outbox(Context context) {
        super(context, FILENAME, null, VERSION);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE + " ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "item_uuid TEXT UNIQUE NOT NULL,"  // the encounter uuid
            + "operation TEXT NOT NULL,"
            + "payload TEXT NOT NULL,"  // the request body, client uuids included
            + "cache_rows TEXT NOT NULL,"  // the cache rows to show it locally (JSON)
            + "obs_uuids TEXT NOT NULL,"  // comma-separated, for the chart's pending mark
            + "patient_uuid TEXT,"
            + "user_uuid TEXT,"
            + "server_url TEXT NOT NULL,"
            + "created_millis INTEGER NOT NULL,"
            + "attempts INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL,"
            + "last_error TEXT)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Unlike the cache, this file holds data that exists nowhere else: an upgrade may
        // only add columns or tables, never drop them.
    }

    /** The server rows belong to: the OpenMRS root URL, normalized so that "x/" equals "x". */
    static String normalizeUrl(String url) {
        String u = url == null ? "" : url.trim().replaceAll("/+$", "");
        int i = u.indexOf("://");
        int j = i < 0 ? -1 : u.indexOf('/', i + 3);
        if (i < 0) return u;
        String head = (j < 0 ? u : u.substring(0, j)).toLowerCase(Locale.US);
        return j < 0 ? head : head + u.substring(j);
    }

    private static String currentServer() {
        return normalizeUrl(App.getSettings().getOpenmrsUrl());
    }

    /** Queues an encounter whose uuids are all set; returns the row id. */
    public long enqueue(Encounter encounter, ContentValues[] cacheRows) throws JSONException {
        List<String> obsUuids = new ArrayList<>();
        for (ContentValues cv : cacheRows) obsUuids.add(cv.getAsString(Observations.UUID));
        ContentValues row = new ContentValues();
        row.put("item_uuid", encounter.uuid);
        row.put("operation", OP_ADD_ENCOUNTER);
        row.put("payload", encounter.toJson().toString());
        row.put("cache_rows", toJson(cacheRows).toString());
        row.put("obs_uuids", Joiner.on(',').join(obsUuids));
        row.put("patient_uuid", encounter.patientUuid);
        row.put("user_uuid", encounter.providerUuid);
        row.put("server_url", currentServer());
        row.put("created_millis", System.currentTimeMillis());
        row.put("state", OutboxState.PENDING.name());
        return getWritableDatabase().insertOrThrow(TABLE, null, row);
    }

    /** Sends one item soon, on the outbox's own thread. */
    public void sendSoon(long id) {
        mSender.execute(() -> sendOne(id));
    }

    /** At most this many items per sync, so a slow server cannot hold a sync (or App.reset) long. */
    private static final int MAX_PER_FLUSH = 10;

    /**
     * Sends this server's pending items, oldest first, on the calling (sync) thread.  Stops
     * when the server does not answer, so a dead link costs one timeout per sync; an item the
     * server answers with an error is skipped, so it cannot hold back the items after it.
     */
    public void flush() {
        List<Long> ids = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(TABLE, new String[] {"id"},
            "state = ? AND server_url = ?", new String[] {OutboxState.PENDING.name(), currentServer()},
            null, null, "attempts, created_millis, id", "" + MAX_PER_FLUSH)) {  // retried ones last
            while (c.moveToNext()) ids.add(c.getLong(0));
        }
        if (!ids.isEmpty()) LOG.i("Outbox: flushing %d pending item(s)", ids.size());
        for (long id : ids) {
            if (!sendOne(id)) break;
        }
    }

    /**
     * Sends one item if it is still PENDING for this server.  Returns false only when the
     * server did not answer (the caller should stop sending for now).
     */
    boolean sendOne(long id) {
        SQLiteDatabase db = getWritableDatabase();
        String payload, patientUuid;
        try (Cursor c = db.query(TABLE, new String[] {"payload", "patient_uuid"},
            "id = ? AND state = ? AND server_url = ?",
            new String[] {"" + id, OutboxState.PENDING.name(), currentServer()}, null, null, null)) {
            if (!c.moveToFirst()) return true;  // already sent, or not this server's
            payload = c.getString(0);
            patientUuid = c.getString(1);
        }
        // Claim it: only one sender (save-time or sync-time) wins.
        ContentValues claim = new ContentValues();
        claim.put("state", OutboxState.PENDING.claim().name());
        if (db.update(TABLE, claim, "id = ? AND state = ?",
            new String[] {"" + id, OutboxState.PENDING.name()}) != 1) return true;

        ErrorKind failure = null;
        String error = null;
        boolean answered = true;  // false: no answer at all (stop the flush)
        JsonEncounter stored = null;
        try {
            RequestFuture<JsonEncounter> future = RequestFuture.newFuture();
            App.getServer().addEncounter(new JSONObject(payload), future, future);
            stored = future.get(OpenMrsServer.TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Integer status = statusOf(e.getCause());
            // An unreadable reply is still an answer: the server is up, so keep flushing.
            answered = status != null || causedBy(e, JSONException.class);
            failure = OutboxState.classify(status);
            error = (status != null ? "HTTP " + status + ": " : "") + messageOf(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            answered = false;
            failure = ErrorKind.NETWORK;
            error = "interrupted";
        } catch (Exception e) {  // a timeout (no answer), or an unreadable payload
            answered = !(e instanceof TimeoutException);
            failure = ErrorKind.NETWORK;
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        if (stored != null) {
            try {  // the server's copy carries the same uuids, so it replaces the local rows
                App.getResolver().bulkInsert(
                    Observations.URI, Encounter.fromJson(stored).toContentValuesArray());
            } catch (RuntimeException e) {
                LOG.e(e, "Outbox: item %d stored on the server; local refresh failed", id);
            }
        }
        if (failure != null && App.getSettings().getServerResponsesFabricated()) {
            // Developer setting: pretend the server accepted what it failed to take.
            LOG.w("Outbox: server responses fabricated; marking item %d sent after: %s", id, error);
            failure = null;
        }

        OutboxState next = failure == null
            ? OutboxState.SENDING.onSuccess() : OutboxState.SENDING.onError(failure);
        if (failure != null) {
            db.execSQL("UPDATE " + TABLE + " SET state = ?, attempts = attempts + 1, last_error = ?"
                + " WHERE id = ?", new Object[] {next.name(), error, id});
            LOG.w("Outbox: item %d %s after send: %s", id, next, error);
        } else {
            ContentValues done = new ContentValues();
            done.put("state", next.name());
            done.putNull("last_error");
            db.update(TABLE, done, "id = ?", new String[] {"" + id});
            LOG.i("Outbox: item %d sent", id);
        }
        App.getCrudEventBus().post(new OutboxChangedEvent(patientUuid));
        return answered;
    }

    /** At app start, on the outbox's thread: recover interrupted sends, refill the cache. */
    public void startUp(ContentResolver resolver) {
        mSender.execute(() -> {
            recover();
            rematerialize(resolver);
        });
    }

    /** At app start: an item left SENDING by a killed process is queued again. */
    public void recover() {
        ContentValues values = new ContentValues();
        values.put("state", OutboxState.SENDING.recover().name());
        int n = getWritableDatabase().update(TABLE, values, "state = ?",
            new String[] {OutboxState.SENDING.name()});
        if (n > 0) LOG.i("Outbox: %d interrupted send(s) queued again", n);
    }

    /**
     * Puts this server's unconfirmed items back into the cache.  Called at app start (the
     * first cache access runs Database.onUpgrade, which drops the cache) and after App.reset.
     */
    public void rematerialize(ContentResolver resolver) {
        List<ContentValues> rows = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query(TABLE, new String[] {"cache_rows"},
            "state != ? AND server_url = ?", new String[] {OutboxState.SENT.name(), currentServer()},
            null, null, "created_millis, id")) {
            while (c.moveToNext()) {
                try {
                    JSONArray array = new JSONArray(c.getString(0));
                    for (int i = 0; i < array.length(); i++) rows.add(fromJson(array.getJSONObject(i)));
                } catch (JSONException e) {
                    LOG.e(e, "Outbox: unreadable cache rows");
                }
            }
        }
        if (!rows.isEmpty()) {
            resolver.bulkInsert(Observations.URI, rows.toArray(new ContentValues[0]));
            LOG.i("Outbox: %d pending observation(s) restored to the cache", rows.size());
        }
    }

    /** The uuids of this patient's observations not yet confirmed by this server. */
    public Set<String> pendingObsUuids(String patientUuid) {
        Set<String> uuids = new HashSet<>();
        try (Cursor c = getReadableDatabase().query(TABLE, new String[] {"obs_uuids"},
            "patient_uuid = ? AND state != ? AND server_url = ?",
            new String[] {patientUuid, OutboxState.SENT.name(), currentServer()},
            null, null, null)) {
            while (c.moveToNext()) {
                for (String uuid : c.getString(0).split(",")) {
                    if (!uuid.isEmpty()) uuids.add(uuid);
                }
            }
        }
        return uuids;
    }

    /** The HTTP status of a failed request; OpenMrsServer wraps the Volley error once. */
    static Integer statusOf(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof VolleyError && ((VolleyError) t).networkResponse != null) {
                return ((VolleyError) t).networkResponse.statusCode;
            }
        }
        return null;
    }

    private static boolean causedBy(Throwable error, Class<? extends Throwable> type) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (type.isInstance(t)) return true;
        }
        return false;
    }

    private static String messageOf(Throwable t) {
        return t == null ? "" : String.valueOf(t.getMessage());
    }

    private static JSONArray toJson(ContentValues[] rows) throws JSONException {
        JSONArray array = new JSONArray();
        for (ContentValues cv : rows) {
            JSONObject object = new JSONObject();
            for (String key : cv.keySet()) {
                Object value = cv.get(key);
                object.put(key, value == null ? JSONObject.NULL : value);
            }
            array.put(object);
        }
        return array;
    }

    private static ContentValues fromJson(JSONObject object) throws JSONException {
        ContentValues cv = new ContentValues();
        JSONArray names = object.names();
        for (int i = 0; names != null && i < names.length(); i++) {
            String key = names.getString(i);
            Object value = object.get(key);
            if (value == JSONObject.NULL) cv.putNull(key);
            else if (value instanceof Number) cv.put(key, ((Number) value).longValue());
            else cv.put(key, value.toString());
        }
        return cv;
    }
}

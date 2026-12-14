// Copyright 2015 The Project Buendia Authors
//
// Licensed under the Apache License, Version 2.0 (the "License"); you may not
// use this file except in compliance with the License.  You may obtain a copy
// of the License at: http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software distrib-
// uted under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES
// OR CONDITIONS OF ANY KIND, either express or implied.  See the License for
// specific language governing permissions and limitations under the License.

package org.projectbuendia.models.tasks;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.os.AsyncTask;

import org.projectbuendia.client.App;
import org.projectbuendia.client.events.CrudEventBus;
import org.projectbuendia.client.events.data.EncounterAddFailedEvent;
import org.projectbuendia.client.events.data.ItemCreatedEvent;
import org.projectbuendia.client.events.data.ItemLoadFailedEvent;
import org.projectbuendia.client.events.data.ItemLoadedEvent;
import org.projectbuendia.client.filter.db.encounter.EncounterUuidFilter;
import org.projectbuendia.models.Encounter;
import org.projectbuendia.client.net.Server;
import org.projectbuendia.client.providers.Contracts.Observations;
import org.projectbuendia.client.utils.Logger;

/**
 * An {@link AsyncTask} that queues a patient encounter in the outbox, shows it locally at once,
 * and has the outbox send it to the server (EVO-48).
 * <p/>
 * <p>If the operation succeeds, a {@link ItemCreatedEvent} is posted on the given
 * {@link CrudEventBus} with the added encounter. If the operation fails, a
 * {@link EncounterAddFailedEvent} is posted instead.
 */
public class AddEncounterTask extends AsyncTask<Void, Void, EncounterAddFailedEvent> {
    // TODO: Factor out common code between this class and AddPatientTask.
    private static final Logger LOG = Logger.create();

    private final TaskFactory mTaskFactory;
    private final Server mServer;
    private final ContentResolver mContentResolver;
    private final Encounter mEncounter;
    private final CrudEventBus mBus;

    private String mUuid;
    private long mOutboxId;

    /** Creates a new {@link AddEncounterTask}. */
    public AddEncounterTask(
        TaskFactory taskFactory,
        Server server,
        ContentResolver contentResolver,
        Encounter encounter,
        CrudEventBus bus
    ) {
        mTaskFactory = taskFactory;
        mServer = server;
        mContentResolver = contentResolver;
        mEncounter = encounter;
        mBus = bus;
    }

    @Override protected EncounterAddFailedEvent doInBackground(Void... params) {
        // EVO-48 (48.4): the encounter is queued in the outbox and shown at once; the server
        // is asked afterwards, off this queue.  Client uuids make every resend idempotent.
        Encounter encounter = mEncounter.withClientUuids();
        ContentValues[] cvs = encounter.toContentValuesArray();
        try {
            mOutboxId = App.getOutbox().enqueue(encounter, cvs);
        } catch (Exception e) {
            LOG.e(e, "Could not queue the encounter");
            return new EncounterAddFailedEvent(EncounterAddFailedEvent.Reason.UNKNOWN, e);
        }
        if (cvs.length > 0) {
            mContentResolver.bulkInsert(Observations.URI, cvs);
            if (DenormalizeObsTask.needsDenormalization(cvs)) {
                App.getModel().denormalizeObservations(mBus, encounter.patientUuid);
            }
        } else {
            LOG.w("Encounter was queued but contained no observations.");
        }
        mUuid = encounter.uuid;
        return null;
    }

    @Override protected void onPostExecute(EncounterAddFailedEvent event) {
        // If an error occurred, post the error event.
        if (event != null) {
            mBus.post(event);
            return;
        }
        App.getOutbox().sendSoon(mOutboxId);

        // Otherwise, start a fetch task to fetch the encounter from the database.
        mBus.register(new CreationEventSubscriber());
        LoadItemTask<Encounter> task = mTaskFactory.newLoadItemTask(
            Observations.URI, null, new EncounterUuidFilter(), mUuid, Encounter::load, mBus);
        task.execute();
    }

    // After updating an encounter, we fetch the encounter from the database. The result of the
    // fetch determines if adding a patient was truly successful and propagates a new event to
    // report success/failure.
    @SuppressWarnings("unused") // Called by reflection from EventBus.
    private final class CreationEventSubscriber {
        public void onEventMainThread(ItemLoadedEvent<?> event) {
            if (event.item instanceof Encounter) {
                mBus.post(new ItemCreatedEvent<>((Encounter) event.item));
                mBus.unregister(this);
            }
        }

        public void onEventMainThread(ItemLoadFailedEvent event) {
            mBus.post(new EncounterAddFailedEvent(
                EncounterAddFailedEvent.Reason.FAILED_TO_FETCH_SAVED_OBSERVATION,
                new Exception(event.error)));
            mBus.unregister(this);
        }
    }
}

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

package org.projectbuendia.client.ui;

import android.app.Dialog;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;

import org.projectbuendia.client.App;
import org.projectbuendia.client.R;
import org.projectbuendia.client.events.user.FetchUsersTaskFailedEvent;
import org.projectbuendia.client.events.user.UsersFetchedEvent;
import org.projectbuendia.client.ui.login.LoginActivity;
import org.projectbuendia.client.net.ServerAddress;
import org.projectbuendia.client.user.FetchUsersTask;
import org.projectbuendia.client.utils.Utils;

/**
 * The starting activity for the app.  The app cannot navigate to any other
 * activities until a successful authorization taken place.
 */
public class AuthorizationActivity extends BaseActivity {
    private EditText serverField;
    private EditText serverKeyField;
    private EditText usernameField;
    private EditText passwordField;
    private Button authorizeButton;
    private Dialog progressDialog;

    @Override public boolean onCreateImpl(Bundle state) {
        if (!super.onCreateImpl(state)) return false;
        if (settings.isAuthorized()) {
            Utils.jumpToActivity(this, LoginActivity.class);
            return false;
        }

        getActionBar().setDisplayUseLogoEnabled(false);
        getActionBar().setIcon(R.drawable.ic_launcher);  // don't show the back arrow
        getActionBar().setDisplayHomeAsUpEnabled(false);  // don't behave like a back button

        // This is the starting activity for the app, so show the app name and version.
        setTitle(getString(R.string.app_name) + " " + getString(R.string.app_version));

        setContentView(R.layout.authorization_activity);
        serverField = findViewById(R.id.server_field);
        serverKeyField = findViewById(R.id.server_key_field);
        usernameField = findViewById(R.id.openmrs_user_field);
        passwordField = findViewById(R.id.openmrs_password_field);
        authorizeButton = findViewById(R.id.authorize_button);

        new EditTextWatcher(serverField, serverKeyField, usernameField, passwordField).onChange(this::updateUi);
        authorizeButton.setOnClickListener(this::submit);

        populateFields();
        updateUi();
        Utils.focusFirstEmptyField(serverField, serverKeyField, usernameField, passwordField);
        return true;
    }

    private void populateFields() {
        serverField.setText(settings.getServer());
        serverKeyField.setText(settings.getServerKeySha256());
        usernameField.setText(settings.getOpenmrsUser());
        passwordField.setText(settings.getOpenmrsPassword());
    }

    private void updateUi() {
        String server = serverField.getText().toString().trim();
        String username = usernameField.getText().toString();
        String password = passwordField.getText().toString();
        authorizeButton.setEnabled(Utils.hasChars(server)
            && Utils.hasChars(serverKeyField.getText().toString())
            && Utils.hasChars(username) && Utils.hasChars(password));
    }

    private void submit(View view) {
        String server = serverField.getText().toString().trim();
        String username = usernameField.getText().toString();
        String password = passwordField.getText().toString();
        // Checked on submit, not per keystroke; both are saved before the first request, which they secure.
        if (ServerAddress.openmrsRootUrl(server) == null) {
            serverField.setError(getString(R.string.server_address_invalid));
            return;
        }
        if (!settings.setServerKeySha256(serverKeyField.getText().toString())) {
            serverKeyField.setError(getString(R.string.server_key_invalid));
            return;
        }
        settings.setServer(server);
        new FetchUsersTask(App.getCrudEventBus(), server, username, password).execute();
        progressDialog = u.showProgressDialog(
            getString(R.string.title_authorizing), getString(R.string.please_wait_ellipsis));
    }

    protected void onResume() {
        super.onResume();
        App.getCrudEventBus().register(this);
    }

    protected void onPause() {
        App.getCrudEventBus().unregister(this);
        super.onPause();
    }

    public void onEventMainThread(UsersFetchedEvent event) {
        progressDialog.dismiss();
        BigToast.show(R.string.authorization_successful);
        settings.authorize(event.server, event.username, event.password);
        Utils.jumpToActivity(this, LoginActivity.class);
    }

    public void onEventMainThread(FetchUsersTaskFailedEvent event) {
        progressDialog.dismiss();
        BigToast.show(R.string.authorization_failed);
        settings.deauthorize();
    }
}

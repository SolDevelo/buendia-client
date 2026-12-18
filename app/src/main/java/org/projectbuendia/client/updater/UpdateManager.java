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

package org.projectbuendia.client.updater;

import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;

import com.android.volley.NoConnectionError;
import com.android.volley.Response;
import com.android.volley.VolleyError;

import org.joda.time.Duration;
import org.joda.time.Instant;
import org.projectbuendia.client.AppSettings;
import org.projectbuendia.client.R;
import org.projectbuendia.client.events.UpdateAvailableEvent;
import org.projectbuendia.client.events.UpdateNotAvailableEvent;
import org.projectbuendia.client.events.UpdateReadyToInstallEvent;
import org.projectbuendia.client.json.JsonUpdateInfo;
import org.projectbuendia.client.net.PinnedTls;
import org.projectbuendia.client.utils.LexicographicVersion;
import org.projectbuendia.client.utils.Logger;

import java.io.File;
import java.io.IOException;
import java.util.List;

import de.greenrobot.event.EventBus;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okio.BufferedSink;
import okio.Okio;

/**
 * An object that manages auto-updating of the application from a configurable package server.
 * <p/>
 * <p>This class requires that all methods be called from the main thread.
 */
public class UpdateManager {

    /**
     * The minimal version number.
     * <p/>
     * <p>This value is smaller than any other version. If the current application has this version,
     * any non-minimal update will be installed over it. If an update has this version, it will
     * never be installed over any the current application.
     */
    public static final LexicographicVersion MINIMAL_VERSION = LexicographicVersion.parse("0");
    private static final Logger LOG = Logger.create();
    /**
     * The update manager's module name for updates to this app.  A name of "foo"
     * means the updates are saved as "foo-1.2.apk", "foo-1.3.apk" on disk.
     */
    private static final String MODULE_NAME = "buendia-client";
    /** Sub-folder of the app's external files folder that holds downloaded updates. */
    private static final String DOWNLOAD_SUBDIR = "updates";
    /** Authority suffix of the FileProvider declared in the manifest. */
    private static final String FILE_PROVIDER_SUFFIX = ".updates";
    /** Suffix of the file a download writes to; it is renamed to the .apk name only once complete. */
    private static final String PARTIAL_SUFFIX = ".part";

    private final Object mLock = new Object();

    private final Application mApplication;
    private final PackageServer mServer;

    private final PackageManager mPackageManager;
    private final LexicographicVersion mCurrentVersion;
    private final AppSettings mSettings;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    private Instant mLastCheckForUpdateTime = new Instant(0 /*instant*/);
    private AvailableUpdateInfo mLastAvailableUpdateInfo = null;

    // TODO: Consider caching this in SharedPreferences OR standardizing the location of it
    // so that we can check for it on application launch.
    private DownloadedUpdateInfo mLastDownloadedUpdateInfo = null;

    private final Object mDownloadLock = new Object();

    // The running download over the pinned HTTPS client, its file and version (null when none).
    private Call mDownloadCall = null;
    private File mDownloadFile = null;
    private LexicographicVersion mDownloadVersion = null;

    /**
     * Ensures that a check for available updates has been initiated within the
     * last update interval period {@see AppSettings#getApkUpdateInterval()},
     * or initiates one.  May post events that update the UI even if no new
     * server check is initiated.  The check proceeds asynchronously in the
     * background and eventually posts the relevant events {@see postEvent()}.
     * Clients should call this method and then check for two sticky events:
     * UpdateAvailableEvent and UpdateReadyToInstallEvent.
     */
    public void checkForUpdate() {
        if (!mSettings.hasPackageServer()) {  // no package server configured (a LIME site has none yet)
            EventBus.getDefault().removeStickyEvent(UpdateAvailableEvent.class);
            EventBus.getDefault().removeStickyEvent(UpdateReadyToInstallEvent.class);
            return;
        }
        Instant now = Instant.now();
        if (now.isBefore(mLastCheckForUpdateTime.plus(
            Duration.standardSeconds(mSettings.getApkUpdateInterval() - 1)))) {
            if (!isDownloadInProgress()) {
                // This immediate check just updates the event state to match any current
                // knowledge of an available or downloaded update.  The more interesting
                // calls to postEvents occur below in PackageIndexReceivedListener and
                // finishDownload.
                postEvents();
            }
            return;
        }

        PackageIndexReceivedListener listener = new PackageIndexReceivedListener();
        mServer.getPackageIndex(listener, listener);
        mLastCheckForUpdateTime = now;
    }

    /** Returns true if a download is in progress. */
    public boolean isDownloadInProgress() {
        return mDownloadCall != null;
    }

    /**
     * Posts events notifying of whether a file is available to be downloaded, or a
     * file is downloaded and ready to install.  See {@link UpdateReadyToInstallEvent},
     * {@link UpdateAvailableEvent}, and {@link UpdateNotAvailableEvent} for details.
     */
    protected void postEvents() {
        EventBus bus = EventBus.getDefault();
        if (mLastDownloadedUpdateInfo.shouldInstall()
            && mLastDownloadedUpdateInfo.downloadedVersion.greaterThanOrEqualTo(
            mLastAvailableUpdateInfo.availableVersion)) {
            bus.postSticky(new UpdateReadyToInstallEvent(mLastDownloadedUpdateInfo));
        } else if (mLastAvailableUpdateInfo.shouldUpdate()) {
            bus.removeStickyEvent(UpdateReadyToInstallEvent.class);
            bus.postSticky(new UpdateAvailableEvent(mLastAvailableUpdateInfo));
        } else {
            bus.removeStickyEvent(UpdateReadyToInstallEvent.class);
            bus.removeStickyEvent(UpdateAvailableEvent.class);
            bus.post(new UpdateNotAvailableEvent());
        }
    }

    /**
     * Starts downloading an available update in the background over the pinned HTTPS client (the same
     * certificate check as every other request to the site), into the app's own updates folder.
     * @return whether a new download was started; {@code false} if the download failed to start.
     */
    public boolean startDownload(AvailableUpdateInfo availableUpdateInfo) {
        synchronized (mDownloadLock) {
            if (isDownloadInProgress()
                && availableUpdateInfo.availableVersion.equals(mDownloadVersion)) {
                return true;  // a second tap on "Download" while this version downloads
            }
            cancelDownload();

            try {
                HttpUrl url = HttpUrl.parse(availableUpdateInfo.updateUri.toString());
                if (url == null || !url.isHttps()) {
                    LOG.w("Refusing an update URL that is not HTTPS: %1$s", availableUpdateInfo.updateUri);
                    return false;
                }
                File dir = getDownloadDirectory();
                if (dir == null) {
                    LOG.e("no external storage is available, can't start download");
                    return false;
                }
                deleteDownloadedApks(dir);
                String filename = MODULE_NAME + "-"
                    + availableUpdateInfo.availableVersion + ".apk";
                File file = new File(dir, filename);
                File partial = new File(dir, filename + PARTIAL_SUFFIX);
                Call call = PinnedTls.client().newCall(new Request.Builder().url(url).build());
                mDownloadCall = call;
                mDownloadFile = file;
                mDownloadVersion = availableUpdateInfo.availableVersion;
                // Take the "Download" bar down while this download runs; the next check after it
                // ends brings back whichever bar applies (the "Install" bar on success).
                EventBus.getDefault().removeStickyEvent(UpdateAvailableEvent.class);
                call.enqueue(new Callback() {
                    @Override public void onFailure(@NonNull Call c, @NonNull IOException e) {
                        LOG.w("Update download failed: %1$s: %2$s", url, e.getMessage());
                        mMainHandler.post(() -> finishDownload(c, false));
                    }

                    @Override public void onResponse(@NonNull Call c, @NonNull okhttp3.Response response) {
                        boolean ok = false;
                        try (okhttp3.Response r = response) {
                            if (!r.isSuccessful() || r.body() == null) {
                                LOG.w("Update download failed with HTTP %1$d: %2$s", r.code(), url);
                            } else {
                                try (BufferedSink sink = Okio.buffer(Okio.sink(partial))) {
                                    sink.writeAll(r.body().source());
                                }
                                ok = partial.renameTo(file);
                                if (!ok) LOG.w("Could not move the download to %1$s", file);
                            }
                        } catch (IOException | RuntimeException e) {  // never let a write failure escape OkHttp's thread
                            LOG.w("Update download failed: %1$s: %2$s", url, e.getMessage());
                        }
                        if (!ok && partial.exists() && !partial.delete()) {
                            LOG.w("Could not delete a partial download: %1$s", partial);
                        }
                        boolean success = ok;
                        mMainHandler.post(() -> finishDownload(c, success));
                    }
                });
                LOG.i("Starting download: " + url + " -> " + filename + " in " + dir);
                return true;
            } catch (Exception e) {
                LOG.e(e, "Failed to download application update from "
                    + availableUpdateInfo.updateUri);
                mDownloadCall = null;
                return false;
            }
        }
    }

    /** Stops any currently running download. */
    public boolean cancelDownload() {
        synchronized (mDownloadLock) {
            if (isDownloadInProgress()) {
                mDownloadCall.cancel();
                mDownloadCall = null;
                return true;
            }
            return false;
        }
    }

    /**
     * True for the update files this class writes. A download writes to a ".part" file and
     * renames it once complete, so a cut-off download never looks like an update.
     */
    private static boolean isUpdateApk(File file) {
        String name = file.getName();
        return file.isFile() && name.startsWith(MODULE_NAME + "-") && name.endsWith(".apk");
    }

    /**
     * Returns the directory in which updates are downloaded (the app's own external files
     * folder, shared with the installer through the FileProvider in the manifest), or null
     * if storage is unavailable.
     */
    private File getDownloadDirectory() {
        return mApplication.getExternalFilesDir(DOWNLOAD_SUBDIR);
    }

    /** Deletes earlier downloads, so the folder holds at most the update being fetched. */
    private void deleteDownloadedApks(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if ((isUpdateApk(file) || file.getName().endsWith(PARTIAL_SUFFIX)) && !file.delete()) {
                LOG.w("Could not delete an old update: %1$s", file);
            }
        }
    }

    /** Installs the last downloaded update. */
    public void installUpdate(DownloadedUpdateInfo updateInfo) {
        // Android 8+ installs an app's update only once the user allows this app as a source.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            && !mPackageManager.canRequestPackageInstalls()) {
            LOG.i("Asking the user to allow installs from this app");
            // A plain text toast: Android keeps showing it over Settings, where our own
            // BigToast view would be dropped as soon as this app leaves the foreground.
            Toast.makeText(mApplication, R.string.update_allow_installs, Toast.LENGTH_LONG).show();
            mApplication.startActivity(
                new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + mApplication.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        }
        File apk = new File(Uri.parse(updateInfo.path).getPath());
        Uri apkUri = FileProvider.getUriForFile(
            mApplication, mApplication.getPackageName() + FILE_PROVIDER_SUFFIX, apk);
        Intent installIntent = new Intent(Intent.ACTION_VIEW)
            .setDataAndType(apkUri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        mApplication.startActivity(installIntent);
    }

    UpdateManager(Application application, PackageServer packageServer, AppSettings settings) {
        mApplication = application;
        mServer = packageServer;
        mSettings = settings;
        mPackageManager = application.getPackageManager();
        mCurrentVersion = getCurrentVersion();
        mLastAvailableUpdateInfo = AvailableUpdateInfo.getInvalid(mCurrentVersion);
        mLastDownloadedUpdateInfo = DownloadedUpdateInfo.getInvalid(mCurrentVersion);
    }

    /** Returns the version of the application. */
    private LexicographicVersion getCurrentVersion() {
        PackageInfo packageInfo;
        try {
            packageInfo =
                mPackageManager.getPackageInfo(mApplication.getPackageName(), 0 /*flags*/);
        } catch (PackageManager.NameNotFoundException e) {
            LOG.e(
                e,
                "No package found with the name " + mApplication.getPackageName() + ". "
                    + "This should never happen.");
            return MINIMAL_VERSION;
        }

        try {
            return LexicographicVersion.parse(packageInfo.versionName);
        } catch (IllegalArgumentException e) {
            LOG.w("App has an invalid version (or is a dev build): " + packageInfo.versionName);
            return MINIMAL_VERSION;
        }
    }

    private DownloadedUpdateInfo getLastDownloadedUpdateInfo() {
        File downloadDirectoryFile = getDownloadDirectory();
        if (downloadDirectoryFile == null) {
            LOG.e("no external storage is available, no download directory for updates");
            return DownloadedUpdateInfo.getInvalid(mCurrentVersion);
        }
        if (!downloadDirectoryFile.exists()) {
            return DownloadedUpdateInfo.getInvalid(mCurrentVersion);
        }
        if (!downloadDirectoryFile.isDirectory()) {
            LOG.e(
                "The path in which updates are downloaded is not a directory: '%1$s'",
                downloadDirectoryFile.toString());
            return DownloadedUpdateInfo.getInvalid(mCurrentVersion);
        }

        File[] files = downloadDirectoryFile.listFiles();
        File latestApk = null;
        for (File file : files) {
            if (isUpdateApk(file)
                && (latestApk == null || file.lastModified() > latestApk.lastModified())) {
                latestApk = file;
            }
        }

        if (latestApk == null) {
            return DownloadedUpdateInfo.getInvalid(mCurrentVersion);
        } else {
            return DownloadedUpdateInfo
                .fromUri(mCurrentVersion, "file://" + latestApk.getAbsolutePath());
        }
    }

    /** A listener that receives the index of available .apk files from the package server. */
    private class PackageIndexReceivedListener
        implements Response.Listener<List<JsonUpdateInfo>>, Response.ErrorListener {

        @Override public void onResponse(List<JsonUpdateInfo> response) {
            synchronized (mLock) {
                mLastAvailableUpdateInfo =
                    AvailableUpdateInfo.fromResponse(mCurrentVersion, response);
                if (isDownloadInProgress()) {
                    return;  // a download runs; finishDownload posts the events
                }
                mLastDownloadedUpdateInfo = getLastDownloadedUpdateInfo();
                LOG.i("received package index; lastAvailableUpdate: " + mLastAvailableUpdateInfo
                    + "; lastDownloadedUpdate: " + mLastDownloadedUpdateInfo);
                postEvents();
            }
        }

        @Override public void onErrorResponse(VolleyError error) {
            String message = "Server failed; will retry shortly";
            if (error != null && error.networkResponse != null) {
                message = "Server failed (" + error.networkResponse.statusCode + "); will retry shortly";
            }
            if (error instanceof NoConnectionError) {
                LOG.w(message + " - " + error);
            } else {
                LOG.w(error, message);
            }
            // assume no update is available
            EventBus.getDefault().post(new UpdateNotAvailableEvent());
        }
    }

    /** Ends a download on the main thread: checks the downloaded APK and posts the matching events. */
    private void finishDownload(Call call, boolean success) {
        synchronized (mDownloadLock) {
            if (call != mDownloadCall) return;  // cancelled, or replaced by a newer download
            mDownloadCall = null;
            if (!success) return;

            // The file this class chose: the one the FileProvider can hand to the installer.
            mLastDownloadedUpdateInfo = DownloadedUpdateInfo.fromUri(
                mCurrentVersion, "file://" + mDownloadFile.getAbsolutePath());
            LOG.i("downloaded update: " + mLastDownloadedUpdateInfo);

            if (!mLastDownloadedUpdateInfo.isValid) {
                LOG.w(
                    "The last update downloaded from the server is invalid. Update checks "
                        + "will not occur for the next %1$d seconds.",
                    mSettings.getApkUpdateInterval());

                // Set the last available update info to an invalid value so as to prevent
                // further download attempts.
                mLastAvailableUpdateInfo = AvailableUpdateInfo.getInvalid(mCurrentVersion);

                return;
            }

            if (!mLastAvailableUpdateInfo.availableVersion
                .greaterThanOrEqualTo(mLastDownloadedUpdateInfo.downloadedVersion)) {
                LOG.w(
                    "The last update downloaded from the server was reported to have "
                        + "version '%1$s' but actually has version '%2$s'. This "
                        + "indicates a server configuration problem. Update checks "
                        + "will not occur for the next %3$d seconds.",
                    mLastAvailableUpdateInfo.availableVersion.toString(),
                    mLastDownloadedUpdateInfo.downloadedVersion.toString(),
                    mSettings.getApkUpdateInterval());

                // Set the last available update info to an invalid value so as to prevent
                // further download attempts.
                mLastAvailableUpdateInfo = AvailableUpdateInfo.getInvalid(mCurrentVersion);

                return;
            }

            postEvents();
        }
    }
}

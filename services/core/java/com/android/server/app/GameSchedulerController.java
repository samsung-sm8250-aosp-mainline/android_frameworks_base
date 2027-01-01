/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.app;

import android.annotation.NonNull;
import android.app.ActivityManager;
import android.app.UidObserver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.RemoteException;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Slog;

import java.util.Map;
import java.util.Set;

/**
 * Runs the CPU scheduler for games of the device while a game is on top, or always.
 *
 * <p>Such a scheduler is a service of the device tree that loads a sched_ext program. It follows
 * the property {@link #PROPERTY}. Devices that have one declare {@link #FEATURE}.
 *
 * <p>Everything except for the constructor runs on the handler.
 */
final class GameSchedulerController {
    private static final String TAG = "GameSchedulerController";

    private static final String FEATURE = "org.vanadium.game_scheduler";
    private static final String PROPERTY = "sys.game_scheduler";

    /** One of the modes below. */
    private static final String SETTING_MODE = "game_scheduler";
    /** {@code package=1,package=0,...}: the apps that are, or are not, to be taken for games. */
    private static final String SETTING_APPS = "game_scheduler_apps";

    private static final int MODE_OFF = 0;
    private static final int MODE_GAMES = 1;
    private static final int MODE_ALWAYS = 2;

    /** Starting takes seconds, so keep it during a look at a message or a permission dialog. */
    private static final long STOP_DELAY_MILLIS = 10_000;

    private final Context mContext;
    private final Handler mHandler;
    private final PackageManager mPackageManager;
    private final Runnable mStop = () -> setRunning(false);

    private final Set<Integer> mTopUids = new ArraySet<>();
    private Map<String, Boolean> mApps = Map.of();
    private int mMode = MODE_OFF;
    private boolean mRunning;

    GameSchedulerController(Context context, Handler handler) {
        mContext = context;
        mHandler = handler;
        mPackageManager = context.getPackageManager();
    }

    /** Does nothing on devices without such a scheduler. */
    void start() {
        if (!mPackageManager.hasSystemFeature(FEATURE)) {
            return;
        }
        mHandler.post(() -> {
            // It is still running if only the framework started again.
            mRunning = SystemProperties.getBoolean(PROPERTY, false);

            final ContentResolver resolver = mContext.getContentResolver();
            final ContentObserver observer = new ContentObserver(mHandler) {
                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    loadSettings();
                }
            };
            for (String setting : new String[] {SETTING_MODE, SETTING_APPS}) {
                resolver.registerContentObserver(Settings.Global.getUriFor(setting),
                        false /* notifyForDescendants */, observer, UserHandle.USER_ALL);
            }
            try {
                // Only reports the apps that become, or stop being, the top one.
                ActivityManager.getService().registerUidObserver(new TopObserver(),
                        ActivityManager.UID_OBSERVER_PROCSTATE | ActivityManager.UID_OBSERVER_GONE,
                        ActivityManager.PROCESS_STATE_TOP, null);
            } catch (RemoteException e) {
                Slog.w(TAG, "Could not register the observer", e);
            }
            loadSettings();
        });
    }

    private final class TopObserver extends UidObserver {
        @Override
        public void onUidGone(int uid, boolean disabled) {
            mHandler.post(() -> setTop(uid, false));
        }

        @Override
        public void onUidStateChanged(int uid, int procState, long procStateSeq, int capability) {
            mHandler.post(() -> setTop(uid, procState == ActivityManager.PROCESS_STATE_TOP));
        }
    }

    private void setTop(int uid, boolean top) {
        if (top ? mTopUids.add(uid) : mTopUids.remove(uid)) {
            update();
        }
    }

    private void loadSettings() {
        final ContentResolver resolver = mContext.getContentResolver();
        mMode = Settings.Global.getInt(resolver, SETTING_MODE, MODE_OFF);
        final Map<String, Boolean> apps = new ArrayMap<>();
        final String value = Settings.Global.getString(resolver, SETTING_APPS);
        if (!TextUtils.isEmpty(value)) {
            for (String entry : value.split(",")) {
                final int separator = entry.indexOf('=');
                if (separator > 0) {
                    apps.put(entry.substring(0, separator), entry.endsWith("=1"));
                }
            }
        }
        mApps = apps;
        update();
    }

    private void update() {
        mHandler.removeCallbacks(mStop);
        if (mMode == MODE_ALWAYS || (mMode == MODE_GAMES && isGameOnTop())) {
            setRunning(true);
        } else if (mRunning && mMode == MODE_GAMES) {
            mHandler.postDelayed(mStop, STOP_DELAY_MILLIS);
        } else {
            setRunning(false);
        }
    }

    private boolean isGameOnTop() {
        for (int uid : mTopUids) {
            final String[] packages = mPackageManager.getPackagesForUid(uid);
            if (packages == null) {
                continue;
            }
            for (String packageName : packages) {
                if (isGame(packageName, UserHandle.getUserId(uid))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isGame(@NonNull String packageName, int userId) {
        final Boolean choice = mApps.get(packageName);
        if (choice != null) {
            return choice;
        }
        try {
            final ApplicationInfo info =
                    mPackageManager.getApplicationInfoAsUser(packageName, 0 /* flags */, userId);
            return info.category == ApplicationInfo.CATEGORY_GAME
                    || (info.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void setRunning(boolean running) {
        if (mRunning == running) {
            return;
        }
        Slog.i(TAG, running ? "Starting the scheduler for games" : "Stopping it");
        try {
            SystemProperties.set(PROPERTY, running ? "1" : "0");
            mRunning = running;
        } catch (RuntimeException e) {
            Slog.e(TAG, "Could not set " + PROPERTY, e);
        }
    }
}

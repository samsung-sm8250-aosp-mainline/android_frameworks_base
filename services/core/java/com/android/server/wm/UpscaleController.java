/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.wm;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.ContentResolver;
import android.content.Context;
import android.content.res.CompatibilityInfo.CompatScale;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.IBinder;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Slog;
import android.view.SurfaceControl;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.Set;

/**
 * Lets the user choose apps that draw at a lower resolution, and has SurfaceFlinger enlarge them
 * with Snapdragon Game Super Resolution 1.
 *
 * <p>The app sees a smaller window through the same mechanism as the downscaling of the game
 * modes, and nothing is loaded into its process.
 */
final class UpscaleController implements CompatScaleProvider {
    private static final String TAG = "UpscaleController";

    /**
     * {@code package=scale:sharpness,...}, in percent. A scale of 100 keeps the full resolution.
     * Used by the processes that start after the change.
     */
    private static final String SETTING_APPS = "upscale_apps";

    /**
     * {@code scale:sharpness;package,...} for all the other apps except for these packages. Only
     * read at boot, as a process cannot change its scale and most of them are running afterwards.
     */
    private static final String SETTING_ALL_APPS = "upscale_all_apps";

    private static final int MIN_SCALE = 30;
    private static final int FULL_SCALE = 100;

    private record Quality(int scale, int sharpness) {
        @Nullable
        static Quality parse(String text) {
            final String[] parts = text.split(":");
            if (parts.length != 2) {
                return null;
            }
            try {
                final int scale = Integer.parseInt(parts[0]);
                final int sharpness = Integer.parseInt(parts[1]);
                return scale >= MIN_SCALE && scale <= FULL_SCALE && sharpness >= 0
                        ? new Quality(scale, sharpness) : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    private final Context mContext;

    // Replaced as a whole, as they are read with and without the lock of the window manager.
    private volatile Map<String, Quality> mApps = Map.of();
    private volatile Set<String> mExcluded = Set.of();
    @Nullable
    private volatile Quality mAllApps;
    @Nullable
    private volatile IBinder mShader;

    UpscaleController(Context context) {
        mContext = context;
    }

    /** Must run before the first app starts. */
    void systemReady(Handler handler) {
        try {
            mShader = SurfaceControl.registerShader("sgsr1", SgsrShader.SOURCE);
        } catch (RuntimeException e) {
            Slog.e(TAG, "Could not register the shader", e);
        }
        if (mShader == null) {
            // Without it the apps would only look worse.
            Slog.e(TAG, "No shader, apps keep the full resolution");
            return;
        }

        final ContentResolver resolver = mContext.getContentResolver();
        loadAllApps(resolver);
        loadApps(resolver);
        resolver.registerContentObserver(Settings.Global.getUriFor(SETTING_APPS),
                false /* notifyForDescendants */, new ContentObserver(handler) {
                    @Override
                    public void onChange(boolean selfChange) {
                        loadApps(resolver);
                    }
                }, UserHandle.USER_ALL);
    }

    private void loadApps(ContentResolver resolver) {
        final Map<String, Quality> apps = new ArrayMap<>();
        final String value = Settings.Global.getString(resolver, SETTING_APPS);
        if (!TextUtils.isEmpty(value)) {
            for (String entry : value.split(",")) {
                final int separator = entry.indexOf('=');
                final Quality quality =
                        separator > 0 ? Quality.parse(entry.substring(separator + 1)) : null;
                if (quality == null) {
                    Slog.w(TAG, "Ignoring " + entry);
                    continue;
                }
                apps.put(entry.substring(0, separator), quality);
            }
        }
        mApps = apps;
    }

    private void loadAllApps(ContentResolver resolver) {
        final String value = Settings.Global.getString(resolver, SETTING_ALL_APPS);
        if (TextUtils.isEmpty(value)) {
            return;
        }
        final String[] parts = value.split(";", 2);
        if (parts.length == 2) {
            mExcluded = new ArraySet<>(parts[1].split(","));
        }
        mAllApps = Quality.parse(parts[0]);
    }

    /** Returns null if the app keeps the full resolution. */
    @Nullable
    private Quality getQuality(String packageName, int uid) {
        // The system and its UI share windows with every app.
        if (packageName == null || !UserHandle.isApp(uid)
                || packageName.equals("com.android.systemui")) {
            return null;
        }
        Quality quality = mApps.get(packageName);
        if (quality == null && !mExcluded.contains(packageName)) {
            quality = mAllApps;
        }
        return quality == null || quality.scale() == FULL_SCALE ? null : quality;
    }

    @Nullable
    @Override
    public CompatScale getCompatScale(@NonNull String packageName, int uid) {
        final Quality quality = getQuality(packageName, uid);
        return quality == null ? null : new CompatScale((float) FULL_SCALE / quality.scale());
    }

    /** Sets the shader on the new surface of a window, if its app is scaled. */
    void onSurfaceCreated(WindowState win, SurfaceControl surface,
            SurfaceControl.Transaction transaction) {
        final IBinder shader = mShader;
        if (shader == null || win.mOverrideScale <= 1f || !win.hasCompatScale()) {
            return;
        }
        final Quality quality = getQuality(win.mAttrs.packageName, win.mSession.mUid);
        if (quality == null) {
            return;
        }
        final byte[] uniforms = ByteBuffer.allocate(Float.BYTES).order(ByteOrder.nativeOrder())
                .putFloat(quality.sharpness() / 100f).array();
        // Games draw in a SurfaceView, which is a child of this surface.
        transaction.setPostProcess(surface, shader, uniforms,
                SurfaceControl.Transaction.SAMPLE_SELF_AND_CHILDREN);
    }
}

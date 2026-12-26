/*
 * CPH2015 QS Volume — Media volume slider for ColorOS 6 Quick Settings
 * Copyright (C) 2026 anemia004
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.anemia.qsvolume;

import android.animation.ValueAnimator;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.SeekBar;

import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class QSVolumeHook implements IXposedHookLoadPackage {

    private static final String TAG = "QSVolumeCPH2015";
    private static final String LOG_PREFIX = "QSVolumeCPH2015: ";
    private static final String SYSUI_PKG = "com.android.systemui";
    private static final String VOLUME_ROW_TAG = "qsvolume_row_v1";

    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final String ACTION_STREAM_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION";
    private static final String EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE";
    private static final String EXTRA_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE";

    private static final float SAFE_CONNECT_VOLUME_RATIO = 0.40f;
    private static final long SAFE_CAP_WINDOW_MS = 1800L;

    private static final int ROUTE_BT = 1;
    private static final int ROUTE_WIRED = 2;

    private static final int DARK_TINT = 0xFF444444;
    private static final int LIGHT_TINT = 0xE0FFFFFF;
    private static final int MUTED_BG_COLOR = 0x38808080;

    private final WeakHashMap<ViewGroup, QsHolder> holders = new WeakHashMap<ViewGroup, QsHolder>();

    private boolean resIdsResolved = false;
    private int idQsBottom;
    private int idQsBrightness;
    private int idSlider;
    private int idQsFooter;
    private int idQsPanel;
    private int idExtraContainer;
    private int resMuteIconId;
    private int resBtIconId;
    private int resWiredIconId;
    private int resMediaIconId;

    private void logMsg(String msg) {
        Log.i(TAG, msg);
        XposedBridge.log(LOG_PREFIX + msg);
    }

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!SYSUI_PKG.equals(lpparam.packageName)) {
            return;
        }

        try {
            final Class<?> qsContainerClass = XposedHelpers.findClass(
                    "com.android.systemui.qs.QSContainerImpl", lpparam.classLoader
            );

            XposedHelpers.findAndHookMethod(qsContainerClass, "onFinishInflate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    injectVolumeRow((ViewGroup) param.thisObject);
                }
            });

            XposedBridge.hookAllMethods(qsContainerClass, "onMeasure", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    ensureBottomHeight((ViewGroup) param.thisObject);
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    ensureContainerMeasuredHeight((ViewGroup) param.thisObject);
                }
            });

            XposedBridge.hookAllMethods(qsContainerClass, "setExpansion", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length > 0 && param.args[0] instanceof Float) {
                        updateVisibilitySmooth((ViewGroup) param.thisObject, (Float) param.args[0]);
                    }
                }
            });

            XposedBridge.hookAllMethods(qsContainerClass, "updateExpansion", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        float exp = XposedHelpers.getFloatField(param.thisObject, "mQsExpansion");
                        updateVisibilitySmooth((ViewGroup) param.thisObject, exp);
                    } catch (Throwable ignored) {
                    }
                }
            });

        } catch (Throwable t) {
            logMsg("Hook init failed: " + t);
        }
    }

    private void resolveResourceIdsOnce(Resources res) {
        if (resIdsResolved) return;
        resIdsResolved = true;

        idQsBottom = res.getIdentifier("qs_bottom", "id", SYSUI_PKG);
        idQsBrightness = res.getIdentifier("qs_brightness", "id", SYSUI_PKG);
        idSlider = res.getIdentifier("slider", "id", SYSUI_PKG);
        idQsFooter = res.getIdentifier("qs_footer", "id", SYSUI_PKG);
        idQsPanel = res.getIdentifier("quick_settings_panel", "id", SYSUI_PKG);
        idExtraContainer = res.getIdentifier("extra_container", "id", SYSUI_PKG);

        resMuteIconId = firstDrawableId(res, "ic_volume_media_mute", "ic_volume_off");
        resBtIconId = firstDrawableId(res,
                "ic_volume_media_bt", "ic_volume_bt_sco",
                "ic_qs_bluetooth_connected", "ic_qs_bluetooth_on");
        resWiredIconId = firstDrawableId(res,
                "ic_volume_media_headset", "ic_volume_headset", "ic_headset");
        resMediaIconId = firstDrawableId(res, "ic_volume_media");
        if (resMediaIconId == 0) {
            resMediaIconId = android.R.drawable.ic_lock_silent_mode_off;
        }
    }

    private int firstDrawableId(Resources res, String... names) {
        for (String name : names) {
            int id = res.getIdentifier(name, "drawable", SYSUI_PKG);
            if (id != 0) return id;
        }
        return 0;
    }

    private void injectVolumeRow(final ViewGroup qsContainer) {
        if (qsContainer == null || holders.containsKey(qsContainer)
                || qsContainer.findViewWithTag(VOLUME_ROW_TAG) != null) {
            return;
        }

        final Context context = qsContainer.getContext();
        final Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final Resources res = context.getResources();
        final float density = res.getDisplayMetrics().density;

        resolveResourceIdsOnce(res);

        View qsBottomView = idQsBottom != 0 ? qsContainer.findViewById(idQsBottom) : null;
        View qsBrightnessView = idQsBrightness != 0 ? qsContainer.findViewById(idQsBrightness) : null;
        if (!(qsBottomView instanceof FrameLayout) || qsBrightnessView == null) {
            logMsg("Missing qs_bottom or qs_brightness");
            return;
        }

        final FrameLayout qsBottom = (FrameLayout) qsBottomView;
        final AudioManager audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            logMsg("AudioManager unavailable");
            return;
        }

        int defaultBottomH = dp(density, 61);
        int defaultBrightTop = dp(density, 21);
        int defaultBrightH = dp(density, 40);
        int gapPx = dp(density, 6);

        ViewGroup.LayoutParams bottomLp = qsBottom.getLayoutParams();
        int origBottomH = (bottomLp != null && bottomLp.height > 0) ? bottomLp.height : defaultBottomH;

        ViewGroup.LayoutParams brightLp = qsBrightnessView.getLayoutParams();
        int origBrightH = (brightLp != null && brightLp.height > 0) ? brightLp.height : defaultBrightH;
        int origBrightTop = (brightLp instanceof FrameLayout.LayoutParams
                && ((FrameLayout.LayoutParams) brightLp).topMargin > 0)
                ? ((FrameLayout.LayoutParams) brightLp).topMargin : defaultBrightTop;

        int extraH = origBrightH + gapPx;

        if (brightLp instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) brightLp;
            flp.gravity = Gravity.TOP;
            flp.topMargin = origBrightTop;
            flp.height = origBrightH;
            qsBrightnessView.setLayoutParams(flp);
        }

        final LinearLayout outerRow = new LinearLayout(context);
        outerRow.setTag(VOLUME_ROW_TAG);
        outerRow.setOrientation(LinearLayout.HORIZONTAL);
        outerRow.setGravity(Gravity.CENTER_VERTICAL);

        final RelativeLayout innerRow = new RelativeLayout(context);
        LinearLayout.LayoutParams innerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, origBrightH
        );
        innerLp.setMarginStart(dp(density, 17));
        innerLp.setMarginEnd(dp(density, 17));
        outerRow.addView(innerRow, innerLp);

        final GradientDrawable muteBgDrawable = new GradientDrawable();
        muteBgDrawable.setShape(GradientDrawable.RECTANGLE);
        muteBgDrawable.setCornerRadius(dp(density, 12));
        muteBgDrawable.setColor(Color.WHITE);

        final int muteBtnId = View.generateViewId();
        final ImageButton muteButton = new ImageButton(context);
        muteButton.setId(muteBtnId);
        muteButton.setScaleType(ImageView.ScaleType.FIT_CENTER);
        muteButton.setClickable(true);
        muteButton.setFocusable(true);
        muteButton.setLongClickable(true);
        muteButton.setContentDescription("Toggle media mute");
        muteButton.setBackground(muteBgDrawable);
        int btnPad = dp(density, 11);
        muteButton.setPadding(btnPad, btnPad, btnPad, btnPad);

        muteButton.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start();
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(110).start();
                }
                return false;
            }
        });

        RelativeLayout.LayoutParams muteLp = new RelativeLayout.LayoutParams(origBrightH, origBrightH);
        muteLp.addRule(RelativeLayout.ALIGN_PARENT_END);
        muteLp.addRule(RelativeLayout.CENTER_VERTICAL);
        muteLp.setMarginEnd(dp(density, 9));
        innerRow.addView(muteButton, muteLp);

        final VolumePillSlider pillSlider = new VolumePillSlider(context);
        pillSlider.setContentDescription("Media volume");

        View origSliderView = idSlider != 0 ? qsBrightnessView.findViewById(idSlider) : null;
        if (origSliderView instanceof SeekBar) {
            SeekBar bSeek = (SeekBar) origSliderView;
            Drawable pd = bSeek.getProgressDrawable();
            Drawable clonedPd = (pd != null && pd.getConstantState() != null)
                    ? pd.getConstantState().newDrawable().mutate() : null;
            int maxDrawH = 0;
            try {
                maxDrawH = XposedHelpers.getIntField(bSeek, "mMaxHeight");
            } catch (Throwable ignored) {
            }
            pillSlider.setNativeStyle(
                    clonedPd,
                    bSeek.getPaddingLeft(),
                    bSeek.getPaddingTop(),
                    bSeek.getPaddingRight(),
                    bSeek.getPaddingBottom(),
                    maxDrawH
            );
        }

        RelativeLayout.LayoutParams pillLp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        );
        pillLp.addRule(RelativeLayout.START_OF, muteBtnId);
        pillLp.setMarginStart(dp(density, 9));
        pillLp.setMarginEnd(dp(density, 8));
        innerRow.addView(pillSlider, pillLp);

        final ImageView volumeIcon = new ImageView(context);
        volumeIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        volumeIcon.setClickable(false);
        volumeIcon.setFocusable(false);

        int iconSizePx = dp(density, 15);
        RelativeLayout.LayoutParams iconLp = new RelativeLayout.LayoutParams(iconSizePx, iconSizePx);
        iconLp.addRule(RelativeLayout.CENTER_VERTICAL);
        iconLp.setMarginStart(dp(density, 28));
        innerRow.addView(volumeIcon, iconLp);

        final int maxVol = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        final int safeMaxVol = Math.max(1, Math.round(maxVol * SAFE_CONNECT_VOLUME_RATIO));
        final int initRoute = getAudioRouteMask(audioManager);
        final int initVol = getEffectiveMediaVolume(audioManager);

        final QsHolder holder = new QsHolder(
                qsBottom,
                idQsFooter != 0 ? qsContainer.findViewById(idQsFooter) : null,
                idQsPanel != 0 ? qsContainer.findViewById(idQsPanel) : null,
                idExtraContainer != 0 ? qsContainer.findViewById(idExtraContainer) : null,
                outerRow, pillSlider, volumeIcon, muteButton,
                audioManager, muteBgDrawable, dp(density, 18),
                origBottomH, extraH, maxVol, safeMaxVol, initRoute
        );
        if (initVol > 0) {
            holder.lastNonZeroVolume = initVol;
        }
        holders.put(qsContainer, holder);

        pillSlider.setMaxVol(maxVol);
        pillSlider.setVolumeImmediate(initVol);
        updateVolumeVisualsIfNeeded(res, holder, volumeIcon, muteButton, initVol, initRoute);

        pillSlider.setOnVolumeChangeListener(new VolumePillSlider.OnVolumeChangeListener() {
            @Override
            public void onVolumeChanged(int vol, boolean isFinal) {
                holder.safeCapUntilMs = 0L;
                if (vol > 0) {
                    holder.lastNonZeroVolume = vol;
                }
                if (!isFinal) {
                    pillSlider.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                }
                applyMediaVolume(audioManager, vol);
                updateVolumeVisualsIfNeeded(res, holder, volumeIcon, muteButton, vol, holder.lastRouteMask);
            }
        });

        muteButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                holder.safeCapUntilMs = 0L;
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                int cur = getEffectiveMediaVolume(audioManager);
                int target;
                if (cur > 0) {
                    holder.lastNonZeroVolume = cur;
                    target = 0;
                } else {
                    target = (holder.lastNonZeroVolume > 0) ? holder.lastNonZeroVolume : holder.safeMaxVol;
                }
                pillSlider.markSettling(320L);
                applyMediaVolume(audioManager, target);
                pillSlider.animateToVolume(target);
                updateVolumeVisualsIfNeeded(res, holder, volumeIcon, muteButton, target, holder.lastRouteMask);
            }
        });

        muteButton.setOnLongClickListener(new View.OnLongClickListener() {
            @SuppressWarnings("deprecation")
            @Override
            public boolean onLongClick(View v) {
                try {
                    appContext.sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
                    Intent intent = new Intent(Settings.ACTION_SOUND_SETTINGS);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    appContext.startActivity(intent);
                    return true;
                } catch (Throwable t) {
                    logMsg("Sound settings launch failed: " + t);
                    return false;
                }
            }
        });

        final Handler mainHandler = new Handler(Looper.getMainLooper());

        final Runnable enforceEarSafeAndSync = new Runnable() {
            @Override
            public void run() {
                int routeNow = getAudioRouteMask(audioManager);
                int prevRoute = holder.lastRouteMask;
                boolean newlyConnected = (((routeNow & ROUTE_BT) != 0) && ((prevRoute & ROUTE_BT) == 0))
                        || (((routeNow & ROUTE_WIRED) != 0) && ((prevRoute & ROUTE_WIRED) == 0));
                holder.lastRouteMask = routeNow;

                long now = SystemClock.uptimeMillis();
                if (newlyConnected) {
                    holder.safeCapUntilMs = now + SAFE_CAP_WINDOW_MS;
                } else if (routeNow == 0) {
                    holder.safeCapUntilMs = 0L;
                }

                int current = getEffectiveMediaVolume(audioManager);
                boolean clamped = false;
                if (routeNow != 0 && now <= holder.safeCapUntilMs) {
                    if (current > holder.safeMaxVol) {
                        current = holder.safeMaxVol;
                        holder.lastNonZeroVolume = holder.safeMaxVol;
                        pillSlider.markSettling(400L);
                        applyMediaVolume(audioManager, holder.safeMaxVol);
                        clamped = true;
                    } else if (holder.lastNonZeroVolume > holder.safeMaxVol) {
                        holder.lastNonZeroVolume = holder.safeMaxVol;
                    }
                } else if (current > 0) {
                    holder.lastNonZeroVolume = current;
                }

                if (outerRow.getVisibility() == View.VISIBLE
                        && (clamped || !pillSlider.isDraggingOrSettling())) {
                    pillSlider.animateToVolume(current);
                    updateVolumeVisualsIfNeeded(res, holder, volumeIcon, muteButton, current, routeNow);
                } else {
                    holder.lastVisualStateMask = -1;
                }
            }
        };

        final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                if (!containsExternalAudioDevice(addedDevices)) return;
                mainHandler.removeCallbacks(enforceEarSafeAndSync);
                mainHandler.postDelayed(enforceEarSafeAndSync, 150L);
                mainHandler.postDelayed(enforceEarSafeAndSync, 650L);
                mainHandler.postDelayed(enforceEarSafeAndSync, 1400L);
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                if (!containsExternalAudioDevice(removedDevices)) return;
                mainHandler.removeCallbacks(enforceEarSafeAndSync);
                mainHandler.postDelayed(enforceEarSafeAndSync, 150L);
            }
        };

        final BroadcastReceiver volReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String act = intent.getAction();
                if (AudioManager.ACTION_HEADSET_PLUG.equals(act)) {
                    if (isInitialStickyBroadcast()) return;
                    mainHandler.removeCallbacks(enforceEarSafeAndSync);
                    mainHandler.postDelayed(enforceEarSafeAndSync, 150L);
                    mainHandler.postDelayed(enforceEarSafeAndSync, 650L);
                    mainHandler.postDelayed(enforceEarSafeAndSync, 1400L);
                    return;
                }

                if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(act)) {
                    int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                    if (state != BluetoothProfile.STATE_CONNECTED
                            && state != BluetoothProfile.STATE_DISCONNECTED) {
                        return;
                    }
                    mainHandler.removeCallbacks(enforceEarSafeAndSync);
                    mainHandler.postDelayed(enforceEarSafeAndSync, 150L);
                    mainHandler.postDelayed(enforceEarSafeAndSync, 650L);
                    mainHandler.postDelayed(enforceEarSafeAndSync, 1400L);
                    return;
                }

                if (ACTION_VOLUME_CHANGED.equals(act) || ACTION_STREAM_MUTE_CHANGED.equals(act)) {
                    int stream = intent.getIntExtra(EXTRA_STREAM_TYPE, -1);
                    if (stream != AudioManager.STREAM_MUSIC) {
                        return;
                    }

                    boolean inSafeWindow = SystemClock.uptimeMillis() <= holder.safeCapUntilMs;
                    boolean visible = (outerRow.getVisibility() == View.VISIBLE);
                    if (!inSafeWindow && (!visible || pillSlider.isDraggingOrSettling())) {
                        return;
                    }

                    int extraVal = ACTION_VOLUME_CHANGED.equals(act)
                            ? intent.getIntExtra(EXTRA_STREAM_VALUE, -1) : -1;
                    int resolvedVol = (extraVal >= 0 && !audioManager.isStreamMute(AudioManager.STREAM_MUSIC))
                            ? extraVal : getEffectiveMediaVolume(audioManager);

                    if (inSafeWindow) {
                        int routeNow = getAudioRouteMask(audioManager);
                        holder.lastRouteMask = routeNow;
                        if (routeNow != 0 && resolvedVol > holder.safeMaxVol) {
                            resolvedVol = holder.safeMaxVol;
                            holder.lastNonZeroVolume = holder.safeMaxVol;
                            pillSlider.markSettling(400L);
                            applyMediaVolume(audioManager, holder.safeMaxVol);
                            if (visible) {
                                pillSlider.animateToVolume(resolvedVol);
                                updateVolumeVisualsIfNeeded(res, holder, volumeIcon, muteButton, resolvedVol, routeNow);
                            } else {
                                holder.lastVisualStateMask = -1;
                            }
                            return;
                        }
                    }

                    if (!visible || pillSlider.isDraggingOrSettling()) {
                        return;
                    }

                    if (resolvedVol > 0) {
                        holder.lastNonZeroVolume = resolvedVol;
                    }
                    pillSlider.animateToVolume(resolvedVol);
                    updateVolumeVisualsIfNeeded(res, holder, volumeIcon, muteButton, resolvedVol, holder.lastRouteMask);
                }
            }
        };

        outerRow.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            private boolean registered = false;

            @Override
            public void onViewAttachedToWindow(View v) {
                if (!registered) {
                    try {
                        IntentFilter filter = new IntentFilter();
                        filter.addAction(ACTION_VOLUME_CHANGED);
                        filter.addAction(ACTION_STREAM_MUTE_CHANGED);
                        filter.addAction(AudioManager.ACTION_HEADSET_PLUG);
                        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
                        appContext.registerReceiver(volReceiver, filter);
                        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler);
                        registered = true;

                        int routeNow = getAudioRouteMask(audioManager);
                        holder.lastRouteMask = routeNow;
                        int latest = getEffectiveMediaVolume(audioManager);
                        if (latest > 0) {
                            holder.lastNonZeroVolume = latest;
                        }
                        pillSlider.setVolumeImmediate(latest);
                        holder.lastVisualStateMask = -1;
                        updateVolumeVisualsIfNeeded(res, holder, volumeIcon, muteButton, latest, routeNow);
                    } catch (Throwable t) {
                        logMsg("registerReceiver error: " + t);
                    }
                }
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                if (registered) {
                    try {
                        appContext.unregisterReceiver(volReceiver);
                        audioManager.unregisterAudioDeviceCallback(deviceCallback);
                        mainHandler.removeCallbacks(enforceEarSafeAndSync);
                        muteButton.animate().cancel();
                        registered = false;
                    } catch (Throwable ignored) {
                    }
                }
            }
        });

        FrameLayout.LayoutParams rowLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, origBrightH
        );
        rowLp.gravity = Gravity.TOP;
        rowLp.topMargin = origBrightTop + origBrightH + gapPx;

        qsBottom.addView(outerRow, rowLp);
        ensureBottomHeight(qsContainer);

        logMsg("v1.0.1 Injected! maxVol=" + maxVol + " safeMax=" + safeMaxVol + " initVol=" + initVol);
    }

    private void applyMediaVolume(AudioManager am, int targetVol) {
        try {
            if (targetVol > 0 && am.isStreamMute(AudioManager.STREAM_MUSIC)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            }
            am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0);
        } catch (Throwable t) {
            logMsg("applyMediaVolume error: " + t);
        }
    }

    private void ensureBottomHeight(ViewGroup qsContainer) {
        QsHolder holder = holders.get(qsContainer);
        if (holder == null || holder.extraHeightPx <= 0 || holder.origBottomHeightPx <= 0) return;
        View qsBottom = holder.bottomRef.get();
        if (qsBottom == null) return;

        ViewGroup.LayoutParams lp = qsBottom.getLayoutParams();
        int targetH = holder.origBottomHeightPx + holder.extraHeightPx;
        if (lp != null && lp.height != targetH) {
            lp.height = targetH;
            qsBottom.setLayoutParams(lp);
        }
    }

    private void ensureContainerMeasuredHeight(ViewGroup qsContainer) {
        QsHolder holder = holders.get(qsContainer);
        if (holder == null || holder.extraHeightPx <= 0) return;

        View bottom = holder.bottomRef.get();
        if (bottom == null) return;

        View footer = holder.footerRef != null ? holder.footerRef.get() : null;
        if (footer == null && idQsFooter != 0) {
            footer = qsContainer.findViewById(idQsFooter);
            if (footer != null) holder.footerRef = new WeakReference<View>(footer);
        }

        View panel = holder.panelRef != null ? holder.panelRef.get() : null;
        if (panel == null && idQsPanel != 0) {
            panel = qsContainer.findViewById(idQsPanel);
            if (panel != null) holder.panelRef = new WeakReference<View>(panel);
        }

        if (footer == null || panel == null) return;
        int panelH = panel.getMeasuredHeight();
        int footerH = footer.getMeasuredHeight();
        int bottomH = bottom.getMeasuredHeight();
        if (panelH <= 0 || bottomH <= 0) return;

        Resources res = qsContainer.getResources();
        int neededH = footerH + panelH + bottomH;
        int maxAllowedH = res.getDisplayMetrics().heightPixels - dp(res.getDisplayMetrics().density, 72);
        if (neededH > maxAllowedH) {
            neededH = maxAllowedH;
        }

        if (qsContainer.getMeasuredHeight() < neededH) {
            int w = qsContainer.getMeasuredWidth();
            View extraContainer = holder.extraContainerRef != null ? holder.extraContainerRef.get() : null;
            if (extraContainer == null && idExtraContainer != 0) {
                extraContainer = qsContainer.findViewById(idExtraContainer);
                if (extraContainer != null) {
                    holder.extraContainerRef = new WeakReference<View>(extraContainer);
                }
            }
            if (extraContainer != null) {
                extraContainer.measure(
                        View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(neededH, View.MeasureSpec.EXACTLY)
                );
            }
            try {
                XposedHelpers.callMethod(qsContainer, "setMeasuredDimension", w, neededH);
            } catch (Throwable t) {
                logMsg("setMeasuredDimension error: " + t);
            }
        }
    }

    private void updateVisibilitySmooth(ViewGroup qsContainer, float expansion) {
        QsHolder holder = holders.get(qsContainer);
        if (holder == null) return;
        View row = holder.outerRowRef.get();
        if (row == null) return;

        if (expansion <= 0.25f) {
            holder.fullyExpanded = false;
            if (row.getVisibility() != View.INVISIBLE) {
                row.setVisibility(View.INVISIBLE);
            }
            if (row.getAlpha() != 0f) {
                row.setAlpha(0f);
            }
        } else {
            boolean justOpened = (row.getVisibility() != View.VISIBLE);
            if (justOpened) {
                row.setVisibility(View.VISIBLE);
            }
            boolean reachedFull = (expansion >= 0.99f && !holder.fullyExpanded);
            if (expansion >= 0.99f) {
                holder.fullyExpanded = true;
            } else {
                holder.fullyExpanded = false;
            }
            if (justOpened || reachedFull) {
                syncFromAudioManager(qsContainer.getResources(), holder);
            }
            float alpha = Math.min(1f, Math.max(0f, (expansion - 0.25f) / 0.55f));
            if (Math.abs(row.getAlpha() - alpha) > 0.005f) {
                row.setAlpha(alpha);
            }
        }
    }

    private void syncFromAudioManager(Resources res, QsHolder holder) {
        VolumePillSlider pill = holder.pillRef.get();
        if (pill == null || pill.isDraggingOrSettling()) return;

        AudioManager am = holder.audioManager;
        int routeMask = getAudioRouteMask(am);
        holder.lastRouteMask = routeMask;

        int vol = getEffectiveMediaVolume(am);
        if (vol > 0) {
            holder.lastNonZeroVolume = vol;
        }
        if (pill.getCurrentVol() != vol) {
            pill.setVolumeImmediate(vol);
        }
        updateVolumeVisualsIfNeeded(res, holder, holder.iconRef.get(), holder.muteBtnRef.get(), vol, routeMask);
    }

    private int getEffectiveMediaVolume(AudioManager am) {
        if (am.isStreamMute(AudioManager.STREAM_MUSIC)) {
            return 0;
        }
        return am.getStreamVolume(AudioManager.STREAM_MUSIC);
    }

    private boolean containsExternalAudioDevice(AudioDeviceInfo[] devices) {
        if (devices == null) return false;
        for (AudioDeviceInfo dev : devices) {
            int type = dev.getType();
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    || type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private int getAudioRouteMask(AudioManager am) {
        int mask = 0;
        try {
            for (AudioDeviceInfo dev : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int type = dev.getType();
                if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    mask |= ROUTE_BT;
                } else if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                    mask |= ROUTE_WIRED;
                }
            }
            return mask;
        } catch (Throwable ignored) {
            if (am.isBluetoothA2dpOn()) mask |= ROUTE_BT;
            if (am.isWiredHeadsetOn()) mask |= ROUTE_WIRED;
            return mask;
        }
    }

    private Drawable resolveOutputDrawable(
            Resources res, QsHolder holder, boolean forMuteBtn,
            boolean muted, int routeMask, int tintColor) {
        if (muted) {
            Drawable d = loadTintedSysDrawable(res, resMuteIconId, tintColor);
            if (d != null) return d;
        }
        if ((routeMask & ROUTE_BT) != 0) {
            Drawable d = loadTintedSysDrawable(res, resBtIconId, tintColor);
            if (d != null) return d;
            BluetoothGlyphDrawable glyph = forMuteBtn ? holder.muteBtDrawable : holder.leftBtDrawable;
            glyph.setTintColor(tintColor);
            return glyph;
        }
        if ((routeMask & ROUTE_WIRED) != 0) {
            Drawable d = loadTintedSysDrawable(res, resWiredIconId, tintColor);
            if (d != null) return d;
            HeadsetGlyphDrawable glyph = forMuteBtn ? holder.muteHeadsetDrawable : holder.leftHeadsetDrawable;
            glyph.setTintColor(tintColor);
            return glyph;
        }
        Drawable d = loadTintedSysDrawable(res, resMediaIconId, tintColor);
        if (d != null) return d;
        HeadsetGlyphDrawable fallback = forMuteBtn ? holder.muteHeadsetDrawable : holder.leftHeadsetDrawable;
        fallback.setTintColor(tintColor);
        return fallback;
    }

    private Drawable loadTintedSysDrawable(Resources res, int resId, int tintColor) {
        if (resId == 0) return null;
        try {
            Drawable raw = res.getDrawable(resId, null);
            if (raw == null) return null;
            Drawable d = raw.mutate();
            d.setColorFilter(tintColor, PorterDuff.Mode.SRC_IN);
            return d;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void updateVolumeVisualsIfNeeded(
            Resources res, QsHolder holder,
            ImageView leftIcon, ImageButton muteBtn, int vol, int routeMask) {
        boolean muted = (vol <= 0);
        boolean iconOnDarkTrack = (vol / (float) Math.max(1, holder.maxVol)) < 0.10f;
        int stateMask = (muted ? 1 : 0)
                | (iconOnDarkTrack ? 2 : 0)
                | ((routeMask & ROUTE_BT) != 0 ? 4 : 0)
                | ((routeMask & ROUTE_WIRED) != 0 ? 8 : 0);

        if (stateMask == holder.lastVisualStateMask) {
            return;
        }
        holder.lastVisualStateMask = stateMask;

        if (leftIcon != null) {
            leftIcon.clearColorFilter();
            leftIcon.setImageDrawable(resolveOutputDrawable(
                    res, holder, false, muted, routeMask, iconOnDarkTrack ? LIGHT_TINT : DARK_TINT
            ));
        }

        if (muteBtn != null) {
            muteBtn.clearColorFilter();
            holder.muteBgDrawable.setColor(muted ? MUTED_BG_COLOR : Color.WHITE);
            muteBtn.setImageDrawable(resolveOutputDrawable(
                    res, holder, true, muted, routeMask, muted ? LIGHT_TINT : DARK_TINT
            ));
        }
    }

    private int dp(float density, int dpValue) {
        return Math.round(dpValue * density);
    }

    private static final class QsHolder {
        final WeakReference<View> bottomRef;
        WeakReference<View> footerRef;
        WeakReference<View> panelRef;
        WeakReference<View> extraContainerRef;
        final WeakReference<LinearLayout> outerRowRef;
        final WeakReference<VolumePillSlider> pillRef;
        final WeakReference<ImageView> iconRef;
        final WeakReference<ImageButton> muteBtnRef;
        final AudioManager audioManager;
        final GradientDrawable muteBgDrawable;
        final HeadsetGlyphDrawable leftHeadsetDrawable;
        final HeadsetGlyphDrawable muteHeadsetDrawable;
        final BluetoothGlyphDrawable leftBtDrawable;
        final BluetoothGlyphDrawable muteBtDrawable;

        final int origBottomHeightPx;
        final int extraHeightPx;
        final int maxVol;
        final int safeMaxVol;

        int lastNonZeroVolume = 5;
        int lastVisualStateMask = -1;
        int lastRouteMask;
        long safeCapUntilMs = 0L;
        boolean fullyExpanded = false;

        QsHolder(View bottom, View footer, View panel, View extraContainer,
                 LinearLayout outerRow, VolumePillSlider pill, ImageView icon, ImageButton muteBtn,
                 AudioManager am, GradientDrawable muteBg, int glyphSizePx,
                 int origBottomH, int extraH, int maxVol, int safeMaxVol, int initRoute) {
            this.bottomRef = new WeakReference<View>(bottom);
            this.footerRef = footer != null ? new WeakReference<View>(footer) : null;
            this.panelRef = panel != null ? new WeakReference<View>(panel) : null;
            this.extraContainerRef = extraContainer != null ? new WeakReference<View>(extraContainer) : null;
            this.outerRowRef = new WeakReference<LinearLayout>(outerRow);
            this.pillRef = new WeakReference<VolumePillSlider>(pill);
            this.iconRef = new WeakReference<ImageView>(icon);
            this.muteBtnRef = new WeakReference<ImageButton>(muteBtn);
            this.audioManager = am;
            this.muteBgDrawable = muteBg;
            this.leftHeadsetDrawable = new HeadsetGlyphDrawable(DARK_TINT, glyphSizePx);
            this.muteHeadsetDrawable = new HeadsetGlyphDrawable(DARK_TINT, glyphSizePx);
            this.leftBtDrawable = new BluetoothGlyphDrawable(DARK_TINT, glyphSizePx);
            this.muteBtDrawable = new BluetoothGlyphDrawable(DARK_TINT, glyphSizePx);
            this.origBottomHeightPx = origBottomH;
            this.extraHeightPx = extraH;
            this.maxVol = maxVol;
            this.safeMaxVol = safeMaxVol;
            this.lastRouteMask = initRoute;
        }
    }

    private static final class HeadsetGlyphDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arcPath = new Path();
        private final RectF arcBounds = new RectF();
        private final RectF leftCup = new RectF();
        private final RectF rightCup = new RectF();
        private final int intrinsicSizePx;

        HeadsetGlyphDrawable(int color, int sizePx) {
            paint.setColor(color);
            this.intrinsicSizePx = sizePx;
        }

        void setTintColor(int color) {
            if (paint.getColor() != color) {
                paint.setColor(color);
                invalidateSelf();
            }
        }

        @Override
        public int getIntrinsicWidth() {
            return intrinsicSizePx;
        }

        @Override
        public int getIntrinsicHeight() {
            return intrinsicSizePx;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            if (w <= 0 || h <= 0) return;

            float stroke = Math.max(1.5f, w * 0.12f);
            float pad = stroke * 0.85f;

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            paint.setStrokeCap(Paint.Cap.ROUND);
            arcBounds.set(b.left + pad, b.top + pad, b.right - pad, b.bottom - pad);
            arcPath.reset();
            arcPath.addArc(arcBounds, 180f, 180f);
            canvas.drawPath(arcPath, paint);

            paint.setStyle(Paint.Style.FILL);
            float cupW = w * 0.24f;
            float cupH = h * 0.38f;
            float cupTop = b.top + h * 0.48f;
            float cupR = cupW * 0.45f;
            leftCup.set(b.left + pad * 0.45f, cupTop, b.left + pad * 0.45f + cupW, cupTop + cupH);
            rightCup.set(b.right - pad * 0.45f - cupW, cupTop, b.right - pad * 0.45f, cupTop + cupH);
            canvas.drawRoundRect(leftCup, cupR, cupR, paint);
            canvas.drawRoundRect(rightCup, cupR, cupR, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static final class BluetoothGlyphDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path runePath = new Path();
        private final int intrinsicSizePx;

        BluetoothGlyphDrawable(int color, int sizePx) {
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            this.intrinsicSizePx = sizePx;
        }

        void setTintColor(int color) {
            if (paint.getColor() != color) {
                paint.setColor(color);
                invalidateSelf();
            }
        }

        @Override
        public int getIntrinsicWidth() {
            return intrinsicSizePx;
        }

        @Override
        public int getIntrinsicHeight() {
            return intrinsicSizePx;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            if (w <= 0 || h <= 0) return;

            paint.setStrokeWidth(Math.max(1.5f, w * 0.11f));
            float cx = b.left + w * 0.50f;
            float top = b.top + h * 0.14f;
            float bot = b.bottom - h * 0.14f;
            float leftX = b.left + w * 0.24f;
            float rightX = b.right - w * 0.24f;
            float upperY = b.top + h * 0.32f;
            float lowerY = b.bottom - h * 0.32f;

            runePath.reset();
            runePath.moveTo(leftX, upperY);
            runePath.lineTo(rightX, lowerY);
            runePath.lineTo(cx, bot);
            runePath.lineTo(cx, top);
            runePath.lineTo(rightX, upperY);
            runePath.lineTo(leftX, lowerY);
            canvas.drawPath(runePath, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static final class VolumePillSlider extends View {

        interface OnVolumeChangeListener {
            void onVolumeChanged(int vol, boolean isFinal);
        }

        private final Paint fallbackBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fallbackFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF pillRect = new RectF();
        private final Path clipPath = new Path();
        private final DecelerateInterpolator glideInterpolator = new DecelerateInterpolator();

        private Drawable progressDrawable;
        private ValueAnimator fillAnimator;
        private int padL, padT, padR, padB, maxDrawHeight;
        private int maxVol = 16;
        private int currentVol = 5;
        private float visualFraction = 0f;
        private boolean dragging = false;
        private long ignoreBroadcastUntilMs = 0L;
        private OnVolumeChangeListener listener;

        VolumePillSlider(Context context) {
            super(context);
            setClickable(true);
            setFocusable(true);
            fallbackBgPaint.setColor(0x26808080);
            fallbackFillPaint.setColor(Color.WHITE);
        }

        void setNativeStyle(Drawable pd, int pL, int pT, int pR, int pB, int maxH) {
            if (pd != null) {
                pd.setCallback(null);
            }
            this.progressDrawable = pd;
            this.padL = Math.max(0, pL);
            this.padT = Math.max(0, pT);
            this.padR = Math.max(0, pR);
            this.padB = Math.max(0, pB);
            this.maxDrawHeight = maxH;
            invalidate();
        }

        void setMaxVol(int max) {
            this.maxVol = Math.max(1, max);
        }

        int getCurrentVol() {
            return currentVol;
        }

        void setOnVolumeChangeListener(OnVolumeChangeListener l) {
            this.listener = l;
        }

        private void cancelFillAnimation() {
            if (fillAnimator != null) {
                fillAnimator.cancel();
                fillAnimator = null;
            }
        }

        void setVolumeImmediate(int vol) {
            cancelFillAnimation();
            int clamped = Math.max(0, Math.min(maxVol, vol));
            this.currentVol = clamped;
            this.visualFraction = clamped / (float) maxVol;
            invalidate();
        }

        void animateToVolume(int vol) {
            int clamped = Math.max(0, Math.min(maxVol, vol));
            float targetFrac = clamped / (float) maxVol;
            this.currentVol = clamped;

            if (!isAttachedToWindow() || Math.abs(targetFrac - visualFraction) < 0.005f) {
                setVolumeImmediate(clamped);
                return;
            }

            cancelFillAnimation();
            fillAnimator = ValueAnimator.ofFloat(visualFraction, targetFrac);
            fillAnimator.setDuration(140L);
            fillAnimator.setInterpolator(glideInterpolator);
            fillAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator animation) {
                    visualFraction = (Float) animation.getAnimatedValue();
                    invalidate();
                }
            });
            fillAnimator.start();
        }

        void markSettling(long durationMs) {
            this.ignoreBroadcastUntilMs = SystemClock.uptimeMillis() + durationMs;
        }

        boolean isDraggingOrSettling() {
            return dragging || SystemClock.uptimeMillis() < ignoreBroadcastUntilMs;
        }

        @Override
        protected void onDetachedFromWindow() {
            cancelFillAnimation();
            super.onDetachedFromWindow();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                cancelFillAnimation();
                dragging = true;
                lockParentTouch(true);
                handleTouchX(event.getX(), false);
                return true;
            } else if (action == MotionEvent.ACTION_MOVE) {
                dragging = true;
                lockParentTouch(true);
                handleTouchX(event.getX(), false);
                return true;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                handleTouchX(event.getX(), true);
                dragging = false;
                ignoreBroadcastUntilMs = SystemClock.uptimeMillis() + 300L;
                lockParentTouch(false);
                animateToVolume(currentVol);
                return true;
            }
            return super.onTouchEvent(event);
        }

        private void handleTouchX(float x, boolean isFinal) {
            int w = getWidth();
            if (w <= 0) return;

            int trackW = w - padL - padR;
            float left = padL;
            if (trackW <= 0) {
                left = 0f;
                trackW = w;
            }

            float frac = (x - left) / (float) trackW;
            if (frac < 0f) frac = 0f;
            else if (frac > 1f) frac = 1f;

            visualFraction = frac;
            int targetVol = Math.round(frac * maxVol);
            if (targetVol < 0) targetVol = 0;
            else if (targetVol > maxVol) targetVol = maxVol;

            boolean changed = (targetVol != currentVol);
            currentVol = targetVol;
            invalidate();

            if (listener != null && (changed || isFinal)) {
                listener.onVolumeChanged(targetVol, isFinal);
            }
        }

        private void lockParentTouch(boolean disallow) {
            ViewParent p = getParent();
            while (p != null) {
                p.requestDisallowInterceptTouchEvent(disallow);
                p = p.getParent();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            int availW = w - padL - padR;
            int availH = h - padT - padB;
            if (availW <= 0 || availH <= 0) return;

            int drawH = (maxDrawHeight > 0) ? Math.min(availH, maxDrawHeight) : availH;
            int top = padT + (availH - drawH) / 2;
            int bottom = top + drawH;

            if (progressDrawable != null) {
                progressDrawable.setBounds(padL, top, padL + availW, bottom);
                int level = Math.max(0, Math.min(10000, Math.round(visualFraction * 10000f)));
                if (progressDrawable instanceof LayerDrawable) {
                    Drawable prog = ((LayerDrawable) progressDrawable).findDrawableByLayerId(android.R.id.progress);
                    if (prog != null) {
                        prog.setLevel(level);
                    } else {
                        progressDrawable.setLevel(level);
                    }
                } else {
                    progressDrawable.setLevel(level);
                }
                progressDrawable.draw(canvas);
            } else {
                float radius = drawH / 2f;
                pillRect.set(padL, top, padL + availW, bottom);
                canvas.drawRoundRect(pillRect, radius, radius, fallbackBgPaint);

                clipPath.reset();
                clipPath.addRoundRect(pillRect, radius, radius, Path.Direction.CW);
                canvas.save();
                canvas.clipPath(clipPath);
                canvas.drawRect(padL, top, padL + (availW * visualFraction), bottom, fallbackFillPaint);
                canvas.restore();
            }
        }
    }
}

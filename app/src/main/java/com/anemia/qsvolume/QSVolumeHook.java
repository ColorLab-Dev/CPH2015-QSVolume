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
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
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
    private static final String VOLUME_PILL_TAG = "qsvolume_pill_v1";
    private static final String VOLUME_ICON_TAG = "qsvolume_icon_v1";
    private static final String VOLUME_MUTE_TAG = "qsvolume_mute_v1";

    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final String ACTION_STREAM_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION";
    private static final String EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE";
    private static final String EXTRA_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE";

    private int origBottomHeightPx = -1;
    private int origBrightnessTopPx = -1;
    private int origBrightnessHeightPx = -1;
    private int extraHeightPx = 0;
    private int lastNonZeroVolume = 5;
    private String lastVisualStateKey = null;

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

    private void injectVolumeRow(final ViewGroup qsContainer) {
        if (qsContainer == null || qsContainer.findViewWithTag(VOLUME_ROW_TAG) != null) {
            return;
        }

        final Context context = qsContainer.getContext();
        final Resources res = context.getResources();
        final float density = res.getDisplayMetrics().density;

        int qsBottomId = res.getIdentifier("qs_bottom", "id", SYSUI_PKG);
        int qsBrightnessId = res.getIdentifier("qs_brightness", "id", SYSUI_PKG);
        int sliderId = res.getIdentifier("slider", "id", SYSUI_PKG);

        View qsBottomView = qsBottomId != 0 ? qsContainer.findViewById(qsBottomId) : null;
        View qsBrightnessView = qsBrightnessId != 0 ? qsContainer.findViewById(qsBrightnessId) : null;
        if (!(qsBottomView instanceof FrameLayout) || qsBrightnessView == null) {
            logMsg("Missing qs_bottom or qs_brightness");
            return;
        }

        final FrameLayout qsBottom = (FrameLayout) qsBottomView;
        final AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            logMsg("AudioManager unavailable");
            return;
        }

        int defaultBottomH = dp(density, 61);
        int defaultBrightTop = dp(density, 21);
        int defaultBrightH = dp(density, 40);
        int gapPx = dp(density, 6);

        ViewGroup.LayoutParams bottomLp = qsBottom.getLayoutParams();
        if (origBottomHeightPx <= 0) {
            origBottomHeightPx = (bottomLp != null && bottomLp.height > 0) ? bottomLp.height : defaultBottomH;
        }

        ViewGroup.LayoutParams brightLp = qsBrightnessView.getLayoutParams();
        if (origBrightnessHeightPx <= 0) {
            origBrightnessHeightPx = (brightLp != null && brightLp.height > 0) ? brightLp.height : defaultBrightH;
        }
        if (origBrightnessTopPx < 0) {
            if (brightLp instanceof FrameLayout.LayoutParams && ((FrameLayout.LayoutParams) brightLp).topMargin > 0) {
                origBrightnessTopPx = ((FrameLayout.LayoutParams) brightLp).topMargin;
            } else {
                origBrightnessTopPx = defaultBrightTop;
            }
        }

        extraHeightPx = origBrightnessHeightPx + gapPx;

        if (brightLp instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) brightLp;
            flp.gravity = Gravity.TOP;
            flp.topMargin = origBrightnessTopPx;
            flp.height = origBrightnessHeightPx;
            qsBrightnessView.setLayoutParams(flp);
        }

        final LinearLayout outerRow = new LinearLayout(context);
        outerRow.setTag(VOLUME_ROW_TAG);
        outerRow.setOrientation(LinearLayout.HORIZONTAL);
        outerRow.setGravity(Gravity.CENTER_VERTICAL);

        final RelativeLayout innerRow = new RelativeLayout(context);
        LinearLayout.LayoutParams innerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, origBrightnessHeightPx
        );
        innerLp.setMarginStart(dp(density, 17));
        innerLp.setMarginEnd(dp(density, 17));
        outerRow.addView(innerRow, innerLp);

        final int muteBtnId = View.generateViewId();
        final ImageButton muteButton = new ImageButton(context);
        muteButton.setId(muteBtnId);
        muteButton.setTag(VOLUME_MUTE_TAG);
        muteButton.setScaleType(ImageView.ScaleType.FIT_CENTER);
        muteButton.setClickable(true);
        muteButton.setFocusable(true);
        muteButton.setLongClickable(true);
        muteButton.setContentDescription("Toggle media mute");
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

        RelativeLayout.LayoutParams muteLp = new RelativeLayout.LayoutParams(
                origBrightnessHeightPx, origBrightnessHeightPx
        );
        muteLp.addRule(RelativeLayout.ALIGN_PARENT_END);
        muteLp.addRule(RelativeLayout.CENTER_VERTICAL);
        muteLp.setMarginEnd(dp(density, 9));
        innerRow.addView(muteButton, muteLp);

        final VolumePillSlider pillSlider = new VolumePillSlider(context);
        pillSlider.setTag(VOLUME_PILL_TAG);
        pillSlider.setContentDescription("Media volume");

        View origSliderView = sliderId != 0 ? qsBrightnessView.findViewById(sliderId) : null;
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
        volumeIcon.setTag(VOLUME_ICON_TAG);
        volumeIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        volumeIcon.setClickable(false);
        volumeIcon.setFocusable(false);

        int iconSizePx = dp(density, 15);
        RelativeLayout.LayoutParams iconLp = new RelativeLayout.LayoutParams(iconSizePx, iconSizePx);
        iconLp.addRule(RelativeLayout.CENTER_VERTICAL);
        iconLp.setMarginStart(dp(density, 28));
        innerRow.addView(volumeIcon, iconLp);

        final int maxVol = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        final int initVol = getEffectiveMediaVolume(audioManager);
        if (initVol > 0) {
            lastNonZeroVolume = initVol;
        }

        pillSlider.setMaxVol(maxVol);
        pillSlider.setVolumeImmediate(initVol);
        lastVisualStateKey = null;
        updateVolumeVisualsIfNeeded(res, audioManager, density, volumeIcon, muteButton, initVol, maxVol);

        pillSlider.setOnVolumeChangeListener(new VolumePillSlider.OnVolumeChangeListener() {
            @Override
            public void onVolumeChanged(int vol, boolean isFinal) {
                if (vol > 0) {
                    lastNonZeroVolume = vol;
                }
                if (!isFinal) {
                    pillSlider.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                }
                applyMediaVolume(audioManager, vol);
                updateVolumeVisualsIfNeeded(res, audioManager, density, volumeIcon, muteButton, vol, maxVol);
            }
        });

        muteButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                int cur = getEffectiveMediaVolume(audioManager);
                int target;
                if (cur > 0) {
                    lastNonZeroVolume = cur;
                    target = 0;
                } else {
                    target = (lastNonZeroVolume > 0) ? lastNonZeroVolume : Math.max(1, maxVol / 2);
                }
                pillSlider.markSettling(320L);
                applyMediaVolume(audioManager, target);
                pillSlider.animateToVolume(target);
                updateVolumeVisualsIfNeeded(res, audioManager, density, volumeIcon, muteButton, target, maxVol);
            }
        });

        muteButton.setOnLongClickListener(new View.OnLongClickListener() {
            @SuppressWarnings("deprecation")
            @Override
            public boolean onLongClick(View v) {
                try {
                    context.sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
                    Intent intent = new Intent(Settings.ACTION_SOUND_SETTINGS);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(intent);
                    return true;
                } catch (Throwable t) {
                    logMsg("Sound settings launch failed: " + t);
                    return false;
                }
            }
        });

        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final BroadcastReceiver volReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (outerRow.getVisibility() != View.VISIBLE || pillSlider.isDraggingOrSettling()) {
                    return;
                }
                String act = intent.getAction();
                if (ACTION_VOLUME_CHANGED.equals(act) || ACTION_STREAM_MUTE_CHANGED.equals(act)) {
                    int stream = intent.getIntExtra(EXTRA_STREAM_TYPE, -1);
                    if (stream == AudioManager.STREAM_MUSIC) {
                        int extraVal = ACTION_VOLUME_CHANGED.equals(act)
                                ? intent.getIntExtra(EXTRA_STREAM_VALUE, -1) : -1;
                        final int newVol = (extraVal >= 0 && !audioManager.isStreamMute(AudioManager.STREAM_MUSIC))
                                ? extraVal : getEffectiveMediaVolume(audioManager);
                        if (newVol > 0) {
                            lastNonZeroVolume = newVol;
                        }
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!pillSlider.isDraggingOrSettling()) {
                                    pillSlider.animateToVolume(newVol);
                                    updateVolumeVisualsIfNeeded(res, audioManager, density, volumeIcon, muteButton, newVol, maxVol);
                                }
                            }
                        });
                    }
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
                        context.registerReceiver(volReceiver, filter);
                        registered = true;
                        int latest = getEffectiveMediaVolume(audioManager);
                        if (latest > 0) {
                            lastNonZeroVolume = latest;
                        }
                        pillSlider.setVolumeImmediate(latest);
                        updateVolumeVisualsIfNeeded(res, audioManager, density, volumeIcon, muteButton, latest, maxVol);
                    } catch (Throwable t) {
                        logMsg("registerReceiver error: " + t);
                    }
                }
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                if (registered) {
                    try {
                        context.unregisterReceiver(volReceiver);
                        registered = false;
                    } catch (Throwable ignored) {
                    }
                }
            }
        });

        FrameLayout.LayoutParams rowLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, origBrightnessHeightPx
        );
        rowLp.gravity = Gravity.TOP;
        rowLp.topMargin = origBrightnessTopPx + origBrightnessHeightPx + gapPx;

        qsBottom.addView(outerRow, rowLp);
        ensureBottomHeight(qsContainer);

        logMsg("v1.0.0 Injected! maxVol=" + maxVol + " initVol=" + initVol);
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
        if (qsContainer == null || extraHeightPx <= 0 || origBottomHeightPx <= 0) return;
        int qsBottomId = qsContainer.getResources().getIdentifier("qs_bottom", "id", SYSUI_PKG);
        View qsBottom = qsBottomId != 0 ? qsContainer.findViewById(qsBottomId) : null;
        if (qsBottom == null) return;

        ViewGroup.LayoutParams lp = qsBottom.getLayoutParams();
        int targetH = origBottomHeightPx + extraHeightPx;
        if (lp != null && lp.height != targetH) {
            lp.height = targetH;
            qsBottom.setLayoutParams(lp);
        }
    }

    private void ensureContainerMeasuredHeight(ViewGroup qsContainer) {
        if (qsContainer == null || extraHeightPx <= 0) return;
        if (qsContainer.findViewWithTag(VOLUME_ROW_TAG) == null) return;

        Resources res = qsContainer.getResources();
        int footerId = res.getIdentifier("qs_footer", "id", SYSUI_PKG);
        int panelId = res.getIdentifier("quick_settings_panel", "id", SYSUI_PKG);
        int bottomId = res.getIdentifier("qs_bottom", "id", SYSUI_PKG);
        int extraId = res.getIdentifier("extra_container", "id", SYSUI_PKG);

        View footer = footerId != 0 ? qsContainer.findViewById(footerId) : null;
        View panel = panelId != 0 ? qsContainer.findViewById(panelId) : null;
        View bottom = bottomId != 0 ? qsContainer.findViewById(bottomId) : null;
        View extraContainer = extraId != 0 ? qsContainer.findViewById(extraId) : null;

        if (footer == null || panel == null || bottom == null) return;
        int panelH = panel.getMeasuredHeight();
        int footerH = footer.getMeasuredHeight();
        int bottomH = bottom.getMeasuredHeight();
        if (panelH <= 0 || bottomH <= 0) return;

        int neededH = footerH + panelH + bottomH;
        int maxAllowedH = res.getDisplayMetrics().heightPixels - dp(res.getDisplayMetrics().density, 72);
        if (neededH > maxAllowedH) {
            neededH = maxAllowedH;
        }

        if (qsContainer.getMeasuredHeight() < neededH) {
            int w = qsContainer.getMeasuredWidth();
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
        if (qsContainer == null) return;
        View row = qsContainer.findViewWithTag(VOLUME_ROW_TAG);
        if (row == null) return;

        if (expansion <= 0.25f) {
            if (row.getVisibility() != View.INVISIBLE) {
                row.setVisibility(View.INVISIBLE);
            }
            row.setAlpha(0f);
        } else {
            boolean justOpened = (row.getVisibility() != View.VISIBLE);
            if (justOpened) {
                row.setVisibility(View.VISIBLE);
            }
            if (justOpened || expansion >= 0.99f) {
                syncFromAudioManager(qsContainer);
            }
            float alpha = Math.min(1f, Math.max(0f, (expansion - 0.25f) / 0.55f));
            row.setAlpha(alpha);
        }
    }

    private void syncFromAudioManager(ViewGroup qsContainer) {
        View pillView = qsContainer.findViewWithTag(VOLUME_PILL_TAG);
        if (!(pillView instanceof VolumePillSlider)) return;
        VolumePillSlider pill = (VolumePillSlider) pillView;
        if (pill.isDraggingOrSettling()) return;

        AudioManager am = (AudioManager) qsContainer.getContext().getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;

        int maxVol = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int vol = getEffectiveMediaVolume(am);
        if (vol > 0) {
            lastNonZeroVolume = vol;
        }
        if (pill.getCurrentVol() != vol) {
            pill.setVolumeImmediate(vol);
        }
        View icon = qsContainer.findViewWithTag(VOLUME_ICON_TAG);
        View mute = qsContainer.findViewWithTag(VOLUME_MUTE_TAG);
        updateVolumeVisualsIfNeeded(
                qsContainer.getResources(),
                am,
                qsContainer.getResources().getDisplayMetrics().density,
                (icon instanceof ImageView) ? (ImageView) icon : null,
                (mute instanceof ImageButton) ? (ImageButton) mute : null,
                vol,
                maxVol
        );
    }

    private int getEffectiveMediaVolume(AudioManager am) {
        if (am.isStreamMute(AudioManager.STREAM_MUSIC)) {
            return 0;
        }
        return am.getStreamVolume(AudioManager.STREAM_MUSIC);
    }

    @SuppressWarnings("deprecation")
    private int resolveOutputIcon(Resources res, AudioManager am, boolean muted) {
        if (muted) {
            int muteId = res.getIdentifier("ic_volume_media_mute", "drawable", SYSUI_PKG);
            return muteId != 0 ? muteId : android.R.drawable.ic_lock_silent_mode;
        }
        if (am.isBluetoothA2dpOn()) {
            int btId = res.getIdentifier("ic_volume_media_bt", "drawable", SYSUI_PKG);
            if (btId != 0) return btId;
        }
        if (am.isWiredHeadsetOn()) {
            int hsId = res.getIdentifier("ic_volume_media_headset", "drawable", SYSUI_PKG);
            if (hsId != 0) return hsId;
        }
        int onId = res.getIdentifier("ic_volume_media", "drawable", SYSUI_PKG);
        return onId != 0 ? onId : android.R.drawable.ic_lock_silent_mode_off;
    }

    @SuppressWarnings("deprecation")
    private void updateVolumeVisualsIfNeeded(
            Resources res, AudioManager am, float density,
            ImageView leftIcon, ImageButton muteBtn, int vol, int maxVol) {
        boolean muted = (vol <= 0);
        boolean iconOnDarkTrack = (vol / (float) Math.max(1, maxVol)) < 0.10f;
        boolean bt = am.isBluetoothA2dpOn();
        boolean hs = am.isWiredHeadsetOn();
        String key = muted + "|" + iconOnDarkTrack + "|" + bt + "|" + hs;
        if (key.equals(lastVisualStateKey)) {
            return;
        }
        lastVisualStateKey = key;

        int activeRes = resolveOutputIcon(res, am, muted);
        int darkTint = Color.parseColor("#444444");
        int lightTint = Color.parseColor("#E0FFFFFF");

        if (leftIcon != null) {
            leftIcon.setImageResource(activeRes);
            leftIcon.setColorFilter(iconOnDarkTrack ? lightTint : darkTint, PorterDuff.Mode.SRC_IN);
        }

        if (muteBtn != null) {
            GradientDrawable squircle = new GradientDrawable();
            squircle.setShape(GradientDrawable.RECTANGLE);
            squircle.setCornerRadius(dp(density, 12));
            if (muted) {
                squircle.setColor(Color.parseColor("#38808080"));
                muteBtn.setBackground(squircle);
                muteBtn.setImageResource(activeRes);
                muteBtn.setColorFilter(lightTint, PorterDuff.Mode.SRC_IN);
            } else {
                squircle.setColor(Color.WHITE);
                muteBtn.setBackground(squircle);
                muteBtn.setImageResource(activeRes);
                muteBtn.setColorFilter(darkTint, PorterDuff.Mode.SRC_IN);
            }
        }
    }

    private int dp(float density, int dpValue) {
        return Math.round(dpValue * density);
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
            fallbackBgPaint.setColor(Color.parseColor("#26808080"));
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

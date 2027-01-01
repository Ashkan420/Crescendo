package crescendo.player;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.FrameLayout;

import androidx.core.graphics.ColorUtils;

import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;

/**
 * The equalizer's Simple-mode sheet: the curve and the preamp slider, with the Limit state
 * pill top-left, a small On/Off pill top-center and a reset icon top-right.
 *
 * <p>Power is the master switch the engine also reads: off detaches the effect (instant
 * bypass) and the curve view greys out and stops taking touches; on hands the sheet back to
 * the reader and lets the engine attach to the next — or current — music session. The Limit
 * pill is the clipping guard that ships on (Phase E3b): it dims and stops taking taps while
 * the power is off or the device refused the limiter stage. Reset asks once, then zeroes
 * every band and the preamp, live and on disk.
 */
public class PlayerEqSheet extends BottomSheet {

    private final PlayerColors colors;
    private final Theme.ResourcesProvider resourcesProvider;
    private final PlayerEqCurveView curve;
    private final PowerButton powerButton;
    private final PowerButton limitPill;

    /** The open sheet, for the player-consistency diagnostics in PlayerHook. */
    private static PlayerEqSheet instance;

    /** Whether an equalizer sheet is alive, and whether its dialog is still showing. */
    static String state() {
        PlayerEqSheet sheet = instance;
        return sheet == null ? "null" : (sheet.isShowing() ? "showing" : "hidden");
    }

    @Override
    public void show() {
        super.show();
        instance = this;
        // The landscape look's fullscreen carries onto this dialog while it holds the focus
        // (the reader's 2026-11-01 yes); our window's focus-regain re-hides on dismiss.
        PlayerSheet.applyChildSheetStatusBar(getWindow());
    }

    @Override
    public void dismiss() {
        super.dismiss();
        if (instance == this) {
            instance = null;
        }
    }

    public PlayerEqSheet(Context context, PlayerColors colors, Theme.ResourcesProvider resourcesProvider) {
        super(context, false, resourcesProvider);
        this.colors = colors;
        this.resourcesProvider = resourcesProvider;
        occupyNavigationBar = true;
        drawNavigationBar = false;
        setApplyTopPadding(false);
        setApplyBottomPadding(false);

        FrameLayout root = new FrameLayout(context);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(colors.background);
        bg.setCornerRadii(new float[]{dp(28), dp(28), dp(28), dp(28), 0, 0, 0, 0});
        root.setBackground(bg);
        containerView = root;

        View handle = new View(context);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setCornerRadius(dp(2));
        handleBg.setColor(ColorUtils.setAlphaComponent(colors.textSecondary, 0x73));
        handle.setBackground(handleBg);
        root.addView(handle, LayoutHelper.createFrame(32, 4, Gravity.CENTER_HORIZONTAL | Gravity.TOP, 0, 14, 0, 0));

        // Header: the Limit state pill left (mirroring the reset's corner), the power pill
        // dead-center, reset right.
        FrameLayout header = new FrameLayout(context);
        powerButton = new PowerButton(context, colors);
        powerButton.setListener(this::applyPowerState);
        header.addView(powerButton, LayoutHelper.createFrame(-2, 32, Gravity.CENTER));

        // The karaoke Lite/Advanced state-pill shape: no dot, one label for both states, the
        // state reading from the background alone (Phase E3b). The guard against the summed
        // boost pushing a U-curve's peaks past full scale — Poweramp's Limit, shipping on.
        limitPill = new PowerButton(context, colors, PlayerConfig.isEqLimiter(),
                PlayerStrings.get("eq_limiter"), PlayerStrings.get("eq_limiter"), false);
        limitPill.setListener(this::applyLimiterState);
        header.addView(limitPill, LayoutHelper.createFrame(80, 32, Gravity.LEFT | Gravity.CENTER_VERTICAL));

        MorphButton resetButton = new MorphButton(context, PlayerIcon.stroke(PlayerIcon.RESET, 20));
        resetButton.setColors(0, colors.icon, 0, colors.icon);
        resetButton.setRadius(dp(20), false);
        resetButton.setContentDescription(PlayerStrings.get("eq_reset"));
        resetButton.setOnClickListener(v -> confirmReset());
        header.addView(resetButton, LayoutHelper.createFrame(40, 40, Gravity.RIGHT | Gravity.CENTER_VERTICAL));
        root.addView(header, LayoutHelper.createFrame(-1, 44, Gravity.TOP, 16, 26, 8, 0));

        curve = new PlayerEqCurveView(context, colors);
        curve.setGains(PlayerConfig.getEqGains());
        curve.setOnBandChangedListener(new PlayerEqCurveView.OnBandChangedListener() {
            @Override
            public void onBandChanged(int band, float gainDb) {
                // Live while dragging: the audio follows the finger through the engine.
                PlayerEqEngine.setBandGains(curve.getGains());
            }

            @Override
            public void onBandChangeEnded(int band) {
                PlayerEqEngine.saveGains(curve.getGains());
            }

            @Override
            public void onPreampChanged(float preampDb) {
                PlayerEqEngine.setPreamp(preampDb);
            }

            @Override
            public void onPreampChangeEnded(float preampDb) {
                PlayerEqEngine.savePreamp(preampDb);
            }
        });
        root.addView(curve, LayoutHelper.createFrame(-1, -1, Gravity.TOP, 10, 78, 10, 10));

        // The switch ships off: a fresh sheet opens with the curve greyed and inert.
        applyPowerState(PlayerConfig.isEqEnabled(), false);

        // A limiter the device already refused must not come back showing on: one honest
        // revert of the stored state — pill and pref together — and the greyed pill is the
        // whole story until the vendor changes its mind (Phase E3b).
        if (PlayerConfig.isEqLimiter() && PlayerEqEngine.isAlive() && !PlayerEqEngine.limiterAvailable()) {
            limitPill.setOn(false);
        }
    }

    /** One side of the power switch: the engine obeys, the curve follows visually. */
    private void applyPowerState(boolean on) {
        applyPowerState(on, true);
    }

    private void applyPowerState(boolean on, boolean animate) {
        PlayerEqEngine.setEnabled(on);
        curve.setEnabled(on);
        // A limiter with no engine behind it is nothing: power off — or a device that
        // refused the stage — dims the pill to the curve's 0.35 and stops its taps.
        boolean limiterLive = on && PlayerEqEngine.limiterAvailable();
        limitPill.setEnabled(limiterLive);
        if (animate) {
            curve.animate().alpha(on ? 1f : 0.35f).setDuration(180).start();
            limitPill.animate().alpha(limiterLive ? 1f : 0.35f).setDuration(180).start();
        } else {
            curve.setAlpha(on ? 1f : 0.35f);
            limitPill.setAlpha(limiterLive ? 1f : 0.35f);
        }
    }

    /**
     * The Limit pill's side of the switch: the pref always writes — the next attach bakes it
     * in when no effect is live — and a device that refuses the stage reverts the flip, pill
     * and pref together (the reverted setOn re-enters here with false, which is the write
     * that puts the pref back).
     */
    private void applyLimiterState(boolean on) {
        PlayerEqEngine.setLimiterEnabled(on);
        if (on && !PlayerEqEngine.limiterAvailable()) {
            limitPill.setOn(false);
        }
    }

    /** Zeroes what Simple mode shows — the ten bands and the preamp — live and on disk. */
    private void doReset() {
        float[] zeros = new float[PlayerEqEngine.BAND_HZ.length];
        curve.setGains(zeros);
        curve.setPreamp(0f);
        PlayerEqEngine.setBandGains(zeros);
        PlayerEqEngine.saveGains(zeros);
        PlayerEqEngine.setPreamp(0f);
        PlayerEqEngine.savePreamp(0f);
    }

    private void confirmReset() {
        try {
            new AlertDialog.Builder(getContext(), resourcesProvider)
                    .setTitle(PlayerStrings.get("eq_reset_title"))
                    .setMessage(PlayerStrings.get("eq_reset_message"))
                    .setPositiveButton(PlayerStrings.get("eq_reset"), (dialog, which) -> doReset())
                    .setNegativeButton(PlayerStrings.get("eq_cancel"), null)
                    .show();
        } catch (Throwable ignored) {
        }
    }

    // The On/Off pill is the shared PowerButton (PowerButton.java) — extracted when the
    // karaoke popup needed the same control; the Limit pill rides its 6-arg state-pill
    // shape (no dot), and the EQ wiring above is otherwise unchanged.
}

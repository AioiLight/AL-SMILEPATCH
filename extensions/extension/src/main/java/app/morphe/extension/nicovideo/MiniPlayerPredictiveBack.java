package app.morphe.extension.nicovideo;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Outline;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Predictive Back gesture preview for minimizing {@code VideoPlayerFragment}
 * into the in-app mini-player.
 *
 * <p>How Niconico's back navigation and mini-player work (verified in
 * {@code jp.nicovideo.android} 9.22.1 (488)):
 * <ul>
 *   <li>{@code MainProcessActivity} registers a single always-enabled
 *       {@code androidx.activity.OnBackPressedCallback} on its
 *       {@code OnBackPressedDispatcher}. That callback does not override
 *       {@code handleOnBackStarted}, {@code handleOnBackProgressed}, or
 *       {@code handleOnBackCancelled}, so on Android 14+ the dispatcher invokes
 *       the base {@code OnBackPressedCallback} methods directly.
 *   <li>When back is committed, the callback checks
 *       {@code fragment_tag_player_overlay} and then delegates to
 *       {@code VideoPlayerFragment}'s back handler, which closes any active
 *       in-player overlay/sheet (portrait fullscreen, info sub-panels, playlist
 *       bottom sheet, comment input panel) and otherwise minimizes the player
 *       via its mini-player transform controller ({@code ev4}).
 *   <li>The mini-player controller animates {@code video_player_background}
 *       ({@code scaleX}, {@code scaleY}, {@code translationX},
 *       {@code translationY}, {@code translationZ}) using
 *       {@code ViewCompat.animate(...)} from the view's current values, and
 *       fades the surrounding non-video views (info panel, comment bar, etc.)
 *       from their current {@code alpha} to {@code 0f}.
 * </ul>
 *
 * <p>This extension hooks those callbacks so that whenever a back gesture would
 * minimize the player, the player container smoothly shrinks and moves toward
 * the mini-player target while the info area fades to reveal the underlying
 * browsing screen. On commit, the app's own minimize animation seamlessly
 * continues from the finger's release position; on cancel (or if an overlay
 * unexpectedly consumes back instead of minimizing), everything animates back
 * to its original state.
 */
public final class MiniPlayerPredictiveBack {

    private static final String VIDEO_PLAYER_FRAGMENT_CLASS =
            "jp.nicovideo.android.ui.player.VideoPlayerFragment";
    private static final String PLAYER_AREA_VIEW_CLASS =
            "jp.nicovideo.android.ui.player.PlayerAreaView";
    private static final String MINI_PLAYER_DELETE_VIEW_CLASS =
            "jp.nicovideo.android.ui.player.MiniPlayerDeleteMessageView";
    private static final String PLAYLIST_SHEET_BEHAVIOR_CLASS =
            "jp.nicovideo.android.ui.player.playlist.PlaylistBottomSheetBehavior";
    private static final String PLAYER_OVERLAY_TAG =
            "fragment_tag_player_overlay";

    private static final float PREVIEW_TRAVEL_FRACTION = 0.65f;
    private static final float INFO_FADE_RATE = 1.35f;
    private static final float EDGE_NUDGE_DP = 10f;
    private static final float MAX_VERTICAL_FOLLOW_DP = 24f;
    private static final float VERTICAL_FOLLOW_DAMPING = 0.18f;
    private static final float MAX_CORNER_RADIUS_DP = 12f;
    private static final float MINI_PLAYER_MARGIN_DP = 8f;
    private static final float DEFAULT_BOTTOM_NAV_DP = 56f;
    private static final float TARGET_TRANSLATION_Z = 20f;
    private static final long CANCEL_ANIM_MS = 180L;
    private static final long REVERT_ANIM_MS = 140L;
    private static final long COMMIT_SETTLE_DELAY_MS = 320L;

    private static final Map<Object, WeakReference<Activity>> MAIN_CALLBACKS =
            new WeakHashMap<Object, WeakReference<Activity>>();

    private static WeakReference<Activity> sPendingMainActivity =
            new WeakReference<Activity>(null);
    private static WeakReference<Object> sLastPlayerFragment =
            new WeakReference<Object>(null);

    private static PreviewSession sActiveSession;
    private static int sSessionSeq;

    // Cached final mini-player geometry observed after an actual minimize,
    // keyed by orientation (portrait vs landscape) and screen dimensions.
    private static MiniTarget sPortraitTarget;
    private static MiniTarget sLandscapeTarget;

    // Cached BackEventCompat getters (resolved lazily via reflection).
    private static Method sGetProgressMethod;
    private static Method sGetTouchYMethod;
    private static Method sGetSwipeEdgeMethod;
    private static boolean sBackEventMethodsResolved;

    private MiniPlayerPredictiveBack() {
    }

    // ------------------------------------------------------------------
    // Entry points called from patched bytecode.
    // ------------------------------------------------------------------

    /** Called in MainProcessActivity.onCreate right before addCallback. */
    public static void prepareMainActivity(Activity activity) {
        if (activity != null) {
            sPendingMainActivity = new WeakReference<Activity>(activity);
        }
    }

    /** Called in MainProcessActivity.onCreate with the registered callback. */
    public static void registerMainBackCallback(Object callback) {
        if (callback == null) {
            return;
        }
        Activity activity = sPendingMainActivity.get();
        if (activity == null) {
            return;
        }
        synchronized (MAIN_CALLBACKS) {
            MAIN_CALLBACKS.put(callback, new WeakReference<Activity>(activity));
        }
    }

    /** Called in VideoPlayerFragment.onStart as a fallback fragment reference. */
    public static void onPlayerStart(Object fragment) {
        if (fragment != null) {
            sLastPlayerFragment = new WeakReference<Object>(fragment);
        }
    }

    /** Called at the head of OnBackPressedCallback.handleOnBackStarted. */
    public static void onBackStarted(Object callback, Object backEventCompat) {
        if (Build.VERSION.SDK_INT < 34 || !isMainThread()) {
            return;
        }
        try {
            Activity activity = getRegisteredActivity(callback);
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            if (sActiveSession != null) {
                cancelAndCleanupImmediately(sActiveSession);
                sActiveSession = null;
            }
            Object fragment = resolveActivePlayerFragment(activity);
            if (fragment == null) {
                return;
            }
            PreviewSession session = tryCreateSession(callback, activity, fragment, backEventCompat);
            if (session == null) {
                return;
            }
            sActiveSession = session;
            sSessionSeq++;
            if (backEventCompat != null) {
                applyProgress(session, backEventCompat);
            }
        } catch (Throwable ignored) {
            // Never disrupt host app back navigation.
        }
    }

    /** Called at the head of OnBackPressedCallback.handleOnBackProgressed. */
    public static void onBackProgressed(Object callback, Object backEventCompat) {
        if (Build.VERSION.SDK_INT < 34 || !isMainThread()) {
            return;
        }
        try {
            PreviewSession session = sActiveSession;
            if (session == null || session.committed || session.callbackRef.get() != callback) {
                return;
            }
            if (backEventCompat != null) {
                applyProgress(session, backEventCompat);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Called at the head of OnBackPressedCallback.handleOnBackCancelled. */
    public static void onBackCancelled(Object callback) {
        if (!isMainThread()) {
            return;
        }
        try {
            PreviewSession session = sActiveSession;
            if (session == null || session.committed || session.callbackRef.get() != callback) {
                return;
            }
            animateBackToOriginal(session, CANCEL_ANIM_MS);
        } catch (Throwable ignored) {
            forceClearSession();
        }
    }

    /** Called in OnBackPressedDispatcher.onBackPressed right before handleOnBackPressed. */
    public static void onBackCommittedBefore(Object callback) {
        if (!isMainThread()) {
            return;
        }
        try {
            PreviewSession session = sActiveSession;
            if (session != null && session.callbackRef.get() == callback) {
                session.committed = true;
                session.minimizeTriggered = false;
            }
        } catch (Throwable ignored) {
        }
    }

    /** Called at the head of VideoPlayerFragment's minimize method (E0). */
    public static void onMinimizeTriggered(Object fragment) {
        if (!isMainThread()) {
            return;
        }
        try {
            PreviewSession session = sActiveSession;
            if (session != null && session.fragmentRef.get() == fragment) {
                session.minimizeTriggered = true;
            }
        } catch (Throwable ignored) {
        }
    }

    /** Called in OnBackPressedDispatcher.onBackPressed right after handleOnBackPressed. */
    public static void onBackCommittedAfter(Object callback) {
        if (!isMainThread()) {
            return;
        }
        try {
            final PreviewSession session = sActiveSession;
            if (session == null || session.callbackRef.get() != callback) {
                return;
            }
            if (session.minimizeTriggered) {
                // Hand off smoothly: ev4's ViewPropertyAnimator continues from
                // the view's current scale/translation/alpha straight into the
                // settled mini-player. Detach our preview state and snapshot
                // the final settled position once the 250 ms animation finishes.
                sActiveSession = null;
                final int commitSeq = sSessionSeq;
                detachListenerOnly(session);
                final WeakReference<Activity> actRef = session.activityRef;
                final WeakReference<Object> fragRef = session.fragmentRef;
                final WeakReference<View> viewRef = new WeakReference<View>(session.playerBgView);
                final boolean installedOutline = session.installedOutline;
                final ViewOutlineProvider savedOutline = session.savedOutlineProvider;
                final boolean savedClipToOutline = session.savedClipToOutline;
                final boolean landscape = session.landscape;
                final int screenW = session.screenWidth;
                final int screenH = session.screenHeight;
                clearSessionStrongRefs(session);

                new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (sSessionSeq != commitSeq) {
                            return;
                        }
                        try {
                            View bg = viewRef.get();
                            if (bg != null && installedOutline) {
                                bg.setOutlineProvider(savedOutline);
                                bg.setClipToOutline(savedClipToOutline);
                            }
                            Object frag = fragRef.get();
                            Activity act = actRef.get();
                            if (bg != null && frag != null && act != null
                                    && !act.isFinishing() && !act.isDestroyed()
                                    && isMiniPlayer(frag, findMiniPlayerController(frag), bg)) {
                                float scale = bg.getScaleX();
                                if (scale > 0.1f && scale < 0.95f) {
                                    MiniTarget observed = new MiniTarget(
                                            scale, bg.getTranslationX(), bg.getTranslationY(),
                                            screenW, screenH);
                                    if (landscape) {
                                        sLandscapeTarget = observed;
                                    } else {
                                        sPortraitTarget = observed;
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }, COMMIT_SETTLE_DELAY_MS);
            } else {
                // An overlay or another handler consumed back instead of
                // minimizing: smoothly revert our preview so nothing stays
                // half-shrunk.
                animateBackToOriginal(session, REVERT_ANIM_MS);
            }
        } catch (Throwable ignored) {
            forceClearSession();
        }
    }

    // ------------------------------------------------------------------
    // Session creation & eligibility checks.
    // ------------------------------------------------------------------

    private static PreviewSession tryCreateSession(
            Object callback, Activity activity, Object fragment, Object backEventCompat) {
        if (hasPlayerOverlayFragment(activity)) {
            return null;
        }
        if (!isFragmentShowing(fragment)) {
            return null;
        }
        ControllerInfo controller = findMiniPlayerController(fragment);
        if (controller == null || controller.playerBgView == null) {
            return null;
        }
        View playerBgView = controller.playerBgView;
        if (!playerBgView.isAttachedToWindow() || !playerBgView.isShown()
                || playerBgView.getWidth() <= 0 || playerBgView.getHeight() <= 0) {
            return null;
        }
        if (isMiniPlayer(fragment, controller, playerBgView)) {
            return null;
        }
        Object mode = currentDisplayMode(fragment);
        if (isPortraitFullscreenMode(mode)) {
            return null;
        }
        if (hasBlockingInPlayerOverlay(fragment, mode)) {
            return null;
        }

        DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
        float density = metrics.density;
        Window window = activity.getWindow();
        View decorView = window != null ? window.getDecorView() : null;
        int screenW = decorView != null && decorView.getWidth() > 0
                ? decorView.getWidth() : metrics.widthPixels;
        int screenH = decorView != null && decorView.getHeight() > 0
                ? decorView.getHeight() : metrics.heightPixels;
        boolean landscape = activity.getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;

        MiniTarget target = computeTarget(
                activity, decorView, playerBgView, controller.configuredScale,
                landscape, screenW, screenH, density);

        PreviewSession session = new PreviewSession();
        session.callbackRef = new WeakReference<Object>(callback);
        session.activityRef = new WeakReference<Activity>(activity);
        session.fragmentRef = new WeakReference<Object>(fragment);
        session.playerBgView = playerBgView;
        session.landscape = landscape;
        session.screenWidth = screenW;
        session.screenHeight = screenH;
        session.density = density;

        session.savedScaleX = playerBgView.getScaleX();
        session.savedScaleY = playerBgView.getScaleY();
        session.savedTx = playerBgView.getTranslationX();
        session.savedTy = playerBgView.getTranslationY();
        session.savedTranslationZ = playerBgView.getTranslationZ();
        session.savedOutlineProvider = playerBgView.getOutlineProvider();
        session.savedClipToOutline = playerBgView.getClipToOutline();

        session.targetScale = target.scale;
        session.targetTx = target.tx;
        session.targetTy = target.ty;

        if (backEventCompat != null) {
            session.startTouchY = getBackTouchY(backEventCompat);
            session.swipeEdge = getBackSwipeEdge(backEventCompat);
        }

        if (controller.fadeViews != null) {
            for (int i = 0; i < controller.fadeViews.size(); i++) {
                View v = controller.fadeViews.get(i);
                if (v != null && v.getVisibility() == View.VISIBLE) {
                    session.fadeViews.add(v);
                    session.fadeSavedAlphas.add(Float.valueOf(v.getAlpha()));
                }
            }
        }

        // Add subtle rounded corners during the drag unless the view already
        // clips to a custom outline.
        if (!session.savedClipToOutline) {
            final PreviewSession sRef = session;
            playerBgView.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                            sRef.currentCornerRadiusPx);
                }
            });
            playerBgView.setClipToOutline(true);
            session.installedOutline = true;
        }

        final PreviewSession detachRef = session;
        session.detachListener = new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                if (sActiveSession == detachRef) {
                    cancelAndCleanupImmediately(detachRef);
                    sActiveSession = null;
                }
            }
        };
        playerBgView.addOnAttachStateChangeListener(session.detachListener);
        return session;
    }

    private static MiniTarget computeTarget(
            Activity activity, View decorView, View playerBgView,
            float configuredScale, boolean landscape,
            int screenW, int screenH, float density) {
        MiniTarget cached = landscape ? sLandscapeTarget : sPortraitTarget;
        if (cached != null && cached.screenW == screenW && cached.screenH == screenH) {
            return cached;
        }

        float scale = (configuredScale >= 0.15f && configuredScale <= 0.85f)
                ? configuredScale
                : (landscape ? 0.3f : 0.5f);

        int insetRight = 0;
        int insetBottom = 0;
        WindowInsets insets = playerBgView.getRootWindowInsets();
        if (insets == null && decorView != null) {
            insets = decorView.getRootWindowInsets();
        }
        if (insets != null) {
            int[] rb = extractRightBottomInsets(insets);
            insetRight = rb[0];
            insetBottom = rb[1];
        }

        int bottomNavHeight = resolveBottomNavHeight(activity, density);
        float margin = MINI_PLAYER_MARGIN_DP * density;

        float playerW = playerBgView.getWidth();
        float playerH = playerBgView.getHeight();
        float scaledW = playerW * scale;
        float scaledH = playerH * scale;

        // ev4 scales around the view's default center pivot, so shrinking by
        // `scale` shifts the visual top-left inward by (1 - scale) / 2 of size.
        float shrinkOffsetX = playerW * (1f - scale) * 0.5f;
        float shrinkOffsetY = playerH * (1f - scale) * 0.5f;

        float rightEdge = screenW - insetRight - margin;
        float bottomEdge = screenH - insetBottom - bottomNavHeight - margin;

        float tx = (rightEdge - scaledW - shrinkOffsetX) - playerBgView.getLeft();
        float ty = (bottomEdge - scaledH - shrinkOffsetY) - playerBgView.getTop();
        return new MiniTarget(scale, tx, ty, screenW, screenH);
    }

    private static int resolveBottomNavHeight(Activity activity, float density) {
        try {
            int id = activity.getResources().getIdentifier(
                    "main_bottom_navigation_view", "id", activity.getPackageName());
            if (id != 0) {
                View nav = activity.findViewById(id);
                if (nav != null && nav.getHeight() > 0) {
                    return nav.getHeight();
                }
            }
            int dimenId = activity.getResources().getIdentifier(
                    "bottom_navigation_view_height", "dimen", activity.getPackageName());
            if (dimenId != 0) {
                return activity.getResources().getDimensionPixelSize(dimenId);
            }
        } catch (Throwable ignored) {
        }
        return Math.round(DEFAULT_BOTTOM_NAV_DP * density);
    }

    @SuppressWarnings("deprecation")
    private static int[] extractRightBottomInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Class<?> typeClass = Class.forName("android.view.WindowInsets$Type");
                int systemBars = (Integer) typeClass.getMethod("systemBars").invoke(null);
                int cutout = (Integer) typeClass.getMethod("displayCutout").invoke(null);
                Object androidInsets = WindowInsets.class
                        .getMethod("getInsets", int.class)
                        .invoke(insets, Integer.valueOf(systemBars | cutout));
                if (androidInsets != null) {
                    int right = androidInsets.getClass().getField("right").getInt(androidInsets);
                    int bottom = androidInsets.getClass().getField("bottom").getInt(androidInsets);
                    return new int[] { right, bottom };
                }
            } catch (Throwable ignored) {
            }
        }
        return new int[] {
                insets.getSystemWindowInsetRight(),
                insets.getSystemWindowInsetBottom(),
        };
    }

    // ------------------------------------------------------------------
    // Progress update & cancel animations.
    // ------------------------------------------------------------------

    private static void applyProgress(PreviewSession session, Object backEventCompat) {
        View view = session.playerBgView;
        if (view == null || !view.isAttachedToWindow()) {
            return;
        }
        float raw = clamp(getBackProgress(backEventCompat), 0f, 1f);
        float eased = 1f - (1f - raw) * (1f - raw);
        float travel = eased * PREVIEW_TRAVEL_FRACTION;

        float scaleX = session.savedScaleX + (session.targetScale - session.savedScaleX) * travel;
        float scaleY = session.savedScaleY + (session.targetScale - session.savedScaleY) * travel;

        float touchY = getBackTouchY(backEventCompat);
        int edge = getBackSwipeEdge(backEventCompat);
        float maxFollow = MAX_VERTICAL_FOLLOW_DP * session.density;
        float verticalFollow = clamp(
                (touchY - session.startTouchY) * VERTICAL_FOLLOW_DAMPING,
                -maxFollow, maxFollow);
        float edgeNudge = (edge == 0 ? 1f : -1f) * EDGE_NUDGE_DP * session.density * eased;

        float tx = session.savedTx + (session.targetTx - session.savedTx) * travel + edgeNudge;
        float ty = session.savedTy + (session.targetTy - session.savedTy) * travel + verticalFollow;
        float tz = session.savedTranslationZ + TARGET_TRANSLATION_Z * eased;

        view.setScaleX(scaleX);
        view.setScaleY(scaleY);
        view.setTranslationX(tx);
        view.setTranslationY(ty);
        view.setTranslationZ(tz);

        if (session.installedOutline) {
            session.currentCornerRadiusPx = MAX_CORNER_RADIUS_DP * session.density * eased;
            view.invalidateOutline();
        }

        float fadeFactor = clamp(1f - eased * INFO_FADE_RATE, 0f, 1f);
        for (int i = 0; i < session.fadeViews.size(); i++) {
            View fv = session.fadeViews.get(i);
            float baseAlpha = session.fadeSavedAlphas.get(i).floatValue();
            fv.setAlpha(baseAlpha * fadeFactor);
        }
    }

    private static void animateBackToOriginal(final PreviewSession session, long durationMs) {
        final View view = session.playerBgView;
        if (view == null || !view.isAttachedToWindow()) {
            cancelAndCleanupImmediately(session);
            if (sActiveSession == session) {
                sActiveSession = null;
            }
            return;
        }

        if (session.cancelAnimator != null) {
            session.cancelAnimator.cancel();
            session.cancelAnimator = null;
        }

        final float fromScaleX = view.getScaleX();
        final float fromScaleY = view.getScaleY();
        final float fromTx = view.getTranslationX();
        final float fromTy = view.getTranslationY();
        final float fromTz = view.getTranslationZ();
        final float fromRadius = session.currentCornerRadiusPx;
        final float[] fromAlphas = new float[session.fadeViews.size()];
        for (int i = 0; i < fromAlphas.length; i++) {
            fromAlphas[i] = session.fadeViews.get(i).getAlpha();
        }

        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(durationMs);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator anim) {
                float f = ((Float) anim.getAnimatedValue()).floatValue();
                view.setScaleX(fromScaleX + (session.savedScaleX - fromScaleX) * f);
                view.setScaleY(fromScaleY + (session.savedScaleY - fromScaleY) * f);
                view.setTranslationX(fromTx + (session.savedTx - fromTx) * f);
                view.setTranslationY(fromTy + (session.savedTy - fromTy) * f);
                view.setTranslationZ(fromTz + (session.savedTranslationZ - fromTz) * f);
                if (session.installedOutline) {
                    session.currentCornerRadiusPx = fromRadius * (1f - f);
                    view.invalidateOutline();
                }
                for (int i = 0; i < session.fadeViews.size(); i++) {
                    float targetAlpha = session.fadeSavedAlphas.get(i).floatValue();
                    session.fadeViews.get(i).setAlpha(
                            fromAlphas[i] + (targetAlpha - fromAlphas[i]) * f);
                }
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            private boolean done = false;

            @Override
            public void onAnimationEnd(Animator animation) {
                finish();
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                finish();
            }

            private void finish() {
                if (done) {
                    return;
                }
                done = true;
                restoreImmediately(session);
                if (sActiveSession == session) {
                    sActiveSession = null;
                }
            }
        });
        session.cancelAnimator = animator;
        animator.start();
    }

    private static void cancelAndCleanupImmediately(PreviewSession session) {
        if (session.cancelAnimator != null) {
            session.cancelAnimator.removeAllListeners();
            session.cancelAnimator.removeAllUpdateListeners();
            session.cancelAnimator.cancel();
            session.cancelAnimator = null;
        }
        restoreImmediately(session);
    }

    private static void restoreImmediately(PreviewSession session) {
        View view = session.playerBgView;
        if (view != null) {
            if (session.detachListener != null) {
                view.removeOnAttachStateChangeListener(session.detachListener);
            }
            view.setScaleX(session.savedScaleX);
            view.setScaleY(session.savedScaleY);
            view.setTranslationX(session.savedTx);
            view.setTranslationY(session.savedTy);
            view.setTranslationZ(session.savedTranslationZ);
            if (session.installedOutline) {
                view.setOutlineProvider(session.savedOutlineProvider);
                view.setClipToOutline(session.savedClipToOutline);
            }
        }
        for (int i = 0; i < session.fadeViews.size(); i++) {
            session.fadeViews.get(i).setAlpha(session.fadeSavedAlphas.get(i).floatValue());
        }
        clearSessionStrongRefs(session);
    }

    private static void detachListenerOnly(PreviewSession session) {
        if (session.playerBgView != null && session.detachListener != null) {
            session.playerBgView.removeOnAttachStateChangeListener(session.detachListener);
        }
    }

    private static void clearSessionStrongRefs(PreviewSession session) {
        session.detachListener = null;
        session.cancelAnimator = null;
        session.playerBgView = null;
        session.savedOutlineProvider = null;
        session.fadeViews.clear();
        session.fadeSavedAlphas.clear();
    }

    private static void forceClearSession() {
        if (sActiveSession != null) {
            try {
                cancelAndCleanupImmediately(sActiveSession);
            } catch (Throwable ignored) {
            }
            sActiveSession = null;
        }
    }

    // ------------------------------------------------------------------
    // Structural reflection helpers (zero obfuscated class/field names).
    // ------------------------------------------------------------------

    private static Activity getRegisteredActivity(Object callback) {
        if (callback == null) {
            return null;
        }
        synchronized (MAIN_CALLBACKS) {
            WeakReference<Activity> ref = MAIN_CALLBACKS.get(callback);
            return ref != null ? ref.get() : null;
        }
    }

    /**
     * Finds the live VideoPlayerFragment owned by MainProcessActivity via its
     * player delegate field (efa.b), falling back to the last started fragment
     * attached to the same activity.
     */
    private static Object resolveActivePlayerFragment(Activity activity) {
        try {
            for (Field field : activity.getClass().getDeclaredFields()) {
                field.setAccessible(true);
                Object delegate = field.get(activity);
                if (delegate == null) {
                    continue;
                }
                Class<?> delegateClass = delegate.getClass();
                if (delegateClass.isPrimitive() || delegateClass.isArray()) {
                    continue;
                }
                String name = delegateClass.getName();
                if (name.startsWith("android.") || name.startsWith("androidx.")
                        || name.startsWith("java.") || name.startsWith("kotlin.")) {
                    continue;
                }
                for (Field inner : delegateClass.getDeclaredFields()) {
                    if (VIDEO_PLAYER_FRAGMENT_CLASS.equals(inner.getType().getName())) {
                        inner.setAccessible(true);
                        return inner.get(delegate);
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        Object fallback = sLastPlayerFragment.get();
        if (fallback != null) {
            try {
                Object fragAct = fallback.getClass().getMethod("getActivity").invoke(fallback);
                if (fragAct == activity) {
                    return fallback;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean hasPlayerOverlayFragment(Activity activity) {
        try {
            Object fm = activity.getClass().getMethod("getSupportFragmentManager").invoke(activity);
            if (fm == null) {
                return false;
            }
            Object overlay = fm.getClass()
                    .getMethod("findFragmentByTag", String.class)
                    .invoke(fm, PLAYER_OVERLAY_TAG);
            return overlay != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isFragmentShowing(Object fragment) {
        try {
            Class<?> cls = fragment.getClass();
            if (!Boolean.TRUE.equals(cls.getMethod("isAdded").invoke(fragment))) {
                return false;
            }
            if (Boolean.TRUE.equals(cls.getMethod("isDetached").invoke(fragment))) {
                return false;
            }
            if (Boolean.TRUE.equals(cls.getMethod("isRemoving").invoke(fragment))) {
                return false;
            }
            View root = (View) cls.getMethod("getView").invoke(fragment);
            return root != null && root.isAttachedToWindow() && root.isShown();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Structurally locates the mini-player transform controller (ev4) on
     * VideoPlayerFragment by matching its framework/un-obfuscated view fields:
     * PlayerAreaView, MiniPlayerDeleteMessageView, root View (video_player_background),
     * configured scale float, and ArrayList of fade-view holders.
     */
    private static ControllerInfo findMiniPlayerController(Object fragment) {
        try {
            for (Field field : fragment.getClass().getDeclaredFields()) {
                field.setAccessible(true);
                Object candidate = field.get(fragment);
                if (candidate == null) {
                    continue;
                }
                Class<?> cls = candidate.getClass();
                if (cls.isPrimitive() || cls.isArray()) {
                    continue;
                }
                String clsName = cls.getName();
                if (clsName.startsWith("android.") || clsName.startsWith("androidx.")
                        || clsName.startsWith("java.") || clsName.startsWith("kotlin.")) {
                    continue;
                }

                boolean hasPlayerArea = false;
                boolean hasDeleteMsg = false;
                View bgView = null;
                float scale = -1f;
                ArrayList<?> fadeEntries = null;

                for (Field f : cls.getDeclaredFields()) {
                    Class<?> ft = f.getType();
                    String ftName = ft.getName();
                    if (PLAYER_AREA_VIEW_CLASS.equals(ftName)) {
                        hasPlayerArea = true;
                    } else if (MINI_PLAYER_DELETE_VIEW_CLASS.equals(ftName)) {
                        hasDeleteMsg = true;
                    } else if (ft == View.class && bgView == null) {
                        f.setAccessible(true);
                        bgView = (View) f.get(candidate);
                    } else if (ft == float.class && scale < 0f) {
                        f.setAccessible(true);
                        scale = f.getFloat(candidate);
                    } else if (ft == ArrayList.class && fadeEntries == null) {
                        f.setAccessible(true);
                        fadeEntries = (ArrayList<?>) f.get(candidate);
                    }
                }

                if (hasPlayerArea && hasDeleteMsg && bgView != null) {
                    ControllerInfo info = new ControllerInfo();
                    info.controller = candidate;
                    info.playerBgView = bgView;
                    info.configuredScale = scale;
                    info.fadeViews = extractFadeViews(fadeEntries);
                    return info;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static List<View> extractFadeViews(ArrayList<?> entries) {
        List<View> views = new ArrayList<View>();
        if (entries == null) {
            return views;
        }
        for (int i = 0; i < entries.size(); i++) {
            Object entry = entries.get(i);
            if (entry == null) {
                continue;
            }
            if (entry instanceof View) {
                views.add((View) entry);
                continue;
            }
            try {
                for (Field f : entry.getClass().getDeclaredFields()) {
                    if (View.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        View v = (View) f.get(entry);
                        if (v != null) {
                            views.add(v);
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return views;
    }

    private static boolean isMiniPlayer(Object fragment, ControllerInfo controller, View playerBgView) {
        try {
            Method y = fragment.getClass().getMethod("Y");
            if (Boolean.TRUE.equals(y.invoke(fragment))) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        // Fallback: if the controller's background view is already scaled down
        // to mini-player size, treat it as mini-player.
        return playerBgView != null && playerBgView.getScaleX() < 0.95f;
    }

    private static Object currentDisplayMode(Object fragment) {
        try {
            return fragment.getClass().getMethod("I").invoke(fragment);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isPortraitFullscreenMode(Object mode) {
        if (mode == null) {
            return false;
        }
        if ("PORTRAIT_FULLSCREEN".equals(mode.toString())) {
            return true;
        }
        try {
            return mode == mode.getClass().getField("b").get(null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isFullscreenMode(Object mode) {
        if (mode == null) {
            return false;
        }
        String name = mode.toString();
        if ("PORTRAIT_FULLSCREEN".equals(name) || "LANDSCAPE_FULLSCREEN".equals(name)) {
            return true;
        }
        try {
            Method a = mode.getClass().getMethod("a");
            return Boolean.TRUE.equals(a.invoke(mode));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Checks the in-player overlay guards evaluated before minimize inside
     * VideoPlayerFragment's back handler (playlist bottom sheet, info sub-panels,
     * comment input sheet). Any unrecognized future overlay is still caught
     * cleanly by {@link #onBackCommittedAfter(Object)}.
     */
    private static boolean hasBlockingInPlayerOverlay(Object fragment, Object mode) {
        // 1. PlaylistBottomSheetBehavior (un-obfuscated class + Material getState()).
        if (isPlaylistBottomSheetOpen(fragment)) {
            return true;
        }
        // 2. Portrait info sub-panels (V(), Z()).
        if (!isFullscreenMode(mode)) {
            if (invokeBooleanOrFalse(fragment, "V") || invokeBooleanOrFalse(fragment, "Z")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Patched at build time to return the obfuscated int state field name on
     * {@code BottomSheetBehavior} (e.g. {@code "L"} in 9.22.1), derived from
     * {@code VideoPlayerFragment}'s back handler.
     */
    public static String getBottomSheetStateField() {
        return null;
    }

    private static boolean isPlaylistBottomSheetOpen(Object fragment) {
        try {
            for (Field field : fragment.getClass().getDeclaredFields()) {
                field.setAccessible(true);
                Object holder = field.get(fragment);
                if (holder == null) {
                    continue;
                }
                Class<?> hc = holder.getClass();
                if (hc.isPrimitive() || hc.isArray()) {
                    continue;
                }
                String hName = hc.getName();
                if (hName.startsWith("android.") || hName.startsWith("androidx.")
                        || hName.startsWith("java.") || hName.startsWith("kotlin.")) {
                    continue;
                }
                for (Field inner : hc.getDeclaredFields()) {
                    if (PLAYLIST_SHEET_BEHAVIOR_CLASS.equals(inner.getType().getName())) {
                        inner.setAccessible(true);
                        Object behavior = inner.get(holder);
                        if (behavior != null) {
                            int state = readBottomSheetState(behavior);
                            // STATE_SETTLING (2) or STATE_EXPANDED (3).
                            if (state == 3 || state == 2) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static int readBottomSheetState(Object behavior) {
        String stateField = getBottomSheetStateField();
        if (stateField != null) {
            Class<?> cls = behavior.getClass();
            while (cls != null && cls != Object.class) {
                try {
                    Field f = cls.getDeclaredField(stateField);
                    if (f.getType() == int.class) {
                        f.setAccessible(true);
                        return f.getInt(behavior);
                    }
                } catch (NoSuchFieldException ignored) {
                } catch (Throwable ignored) {
                    break;
                }
                cls = cls.getSuperclass();
            }
        }
        try {
            return ((Integer) behavior.getClass().getMethod("getState").invoke(behavior)).intValue();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean invokeBooleanOrFalse(Object target, String methodName) {
        try {
            Method m = target.getClass().getMethod(methodName);
            if (m.getReturnType() == boolean.class) {
                return Boolean.TRUE.equals(m.invoke(target));
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ------------------------------------------------------------------
    // BackEventCompat reflective accessors.
    // ------------------------------------------------------------------

    private static void ensureBackEventMethods(Object backEventCompat) {
        if (sBackEventMethodsResolved || backEventCompat == null) {
            return;
        }
        sBackEventMethodsResolved = true;
        try {
            Class<?> cls = backEventCompat.getClass();
            sGetProgressMethod = cls.getMethod("getProgress");
            sGetTouchYMethod = cls.getMethod("getTouchY");
            sGetSwipeEdgeMethod = cls.getMethod("getSwipeEdge");
        } catch (Throwable ignored) {
        }
    }

    private static float getBackProgress(Object backEventCompat) {
        ensureBackEventMethods(backEventCompat);
        try {
            if (sGetProgressMethod != null) {
                return ((Float) sGetProgressMethod.invoke(backEventCompat)).floatValue();
            }
        } catch (Throwable ignored) {
        }
        return 0f;
    }

    private static float getBackTouchY(Object backEventCompat) {
        ensureBackEventMethods(backEventCompat);
        try {
            if (sGetTouchYMethod != null) {
                return ((Float) sGetTouchYMethod.invoke(backEventCompat)).floatValue();
            }
        } catch (Throwable ignored) {
        }
        return 0f;
    }

    private static int getBackSwipeEdge(Object backEventCompat) {
        ensureBackEventMethods(backEventCompat);
        try {
            if (sGetSwipeEdgeMethod != null) {
                return ((Integer) sGetSwipeEdgeMethod.invoke(backEventCompat)).intValue();
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    private static float clamp(float value, float min, float max) {
        return value < min ? min : (value > max ? max : value);
    }

    // ------------------------------------------------------------------
    // Internal state holders.
    // ------------------------------------------------------------------

    private static final class ControllerInfo {
        Object controller;
        View playerBgView;
        float configuredScale;
        List<View> fadeViews;
    }

    private static final class MiniTarget {
        final float scale;
        final float tx;
        final float ty;
        final int screenW;
        final int screenH;

        MiniTarget(float scale, float tx, float ty, int screenW, int screenH) {
            this.scale = scale;
            this.tx = tx;
            this.ty = ty;
            this.screenW = screenW;
            this.screenH = screenH;
        }
    }

    private static final class PreviewSession {
        WeakReference<Object> callbackRef;
        WeakReference<Activity> activityRef;
        WeakReference<Object> fragmentRef;

        View playerBgView;
        final List<View> fadeViews = new ArrayList<View>();
        final List<Float> fadeSavedAlphas = new ArrayList<Float>();

        boolean landscape;
        int screenWidth;
        int screenHeight;
        float density;

        float savedScaleX;
        float savedScaleY;
        float savedTx;
        float savedTy;
        float savedTranslationZ;
        ViewOutlineProvider savedOutlineProvider;
        boolean savedClipToOutline;
        boolean installedOutline;
        float currentCornerRadiusPx;

        float targetScale;
        float targetTx;
        float targetTy;
        float startTouchY;
        int swipeEdge;

        boolean committed;
        boolean minimizeTriggered;
        ValueAnimator cancelAnimator;
        View.OnAttachStateChangeListener detachListener;
    }
}

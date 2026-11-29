package dev.nowlyrics;

import android.app.KeyguardManager;
import android.content.ContentResolver;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Layout;
import android.text.TextUtils;
import android.util.Log;
import android.view.DisplayCutout;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.view.animation.AnimationSet;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.TranslateAnimation;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

public final class StatusBarHook implements IXposedHookLoadPackage {
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String CLOCK = SYSTEM_UI + ".statusbar.policy.Clock";
    private static final String SAMSUNG_CLOCK = SYSTEM_UI + ".statusbar.policy.QSClockIndicatorView";
    private static final String SAMSUNG_CLOCK_SOUND = SYSTEM_UI + ".statusbar.policy.QSClockBellSound";
    private static final String STATUS_BAR = SYSTEM_UI + ".statusbar.phone.PhoneStatusBarView";
    private static final Uri LYRIC = Uri.parse(StatusLyricProvider.URI);
    private static final long SCROLL_DELAY_MS = 180;
    private static final long LINE_TRANSITION_MS = 150;
    private static final float SCROLL_DP_PER_SECOND = 36f;
    private final WeakHashMap<TextView, String> lyrics = new WeakHashMap<>();
    private final WeakHashMap<TextView, CharSequence> nativeSamsungText = new WeakHashMap<>();
    private final ExecutorService reader = Executors.newSingleThreadExecutor();

    @Override public void handleLoadPackage(LoadPackageParam param) {
        if (!SYSTEM_UI.equals(param.packageName)) return;
        try {
            if ("samsung".equalsIgnoreCase(Build.MANUFACTURER)) {
                hookSamsungStatusBar(param.classLoader);
                return;
            }
            Class<?> clockClass = Class.forName(CLOCK, false, param.classLoader);
            Method updateClock = findClockUpdate(clockClass);
            updateClock.setAccessible(true);
            XC_MethodHook keepLyric = new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam hook) {
                            TextView clock = (TextView) hook.thisObject;
                            String line = lyrics.get(clock);
                            if (line != null && !clock.getContext().getSystemService(
                                    KeyguardManager.class).isKeyguardLocked()) {
                                clock.setText(line);
                            }
                        }
                    };
            if (updateClock.getParameterCount() == 0) {
                XposedHelpers.findAndHookMethod(CLOCK, param.classLoader, "updateClock", keepLyric);
            } else {
                XposedHelpers.findAndHookMethod(CLOCK, param.classLoader, "updateClock",
                        boolean.class, keepLyric);
            }
            XposedHelpers.findAndHookMethod(STATUS_BAR, param.classLoader, "onFinishInflate",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam hook) {
                            View bar = (View) hook.thisObject;
                            if (findView(bar, "clock") instanceof TextView clock) {
                                bar.addOnAttachStateChangeListener(
                                        new LyricBinding(bar, clock, updateClock));
                                Log.i("NowLyrics", "Native status bar clock found");
                            }
                        }
                    });
        } catch (ClassNotFoundException otherLoader) {
            if ("samsung".equalsIgnoreCase(Build.MANUFACTURER)) {
                Log.w("NowLyrics", "One UI status bar classes unavailable", otherLoader);
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException error) {
            Log.w("NowLyrics", "Unable to initialize status bar lyrics", error);
        }
    }

    private void hookSamsungStatusBar(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> clockClass = Class.forName(SAMSUNG_CLOCK, false, loader);
        Class<?> soundClass = Class.forName(SAMSUNG_CLOCK_SOUND, false, loader);
        Class<?> barClass = Class.forName(STATUS_BAR, false, loader);
        clockClass.getDeclaredMethod("notifyTimeChanged", soundClass);
        barClass.getDeclaredMethod("onFinishInflate");
        XposedHelpers.findAndHookMethod(SAMSUNG_CLOCK, loader, "notifyTimeChanged", soundClass,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam hook) {
                        TextView clock = (TextView) hook.thisObject;
                        String line = lyrics.get(clock);
                        if (line == null) return;
                        if (!TextUtils.equals(clock.getText(), line)) {
                            nativeSamsungText.put(clock, TextUtils.stringOrSpannedString(clock.getText()));
                        }
                        CharSequence text = isLocked(clock) ? nativeSamsungText.get(clock) : line;
                        if (!TextUtils.equals(clock.getText(), text)) clock.setText(text);
                    }
                });
        XposedHelpers.findAndHookMethod(STATUS_BAR, loader, "onFinishInflate", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam hook) {
                View bar = (View) hook.thisObject;
                View candidate = findView(bar, "clock");
                if (!clockClass.isInstance(candidate)) {
                    ArrayList<TextView> clocks = new ArrayList<>();
                    findSamsungClocks(bar, clockClass, clocks);
                    candidate = clocks.size() == 1 ? clocks.get(0) : null;
                }
                if (candidate instanceof TextView clock) {
                    bar.addOnAttachStateChangeListener(new LyricBinding(bar, clock, null));
                    Log.i("NowLyrics", "One UI status bar clock found");
                } else {
                    Log.w("NowLyrics", "No unambiguous One UI clock in PhoneStatusBarView");
                }
            }
        });
    }

    private static void findSamsungClocks(View root, Class<?> clockClass, ArrayList<TextView> clocks) {
        if (root instanceof TextView clock && clockClass.isInstance(clock)) {
            clocks.add(clock);
        } else if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                findSamsungClocks(group.getChildAt(i), clockClass, clocks);
            }
        }
    }

    private static boolean isLocked(TextView clock) {
        KeyguardManager keyguard = clock.getContext().getSystemService(KeyguardManager.class);
        return keyguard == null || keyguard.isKeyguardLocked();
    }

    private static View findView(View bar, String name) {
        int id = bar.getResources().getIdentifier(name, "id", SYSTEM_UI);
        return id == 0 ? null : bar.findViewById(id);
    }

    private static Method findClockUpdate(Class<?> clockClass) throws NoSuchMethodException {
        try {
            return clockClass.getDeclaredMethod("updateClock", boolean.class);
        } catch (NoSuchMethodException olderClock) {
            return clockClass.getDeclaredMethod("updateClock");
        }
    }

    private final class LyricBinding implements View.OnAttachStateChangeListener {
        private final View bar;
        private final View startSide;
        private final View endSide;
        private final View cutoutSpace;
        private final View centerClock;
        private final TextView clock;
        private final ViewTreeObserver.OnGlobalLayoutListener layoutChanged = this::fitLyric;
        private final ViewTreeObserver.OnPreDrawListener drawScroll = this::drawScroll;
        private final Runnable startScroll;
        private LinearLayout.LayoutParams expandedEndParams;
        private int originalEndWidth;
        private float originalEndWeight;
        private boolean originalHorizontalScrolling;
        private long scrollStartsAt;
        private AnimationSet transition;
        private final Method updateClock;
        private final int originalMaxWidth;
        private final boolean widthInEms;
        private final TextUtils.TruncateAt originalEllipsize;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final ContentObserver observer = new ContentObserver(main) {
            @Override public void onChange(boolean selfChange) {
                refresh();
            }
        };
        private boolean listening;
        private int request;
        private String requestedLine = "";

        LyricBinding(View bar, TextView clock, Method updateClock) {
            this.bar = bar;
            this.clock = clock;
            startScroll = clock::invalidate;
            View start = findView(bar, "status_bar_start_side_container");
            View end = findView(bar, "status_bar_end_side_container");
            if (updateClock == null) {
                if (start == null) start = findView(bar, "status_bar_left_side");
                if (end == null) end = findView(bar, "status_bar_right_side");
            }
            startSide = start;
            endSide = end;
            cutoutSpace = findView(bar, "cutout_space_view");
            centerClock = findView(bar, "clock_center");
            this.updateClock = updateClock;
            widthInEms = clock.getMaxEms() >= 0;
            originalMaxWidth = widthInEms ? clock.getMaxEms() : clock.getMaxWidth();
            originalEllipsize = clock.getEllipsize();
        }

        @Override public void onViewAttachedToWindow(View view) {
            try {
                clock.getContext().getContentResolver().registerContentObserver(LYRIC, false, observer);
                listening = true;
                bar.getViewTreeObserver().addOnGlobalLayoutListener(layoutChanged);
                bar.getViewTreeObserver().addOnPreDrawListener(drawScroll);
                refresh();
            } catch (RuntimeException error) {
                Log.w("NowLyrics", "Unable to observe status bar lyrics", error);
            }
        }

        @Override public void onViewDetachedFromWindow(View view) {
            if (!listening) return;
            listening = false;
            request++;
            bar.getViewTreeObserver().removeOnGlobalLayoutListener(layoutChanged);
            bar.getViewTreeObserver().removeOnPreDrawListener(drawScroll);
            clock.getContext().getContentResolver().unregisterContentObserver(observer);
            requestedLine = "";
            show("");
        }

        private void refresh() {
            if (!listening) return;
            int reading = ++request;
            ContentResolver resolver = clock.getContext().getContentResolver();
            reader.execute(() -> {
                String text = "";
                try (Cursor row = resolver.query(LYRIC, null, null, null, null)) {
                    if (row != null && row.moveToFirst()) text = row.getString(0);
                } catch (RuntimeException error) {
                    Log.w("NowLyrics", "Unable to read status bar lyric", error);
                }
                String line = text;
                main.post(() -> {
                    if (listening && reading == request) {
                        requestedLine = line == null ? "" : line;
                        show(updateClock == null && isLocked(clock) ? "" : requestedLine);
                    }
                });
            });
        }

        private void fitLyric() {
            if (!lyrics.containsKey(clock)) return;
            try {
                if (updateClock == null) {
                    fitSamsungLyric();
                } else {
                    fitNativeLyric();
                }
            } catch (RuntimeException error) {
                Log.w("NowLyrics", "Unable to fit status bar lyric", error);
                restoreEndSide();
                restoreMaxWidth();
            }
        }

        /**
         * One UI has no reliable start/end containers, and the notification icon
         * area can take up the rest of the row. Limit the lyric by the camera
         * cutout and the opposite icon group instead of by sibling widths.
         */
        private void fitSamsungLyric() {
            // Expanding a side container is an AOSP layout trick. On One UI it can
            // squeeze the clock to nothing, so leave the native layout alone.
            restoreEndSide();
            if (!clock.isShown() || bar.getWidth() <= 0 || clock.getWidth() <= 0) return;

            int[] barLocation = new int[2];
            int[] clockLocation = new int[2];
            bar.getLocationOnScreen(barLocation);
            clock.getLocationOnScreen(clockLocation);
            int clockLeft = clockLocation[0] - barLocation[0];
            int clockTop = clockLocation[1] - barLocation[1];
            int clockRight = clockLeft + clock.getWidth();
            int clockBottom = clockTop + clock.getHeight();
            int clockCenter = clockLeft + clock.getWidth() / 2;
            boolean leftSide;
            if (startSide != null && isDescendant(clock, startSide)) leftSide = true;
            else if (endSide != null && isDescendant(clock, endSide)) leftSide = false;
            else leftSide = clockCenter < bar.getWidth() / 2;

            int gap = Math.round(6 * bar.getResources().getDisplayMetrics().density);
            int limit = Integer.MAX_VALUE;
            boolean found = false;

            if (Build.VERSION.SDK_INT >= 28) {
                WindowInsets insets = bar.getRootWindowInsets();
                DisplayCutout cutout = insets == null ? null : insets.getDisplayCutout();
                if (cutout != null) {
                    List<Rect> rects = cutout.getBoundingRects();
                    if (rects != null) {
                        for (Rect rect : rects) {
                            int left = rect.left - barLocation[0];
                            int right = rect.right - barLocation[0];
                            int top = rect.top - barLocation[1];
                            int bottom = rect.bottom - barLocation[1];
                            if (bottom <= clockTop || top >= clockBottom) continue;
                            if (leftSide && left >= clockLeft) {
                                limit = Math.min(limit, left - clockLeft - gap);
                                found = true;
                            } else if (!leftSide && right <= clockRight) {
                                limit = Math.min(limit, clockRight - right - gap);
                                found = true;
                            }
                        }
                    }
                }
            }

            View opposite = leftSide ? endSide : startSide;
            if (opposite != null && opposite.getWidth() > 0) {
                int[] oppositeLocation = new int[2];
                opposite.getLocationOnScreen(oppositeLocation);
                int oppositeLeft = oppositeLocation[0] - barLocation[0];
                int oppositeRight = oppositeLeft + opposite.getWidth();
                int edge = leftSide
                        ? oppositeLeft - clockLeft - gap
                        : clockRight - oppositeRight - gap;
                if (edge > 0) {
                    limit = Math.min(limit, edge);
                    found = true;
                }
            }

            if (!found) {
                int edge = leftSide ? bar.getWidth() - clockLeft - gap : clockRight - gap;
                if (edge > 0) {
                    limit = Math.min(limit, edge);
                    found = true;
                }
            }
            if (!found) return;

            CharSequence nativeText = nativeSamsungText.get(clock);
            CharSequence text = nativeText == null ? clock.getText() : nativeText;
            int floor = 0;
            if (text != null) {
                floor = (int) Math.ceil(clock.getPaint().measureText(text.toString()))
                        + clock.getCompoundPaddingLeft() + clock.getCompoundPaddingRight();
            }
            // A width at or below the clock's own text width clips the lyric to
            // a few characters. Keep the native width so it stays visible.
            if (limit <= floor) {
                restoreMaxWidth();
                return;
            }
            if (clock.getMaxWidth() != limit) {
                clock.setMaxWidth(limit);
                Log.i("NowLyrics", "One UI lyric width " + limit + "px (clock "
                        + clockLeft + ".." + clockRight + ", bar " + bar.getWidth()
                        + ", floor " + floor + ")");
            }
        }

        private void fitNativeLyric() {
            // With a corner cutout, the end side only needs enough width for its icons.
            boolean canExpand = startSide != null && endSide != null
                    && startSide.getParent() == endSide.getParent()
                    && cutoutSpace != null && cutoutSpace.getVisibility() == View.GONE
                    && (centerClock == null || !centerClock.isShown())
                    && clock.isShown();
            if (canExpand && expandedEndParams == null
                    && endSide.getLayoutParams() instanceof LinearLayout.LayoutParams params
                    && params.weight > 0) {
                expandedEndParams = params;
                originalEndWidth = params.width;
                originalEndWeight = params.weight;
                params.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                params.weight = 0;
                endSide.setLayoutParams(params);
            } else if (!canExpand) {
                restoreEndSide();
            }

            View boundary = startSide == null ? bar : startSide;
            int width = boundary.getWidth();
            View child = clock;
            while (child != boundary && child.getParent() instanceof ViewGroup parent) {
                width -= parent.getPaddingLeft() + parent.getPaddingRight();
                if (child.getLayoutParams() instanceof ViewGroup.MarginLayoutParams margins) {
                    width -= margins.leftMargin + margins.rightMargin;
                }
                if (parent instanceof LinearLayout row && row.getOrientation() == LinearLayout.HORIZONTAL) {
                    for (int i = 0; i < row.getChildCount(); i++) {
                        View sibling = row.getChildAt(i);
                        if (sibling == child || sibling.getVisibility() == View.GONE) continue;
                        width -= sibling.getMeasuredWidth();
                        if (sibling.getLayoutParams() instanceof ViewGroup.MarginLayoutParams margins) {
                            width -= margins.leftMargin + margins.rightMargin;
                        }
                    }
                }
                child = parent;
            }
            if (child == boundary && boundary.getWidth() > 0) {
                int available = Math.max(0, width);
                if (clock.getMaxWidth() != available) clock.setMaxWidth(available);
            }
        }

        private void restoreMaxWidth() {
            if (widthInEms) clock.setMaxEms(originalMaxWidth);
            else clock.setMaxWidth(originalMaxWidth);
        }

        private static boolean isDescendant(View child, View ancestor) {
            for (android.view.ViewParent parent = child.getParent();
                    parent instanceof View; parent = parent.getParent()) {
                if (parent == ancestor) return true;
            }
            return false;
        }

        private void restoreEndSide() {
            if (expandedEndParams == null) return;
            expandedEndParams.width = originalEndWidth;
            expandedEndParams.weight = originalEndWeight;
            if (endSide.getLayoutParams() == expandedEndParams) {
                endSide.setLayoutParams(expandedEndParams);
            }
            expandedEndParams = null;
        }

        private boolean drawScroll() {
            if (updateClock == null && !requestedLine.isEmpty()) {
                if (isLocked(clock)) {
                    if (lyrics.containsKey(clock)) {
                        show("");
                        return false;
                    }
                    return true;
                }
                if (!lyrics.containsKey(clock)) {
                    show(requestedLine);
                    return false;
                }
            }
            String line = lyrics.get(clock);
            Layout layout = clock.getLayout();
            int width = clock.getWidth() - clock.getCompoundPaddingLeft()
                    - clock.getCompoundPaddingRight();
            if (line == null || !TextUtils.equals(clock.getText(), line)
                    || !clock.isShown() || layout == null || width <= 0) return true;

            int left = (int) Math.floor(layout.getLineLeft(0));
            int right = (int) Math.ceil(layout.getLineRight(0));
            int overflow = Math.max(0, right - left - width);
            long elapsed = SystemClock.uptimeMillis() - scrollStartsAt;
            float speed = SCROLL_DP_PER_SECOND * clock.getResources().getDisplayMetrics().density;
            int distance = Math.min(overflow, Math.round(Math.max(0, elapsed) * speed / 1000));
            boolean rtl = layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT;
            clock.setScrollX(rtl ? Math.max(left, right - width) - distance : left + distance);
            if (elapsed >= 0 && distance < overflow) clock.postInvalidateOnAnimation();
            return true;
        }

        private void show(String line) {
            String previous = lyrics.get(clock);
            if (TextUtils.equals(previous, line) || (previous == null && line.isEmpty())) return;
            main.removeCallbacks(startScroll);
            if (line.isEmpty()) {
                lyrics.remove(clock);
                restoreEndSide();
                restoreMaxWidth();
                clock.setEllipsize(originalEllipsize);
                if (Build.VERSION.SDK_INT >= 29) {
                    clock.setHorizontallyScrolling(originalHorizontalScrolling);
                }
                clock.setScrollX(0);
                if (transition != null && clock.getAnimation() == transition) clock.clearAnimation();
            } else {
                if (updateClock == null && previous == null) {
                    nativeSamsungText.put(clock, TextUtils.stringOrSpannedString(clock.getText()));
                }
                lyrics.put(clock, line);
                scrollStartsAt = SystemClock.uptimeMillis() + SCROLL_DELAY_MS;
                main.postAtTime(startScroll, scrollStartsAt);
                clock.setScrollX(0);
                if (previous == null) {
                    if (Build.VERSION.SDK_INT >= 29) {
                        originalHorizontalScrolling = clock.isHorizontallyScrollable();
                        clock.setHorizontallyScrolling(true);
                    }
                    clock.setEllipsize(null);
                }
                fitLyric();
            }
            try {
                if (updateClock == null) {
                    clock.setText(line.isEmpty() ? nativeSamsungText.remove(clock) : line);
                } else if (updateClock.getParameterCount() == 0) updateClock.invoke(clock);
                else updateClock.invoke(clock, true);
            } catch (ReflectiveOperationException error) {
                Log.w("NowLyrics", "Unable to refresh status bar clock", error);
            }
            if (!line.isEmpty() && TextUtils.equals(clock.getText(), line)) {
                transition = new AnimationSet(true);
                transition.addAnimation(new TranslateAnimation(
                        Animation.ABSOLUTE, 0f, Animation.ABSOLUTE, 0f,
                        Animation.RELATIVE_TO_SELF, 0.55f, Animation.RELATIVE_TO_SELF, 0f));
                transition.addAnimation(new AlphaAnimation(0f, 1f));
                transition.setDuration(LINE_TRANSITION_MS);
                transition.setInterpolator(new DecelerateInterpolator());
                clock.startAnimation(transition);
            }
        }
    }
}

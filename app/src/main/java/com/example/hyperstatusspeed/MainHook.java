package com.example.hyperstatusspeed;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.res.Resources;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {
    private static final String TAG = "HyperStatusSpeed: ";
    private static final String TARGET_PKG = "com.android.systemui";
    private static final String SEP = "丨";
    private static final String SPEED_SLOT_SAMPLE = "999.9 K";
    private static final float CLOCK_RIGHT_PAD_DP = 1.5f;
    private static final float CLOCK_RIGHT_MARGIN_DP = 0.0f;

    private static final Pattern NUM_PATTERN = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*$");
    private static final Pattern COMBINED_PATTERN = Pattern.compile(
        "^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(KB|MB|GB|TB|B|K|M|G|T)(?:/s)?\\s*$",
        Pattern.CASE_INSENSITIVE
    );

    private static final Object LOCK = new Object();
    private static final WeakHashMap<TextView, SpeedPair> SPEED_PAIRS = new WeakHashMap<>();
    private static final WeakHashMap<TextView, Boolean> NUM_VIEWS = new WeakHashMap<>();
    private static final WeakHashMap<TextView, Boolean> UNIT_VIEWS = new WeakHashMap<>();
    private static final Set<View> SPEED_ROOTS =
        Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<TextView> CLOCK_VIEWS =
        Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<TextView> LOGGED_CLOCKS =
        Collections.newSetFromMap(new WeakHashMap<>());
    private static final WeakHashMap<TextView, String> CLOCK_BASE_TEXT = new WeakHashMap<>();
    private static final WeakHashMap<TextView, ClockOrigState> CLOCK_ORIG_STATE = new WeakHashMap<>();
    private static final ConcurrentHashMap<Integer, String> ENTRY_NAME_CACHE = new ConcurrentHashMap<>();

    private static final ThreadLocal<Boolean> INTERNAL_UPDATE =
        ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static volatile String latestSpeedText = "";
    private static volatile boolean speedHooked = false;

    private static final class SpeedPair {
        final View root;
        final TextView numView;
        final TextView unitView;
        String rawNum = "";
        String rawUnit = "";

        SpeedPair(View root, TextView numView, TextView unitView) {
            this.root = root;
            this.numView = numView;
            this.unitView = unitView;
        }
    }

    private static final class ClockOrigState {
        final int minWidth;
        final int padEnd;
        final int gravity;
        final int maxLines;
        final int maxWidth;
        final TextUtils.TruncateAt ellipsize;
        boolean hasMargin;
        int marginEnd;

        ClockOrigState(TextView tv) {
            this.minWidth = tv.getMinimumWidth();
            this.padEnd = tv.getPaddingEnd();
            this.gravity = tv.getGravity();
            this.maxLines = tv.getMaxLines();
            this.maxWidth = tv.getMaxWidth();
            this.ellipsize = tv.getEllipsize();
            ViewGroup.LayoutParams lp = tv.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                this.hasMargin = true;
                this.marginEnd = ((ViewGroup.MarginLayoutParams) lp).getMarginEnd();
            }
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + "loaded v1.4 proc=" + lpparam.processName);
        hookLayoutInflater();
        hookViewBehavior();
        hookClockClass(lpparam.classLoader);
    }

    private void hookClockClass(ClassLoader cl) {
        String[] clockClasses = new String[] {
            "com.android.systemui.statusbar.policy.Clock",
            "com.android.systemui.statusbar.views.MiuiClock"
        };
        for (final String clsName : clockClasses) {
            try {
                Class<?> cls = XposedHelpers.findClassIfExists(clsName, cl);
                if (cls == null) {
                    continue;
                }
                XposedBridge.hookAllMethods(
                    cls,
                    "onAttachedToWindow",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.thisObject instanceof TextView) {
                                tryRegisterClock((TextView) param.thisObject);
                            }
                        }
                    }
                );
            } catch (Throwable t) {
                XposedBridge.log(TAG + "hookClockClass " + clsName + " failed: " + t);
            }
        }
    }

    private void hookLayoutInflater() {
        try {
            XposedHelpers.findAndHookMethod(
                LayoutInflater.class,
                "inflate",
                int.class,
                ViewGroup.class,
                boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        LayoutInflater inflater = (LayoutInflater) param.thisObject;
                        int resId = (int) param.args[0];
                        String entry = cachedEntryName(inflater.getContext().getResources(), resId);
                        if (!"network_speed".equals(entry)) {
                            return;
                        }
                        param.setObjectExtra("isSpeedLayout", Boolean.TRUE);
                        ViewGroup root = (ViewGroup) param.args[1];
                        boolean attach = (boolean) param.args[2];
                        if (attach && root != null) {
                            param.setObjectExtra("beforeCount", root.getChildCount());
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!Boolean.TRUE.equals(param.getObjectExtra("isSpeedLayout"))) {
                            return;
                        }
                        Object resultObj = param.getResult();
                        if (!(resultObj instanceof View)) {
                            return;
                        }
                        ViewGroup root = (ViewGroup) param.args[1];
                        boolean attach = (boolean) param.args[2];
                        Integer beforeCount = (Integer) param.getObjectExtra("beforeCount");

                        List<View> targets = new ArrayList<>();
                        if (attach && root != null && beforeCount != null) {
                            for (int i = beforeCount; i < root.getChildCount(); i++) {
                                targets.add(root.getChildAt(i));
                            }
                        } else {
                            targets.add((View) resultObj);
                        }

                        for (View target : targets) {
                            configureSpeedTree(target);
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hookLayoutInflater failed: " + t);
        }
    }

    private void hookViewBehavior() {
        try {
            XposedHelpers.findAndHookMethod(
                View.class,
                "setVisibility",
                int.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(INTERNAL_UPDATE.get())) {
                            return;
                        }
                        int vis = (int) param.args[0];
                        if (vis == View.GONE) {
                            return;
                        }
                        synchronized (LOCK) {
                            if (SPEED_ROOTS.contains(param.thisObject) || UNIT_VIEWS.containsKey(param.thisObject)) {
                                param.args[0] = View.GONE;
                            }
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setVisibility failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                TextView.class,
                "setText",
                CharSequence.class,
                TextView.BufferType.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(INTERNAL_UPDATE.get())) {
                            return;
                        }
                        TextView tv = (TextView) param.thisObject;
                        String raw = param.args[0] instanceof CharSequence
                            ? param.args[0].toString()
                            : "";

                        SpeedPair pair;
                        boolean isNum;
                        boolean isUnit;
                        boolean isClock;
                        synchronized (LOCK) {
                            pair = SPEED_PAIRS.get(tv);
                            isNum = NUM_VIEWS.containsKey(tv);
                            isUnit = UNIT_VIEWS.containsKey(tv);
                            isClock = CLOCK_VIEWS.contains(tv);
                        }

                        if (pair != null && (isNum || isUnit)) {
                            if (isNum) {
                                updateRawFromNum(pair, raw);
                            } else {
                                pair.rawUnit = formatSpeedUnit(raw);
                            }
                            forceGone(pair.root);
                            String combined = buildCombined(pair);
                            if (!combined.isEmpty()) {
                                latestSpeedText = combined;
                                refreshAllClocks();
                            }
                            return;
                        }

                        if (!isClock && isClockCandidate(tv)) {
                            tryRegisterClock(tv);
                            synchronized (LOCK) {
                                isClock = CLOCK_VIEWS.contains(tv);
                            }
                        }

                        if (isClock) {
                            String base = stripSpeedSuffix(raw);
                            synchronized (LOCK) {
                                CLOCK_BASE_TEXT.put(tv, base);
                            }
                            if (shouldShowOnClock(tv)) {
                                applyClockSlotLayout(tv, base);
                                param.args[0] = buildClockText(base, latestSpeedText);
                            } else {
                                restoreClockSlotLayout(tv);
                                param.args[0] = base;
                            }
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setText failed: " + t);
        }
    }

    private static void configureSpeedTree(final View root) {
        List<TextView> textViews = new ArrayList<>();
        collectTextViews(root, textViews);
        if (textViews.isEmpty()) {
            return;
        }

        TextView numView = null;
        TextView unitView = null;
        for (TextView tv : textViews) {
            String idName = cachedEntryName(tv.getResources(), tv.getId());
            String lower = idName.toLowerCase(Locale.US);
            if (lower.contains("unit")) {
                unitView = tv;
            } else if (lower.contains("num") || lower.contains("speed")) {
                if (numView == null) {
                    numView = tv;
                }
            }
        }

        if (numView == null) {
            numView = textViews.get(0);
        }
        if (unitView == null && textViews.size() >= 2) {
            for (TextView tv : textViews) {
                if (tv != numView) {
                    unitView = tv;
                    break;
                }
            }
        }

        final SpeedPair pair = new SpeedPair(root, numView, unitView);
        CharSequence curNum = numView.getText();
        if (curNum != null && curNum.length() > 0) {
            updateRawFromNum(pair, curNum.toString());
        }
        if (unitView != null) {
            CharSequence curUnit = unitView.getText();
            if (curUnit != null && curUnit.length() > 0) {
                pair.rawUnit = formatSpeedUnit(curUnit.toString());
            }
        }

        synchronized (LOCK) {
            SPEED_ROOTS.add(root);
            SPEED_PAIRS.put(numView, pair);
            NUM_VIEWS.put(numView, Boolean.TRUE);
            if (unitView != null) {
                SPEED_PAIRS.put(unitView, pair);
                UNIT_VIEWS.put(unitView, Boolean.TRUE);
            }
        }

        speedHooked = true;
        forceGone(root);
        String combined = buildCombined(pair);
        if (!combined.isEmpty()) {
            latestSpeedText = combined;
            refreshAllClocks();
        }
        XposedBridge.log(TAG + "registered speed root=" + root.getClass().getSimpleName());
    }

    private static boolean isClockCandidate(TextView tv) {
        if (tv == null) {
            return false;
        }
        String entry = cachedEntryName(tv.getResources(), tv.getId());
        if (!"clock".equals(entry)) {
            return false;
        }
        String cls = tv.getClass().getName();
        return cls.contains("Clock");
    }

    private static void tryRegisterClock(TextView tv) {
        if (!isClockCandidate(tv)) {
            return;
        }
        synchronized (LOCK) {
            if (CLOCK_VIEWS.contains(tv)) {
                return;
            }
            CLOCK_VIEWS.add(tv);
            CLOCK_ORIG_STATE.put(tv, new ClockOrigState(tv));
            CharSequence cur = tv.getText();
            if (cur != null) {
                CLOCK_BASE_TEXT.put(tv, stripSpeedSuffix(cur.toString()));
            }
        }
        XposedBridge.log(TAG + "registered clock=" + tv.getClass().getName() + " id=" + cachedEntryName(tv.getResources(), tv.getId()));
    }

    private static boolean shouldShowOnClock(TextView tv) {
        if (!speedHooked || latestSpeedText == null || latestSpeedText.isEmpty()) {
            return false;
        }
        try {
            KeyguardManager km = (KeyguardManager) tv.getContext().getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) {
                return false;
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    private static void refreshAllClocks() {
        List<TextView> clocks;
        synchronized (LOCK) {
            clocks = new ArrayList<>(CLOCK_VIEWS);
        }
        for (TextView tv : clocks) {
            if (tv == null || !tv.isAttachedToWindow()) {
                continue;
            }
            tv.post(() -> updateSingleClock(tv));
        }
    }

    private static void updateSingleClock(TextView tv) {
        String base;
        synchronized (LOCK) {
            base = CLOCK_BASE_TEXT.get(tv);
        }
        if (base == null || base.isEmpty()) {
            CharSequence cur = tv.getText();
            base = cur != null ? stripSpeedSuffix(cur.toString()) : "";
            if (base.isEmpty()) {
                return;
            }
            synchronized (LOCK) {
                CLOCK_BASE_TEXT.put(tv, base);
            }
        }

        CharSequence target;
        if (shouldShowOnClock(tv)) {
            applyClockSlotLayout(tv, base);
            target = buildClockText(base, latestSpeedText);
        } else {
            restoreClockSlotLayout(tv);
            target = base;
        }

        Boolean prev = INTERNAL_UPDATE.get();
        INTERNAL_UPDATE.set(Boolean.TRUE);
        try {
            tv.setText(target);
        } finally {
            INTERNAL_UPDATE.set(prev);
        }
    }

    private static void applyClockSlotLayout(TextView tv, String base) {
        if (tv == null || base == null || base.isEmpty() || tv.getPaint() == null || tv.getResources() == null) {
            return;
        }
        ClockOrigState orig;
        synchronized (LOCK) {
            orig = CLOCK_ORIG_STATE.get(tv);
            if (orig == null) {
                orig = new ClockOrigState(tv);
                CLOCK_ORIG_STATE.put(tv, orig);
            }
        }

        ViewGroup.LayoutParams lp = tv.getLayoutParams();
        if (!orig.hasMargin && lp instanceof ViewGroup.MarginLayoutParams) {
            orig.hasMargin = true;
            orig.marginEnd = ((ViewGroup.MarginLayoutParams) lp).getMarginEnd();
        }

        int targetPadEnd = dpToPx(tv.getResources(), CLOCK_RIGHT_PAD_DP);
        int targetMarginEnd = dpToPx(tv.getResources(), CLOCK_RIGHT_MARGIN_DP);

        if (tv.getMaxLines() != 1) {
            tv.setMaxLines(1);
        }
        if (tv.getEllipsize() != null) {
            tv.setEllipsize(null);
        }
        if (tv.getMaxWidth() != Integer.MAX_VALUE) {
            tv.setMaxWidth(Integer.MAX_VALUE);
        }
        int targetGravity = Gravity.START | Gravity.CENTER_VERTICAL;
        if (tv.getGravity() != targetGravity) {
            tv.setGravity(targetGravity);
        }
        if (tv.getPaddingEnd() != targetPadEnd) {
            tv.setPaddingRelative(
                tv.getPaddingStart(),
                tv.getPaddingTop(),
                targetPadEnd,
                tv.getPaddingBottom()
            );
        }
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            if (mlp.getMarginEnd() != targetMarginEnd) {
                mlp.setMarginEnd(targetMarginEnd);
                tv.setLayoutParams(mlp);
            }
        }

        String sample = base + SEP + SPEED_SLOT_SAMPLE;
        float textWidth = tv.getPaint().measureText(sample);
        int targetMinWidth = (int) Math.ceil(textWidth) + tv.getPaddingStart() + targetPadEnd;
        if (tv.getMinimumWidth() != targetMinWidth) {
            tv.setMinWidth(targetMinWidth);
            tv.setMinimumWidth(targetMinWidth);
        }

        logClockMetricsOnce(tv, targetMinWidth);
    }

    private static void restoreClockSlotLayout(TextView tv) {
        if (tv == null) {
            return;
        }
        ClockOrigState orig;
        synchronized (LOCK) {
            orig = CLOCK_ORIG_STATE.get(tv);
        }
        if (orig == null) {
            return;
        }
        if (tv.getMinimumWidth() != orig.minWidth) {
            tv.setMinWidth(orig.minWidth);
            tv.setMinimumWidth(orig.minWidth);
        }
        if (tv.getPaddingEnd() != orig.padEnd) {
            tv.setPaddingRelative(
                tv.getPaddingStart(),
                tv.getPaddingTop(),
                orig.padEnd,
                tv.getPaddingBottom()
            );
        }
        if (tv.getGravity() != orig.gravity) {
            tv.setGravity(orig.gravity);
        }
        if (tv.getMaxLines() != orig.maxLines) {
            tv.setMaxLines(orig.maxLines);
        }
        if (tv.getMaxWidth() != orig.maxWidth) {
            tv.setMaxWidth(orig.maxWidth);
        }
        if (tv.getEllipsize() != orig.ellipsize) {
            tv.setEllipsize(orig.ellipsize);
        }
        ViewGroup.LayoutParams lp = tv.getLayoutParams();
        if (orig.hasMargin && lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            if (mlp.getMarginEnd() != orig.marginEnd) {
                mlp.setMarginEnd(orig.marginEnd);
                tv.setLayoutParams(mlp);
            }
        }
    }

    private static void logClockMetricsOnce(TextView tv, int minWidth) {
        ClockOrigState orig;
        synchronized (LOCK) {
            if (LOGGED_CLOCKS.contains(tv) || !tv.isAttachedToWindow()) {
                return;
            }
            LOGGED_CLOCKS.add(tv);
            orig = CLOCK_ORIG_STATE.get(tv);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("clockMetrics cls=").append(tv.getClass().getSimpleName());
        sb.append(" origPadEnd=").append(orig != null ? orig.padEnd : -1);
        sb.append(" origMarginEnd=").append(orig != null && orig.hasMargin ? orig.marginEnd : -1);
        sb.append(" minW=").append(minWidth);
        sb.append(" textSize=").append(tv.getTextSize());

        if (tv.getParent() instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) tv.getParent();
            sb.append(" parent=").append(parent.getClass().getSimpleName())
                .append("(").append(cachedEntryName(tv.getResources(), parent.getId())).append(")");
            int idx = parent.indexOfChild(tv);
            View sib = (idx >= 0 && idx + 1 < parent.getChildCount()) ? parent.getChildAt(idx + 1) : null;
            if (sib != null) {
                appendSiblingInfo(sb, "sib", sib, tv.getResources());
            } else if (parent.getParent() instanceof ViewGroup) {
                ViewGroup grand = (ViewGroup) parent.getParent();
                int pIdx = grand.indexOfChild(parent);
                View pSib = (pIdx >= 0 && pIdx + 1 < grand.getChildCount()) ? grand.getChildAt(pIdx + 1) : null;
                if (pSib != null) {
                    appendSiblingInfo(sb, "parentSib", pSib, tv.getResources());
                }
            }
        }
        XposedBridge.log(TAG + sb.toString());
    }

    private static void appendSiblingInfo(StringBuilder sb, String label, View v, Resources res) {
        int mStart = 0;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            mStart = ((ViewGroup.MarginLayoutParams) lp).getMarginStart();
        }
        sb.append(" ").append(label).append("=").append(v.getClass().getSimpleName())
            .append("(").append(cachedEntryName(res, v.getId())).append(")")
            .append(" padStart=").append(v.getPaddingStart())
            .append(" marginStart=").append(mStart)
            .append(" vis=").append(v.getVisibility());
    }

    private static String buildClockText(String base, String speed) {
        if (base == null || base.isEmpty() || speed == null || speed.isEmpty()) {
            return base != null ? base : "";
        }
        return base + SEP + speed;
    }

    private static String stripSpeedSuffix(String raw) {
        if (raw == null) {
            return "";
        }
        int idx = raw.indexOf(SEP);
        return idx >= 0 ? raw.substring(0, idx) : raw;
    }

    private static void collectTextViews(View view, List<TextView> out) {
        if (view instanceof TextView) {
            out.add((TextView) view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectTextViews(vg.getChildAt(i), out);
            }
        }
    }

    private static void forceGone(View v) {
        if (v == null || v.getVisibility() == View.GONE) {
            return;
        }
        Boolean prev = INTERNAL_UPDATE.get();
        INTERNAL_UPDATE.set(Boolean.TRUE);
        try {
            v.setVisibility(View.GONE);
        } finally {
            INTERNAL_UPDATE.set(prev);
        }
    }

    private static void updateRawFromNum(SpeedPair pair, String raw) {
        String cleaned = clean(raw);
        Matcher mComb = COMBINED_PATTERN.matcher(cleaned);
        if (mComb.matches()) {
            pair.rawNum = formatDecimal(mComb.group(1), cleaned);
            pair.rawUnit = mComb.group(2).toUpperCase(Locale.US).substring(0, 1);
            return;
        }
        Matcher mNum = NUM_PATTERN.matcher(cleaned);
        if (mNum.matches()) {
            pair.rawNum = formatDecimal(mNum.group(1), cleaned);
            return;
        }
        pair.rawNum = cleaned;
    }

    private static String buildCombined(SpeedPair pair) {
        if (pair.rawNum == null || pair.rawNum.isEmpty()) {
            return "";
        }
        if (pair.rawUnit == null || pair.rawUnit.isEmpty()) {
            return pair.rawNum;
        }
        return pair.rawNum + " " + pair.rawUnit;
    }

    private static String formatDecimal(String numText, String fallback) {
        try {
            double val = Double.parseDouble(numText);
            return String.format(Locale.US, "%.1f", val);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String formatSpeedUnit(String raw) {
        String trimmed = clean(raw).toUpperCase(Locale.US);
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.startsWith("KB") || "K/S".equals(trimmed) || "K".equals(trimmed)) {
            return "K";
        }
        if (trimmed.startsWith("MB") || "M/S".equals(trimmed) || "M".equals(trimmed)) {
            return "M";
        }
        if (trimmed.startsWith("GB") || "G/S".equals(trimmed) || "G".equals(trimmed)) {
            return "G";
        }
        if (trimmed.startsWith("TB") || "T/S".equals(trimmed) || "T".equals(trimmed)) {
            return "T";
        }
        if (trimmed.startsWith("B/") || "B".equals(trimmed)) {
            return "B";
        }
        return trimmed;
    }

    private static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        return raw
            .replaceAll("[\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]", "")
            .replace('\u00A0', ' ')
            .trim();
    }

    private static int dpToPx(Resources res, float dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, res.getDisplayMetrics()));
    }

    private static String cachedEntryName(Resources res, int id) {
        if (res == null || (id >>> 24) != 0x7f) {
            return "";
        }
        String cached = ENTRY_NAME_CACHE.get(id);
        if (cached != null) {
            return cached;
        }
        String name;
        try {
            name = res.getResourceEntryName(id);
        } catch (Throwable t) {
            name = "";
        }
        ENTRY_NAME_CACHE.put(id, name);
        return name;
    }
}

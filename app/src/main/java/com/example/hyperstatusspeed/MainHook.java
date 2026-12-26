package com.example.hyperstatusspeed;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.res.Resources;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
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
    private static final String SEP = " | ";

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
    private static final WeakHashMap<TextView, String> CLOCK_BASE_TEXT = new WeakHashMap<>();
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

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + "loaded v1.3 proc=" + lpparam.processName);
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
                                param.args[0] = buildClockText(base, latestSpeedText);
                            } else {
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

        CharSequence target = shouldShowOnClock(tv)
            ? buildClockText(base, latestSpeedText)
            : base;

        Boolean prev = INTERNAL_UPDATE.get();
        INTERNAL_UPDATE.set(Boolean.TRUE);
        try {
            tv.setText(target);
        } finally {
            INTERNAL_UPDATE.set(prev);
        }
    }

    private static CharSequence buildClockText(String base, String speed) {
        if (base == null || base.isEmpty() || speed == null || speed.isEmpty()) {
            return base != null ? base : "";
        }
        SpannableStringBuilder ssb = new SpannableStringBuilder();
        ssb.append(base);
        int sepStart = ssb.length();
        ssb.append(SEP);
        ssb.setSpan(new RelativeSizeSpan(0.82f), sepStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int speedStart = ssb.length();
        ssb.append(speed);
        ssb.setSpan(new RelativeSizeSpan(0.92f), speedStart, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return ssb;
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

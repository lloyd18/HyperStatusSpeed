package com.example.hyperstatusspeed;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
    private static final float SPEED_TEXT_SIZE_DP = 13.5f;
    private static final float RIGHT_GAP_DP = 4.0f;
    private static final int SPEED_FONT_WEIGHT = 400;

    private static final Pattern NUM_PATTERN = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*$");
    private static final Pattern COMBINED_PATTERN = Pattern.compile(
        "^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(KB|MB|GB|TB|B|K|M|G|T)(?:/s)?\\s*$",
        Pattern.CASE_INSENSITIVE
    );

    private static final Object LOCK = new Object();
    private static final WeakHashMap<TextView, SpeedPair> SPEED_PAIRS = new WeakHashMap<>();
    private static final WeakHashMap<TextView, Boolean> NUM_VIEWS = new WeakHashMap<>();
    private static final WeakHashMap<TextView, Boolean> UNIT_VIEWS = new WeakHashMap<>();
    private static final WeakHashMap<View, Boolean> LOGGED_ROOTS = new WeakHashMap<>();
    private static final ConcurrentHashMap<Integer, String> ENTRY_NAME_CACHE = new ConcurrentHashMap<>();

    private static final ThreadLocal<Boolean> INTERNAL_UPDATE =
        ThreadLocal.withInitial(() -> Boolean.FALSE);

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
        XposedBridge.log(TAG + "loaded v1.1 proc=" + lpparam.processName);
        hookResources();
        hookLayoutInflater();
        hookViewBehavior();
    }

    private void hookResources() {
        try {
            XposedHelpers.findAndHookMethod(
                Resources.class,
                "getString",
                int.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        int id = (int) param.args[0];
                        String entry = cachedEntryName((Resources) param.thisObject, id);
                        if (entry.isEmpty()) {
                            return;
                        }
                        switch (entry) {
                            case "kilobyte_per_second":
                                param.setResult("K");
                                break;
                            case "megabyte_per_second":
                                param.setResult("M");
                                break;
                            case "gigabyte_per_second":
                                param.setResult("G");
                                break;
                            case "byte_per_second":
                                param.setResult("B");
                                break;
                            default:
                                break;
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook getString failed: " + t);
        }

        String[] dimenMethods = new String[] {
            "getDimension",
            "getDimensionPixelSize",
            "getDimensionPixelOffset"
        };
        for (final String methodName : dimenMethods) {
            try {
                XposedHelpers.findAndHookMethod(
                    Resources.class,
                    methodName,
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            int id = (int) param.args[0];
                            Resources res = (Resources) param.thisObject;
                            String entry = cachedEntryName(res, id);
                            if ("status_bar_network_speed_size".equals(entry)
                                || "status_bar_network_speed_unit_size".equals(entry)) {
                                float px = dpToPxFloat(res, SPEED_TEXT_SIZE_DP);
                                if ("getDimension".equals(methodName)) {
                                    param.setResult(px);
                                } else {
                                    param.setResult(Math.round(px));
                                }
                            }
                        }
                    }
                );
            } catch (Throwable t) {
                XposedBridge.log(TAG + "hook " + methodName + " failed: " + t);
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
                        if (!(param.thisObject instanceof TextView)) {
                            return;
                        }
                        int vis = (int) param.args[0];
                        if (vis == View.GONE) {
                            return;
                        }
                        synchronized (LOCK) {
                            if (UNIT_VIEWS.containsKey(param.thisObject)) {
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
                        SpeedPair pair;
                        boolean isNum;
                        boolean isUnit;
                        synchronized (LOCK) {
                            pair = SPEED_PAIRS.get(tv);
                            isNum = NUM_VIEWS.containsKey(tv);
                            isUnit = UNIT_VIEWS.containsKey(tv);
                        }
                        if (pair == null || (!isNum && !isUnit)) {
                            return;
                        }

                        String raw = param.args[0] instanceof CharSequence
                            ? param.args[0].toString()
                            : "";
                        if (isNum) {
                            updateRawFromNum(pair, raw);
                            String combined = buildCombined(pair);
                            param.args[0] = combined;
                            ensureStyleIfDrifted(tv);
                            if (pair.unitView != null) {
                                forceGone(pair.unitView);
                            }
                        } else {
                            pair.rawUnit = formatSpeedUnit(raw);
                            param.args[0] = "";
                            forceGone(tv);
                            syncNumText(pair);
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setText failed: " + t);
        }

        XC_MethodHook typefaceHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(INTERNAL_UPDATE.get())) {
                    return;
                }
                if (!isNumView(param.thisObject)) {
                    return;
                }
                Typeface tf = (Typeface) param.args[0];
                param.args[0] = buildNormalTypeface(tf);
                if (param.args.length >= 2) {
                    param.args[1] = Typeface.NORMAL;
                }
            }
        };
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setTypeface", Typeface.class, typefaceHook);
            XposedHelpers.findAndHookMethod(TextView.class, "setTypeface", Typeface.class, int.class, typefaceHook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setTypeface failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                TextView.class,
                "setTextSize",
                int.class,
                float.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(INTERNAL_UPDATE.get())) {
                            return;
                        }
                        if (isNumView(param.thisObject)) {
                            param.args[0] = TypedValue.COMPLEX_UNIT_DIP;
                            param.args[1] = SPEED_TEXT_SIZE_DP;
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setTextSize failed: " + t);
        }

        XC_MethodHook textAppearanceHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(INTERNAL_UPDATE.get())) {
                    return;
                }
                if (isNumView(param.thisObject)) {
                    applyNumStyle((TextView) param.thisObject);
                }
            }
        };
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setTextAppearance", int.class, textAppearanceHook);
            XposedHelpers.findAndHookMethod(TextView.class, "setTextAppearance", Context.class, int.class, textAppearanceHook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setTextAppearance failed: " + t);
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
            SPEED_PAIRS.put(numView, pair);
            NUM_VIEWS.put(numView, Boolean.TRUE);
            if (unitView != null) {
                SPEED_PAIRS.put(unitView, pair);
                UNIT_VIEWS.put(unitView, Boolean.TRUE);
            }
        }

        normalizeLayout(root, numView, unitView);
        applyNumStyle(numView);
        if (unitView != null) {
            forceGone(unitView);
            clearText(unitView);
        }
        syncNumText(pair);

        final TextView finalNum = numView;
        final TextView finalUnit = unitView;
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                normalizeLayout(v, finalNum, finalUnit);
                applyNumStyle(finalNum);
                if (finalUnit != null) {
                    forceGone(finalUnit);
                }
                logStructureOnce(v, finalNum, finalUnit);
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
            }
        });

        logStructureOnce(root, numView, unitView);
    }

    private static void logStructureOnce(View root, TextView numView, TextView unitView) {
        synchronized (LOCK) {
            if (LOGGED_ROOTS.containsKey(root)) {
                return;
            }
            if (root.getParent() == null) {
                return;
            }
            LOGGED_ROOTS.put(root, Boolean.TRUE);
        }
        ViewGroup.LayoutParams rlp = root.getLayoutParams();
        ViewGroup.LayoutParams nlp = numView.getLayoutParams();
        String info = "attached root=" + root.getClass().getName()
            + " rootParent=" + root.getParent().getClass().getName()
            + " rootLP=" + (rlp != null ? rlp.getClass().getSimpleName() + "(" + rlp.width + "x" + rlp.height + ")" : "null")
            + " numParent=" + (numView.getParent() != null ? numView.getParent().getClass().getName() : "null")
            + " numId=" + cachedEntryName(numView.getResources(), numView.getId())
            + " numLP=" + (nlp != null ? nlp.getClass().getSimpleName() + "(" + nlp.width + "x" + nlp.height + ")" : "null")
            + " unitId=" + (unitView != null ? cachedEntryName(unitView.getResources(), unitView.getId()) : "none")
            + " textSizePx=" + numView.getTextSize();
        XposedBridge.log(TAG + info);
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

    private static void normalizeLayout(View root, TextView numView, TextView unitView) {
        Boolean prev = INTERNAL_UPDATE.get();
        INTERNAL_UPDATE.set(Boolean.TRUE);
        try {
            View cur = numView;
            while (cur != null) {
                if (cur instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) cur;
                    vg.setClipChildren(false);
                    vg.setClipToPadding(false);
                    if (vg instanceof LinearLayout) {
                        LinearLayout ll = (LinearLayout) vg;
                        ll.setOrientation(LinearLayout.HORIZONTAL);
                        ll.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
                        ll.setBaselineAligned(false);
                    }
                }
                if (cur == root) {
                    break;
                }
                cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
            }

            ViewGroup.LayoutParams rlp = root.getLayoutParams();
            if (rlp != null) {
                int minW = dpToPx(root.getResources(), 56.0f);
                if (rlp.width > 0 && rlp.width < minW) {
                    rlp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                    root.setLayoutParams(rlp);
                }
            }

            ViewGroup.LayoutParams lp = numView.getLayoutParams();
            if (lp != null) {
                lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    ((ViewGroup.MarginLayoutParams) lp).setMargins(0, 0, 0, 0);
                }
                if (lp instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                    llp.gravity = Gravity.CENTER_VERTICAL | Gravity.END;
                    llp.weight = 0.0f;
                } else if (lp instanceof FrameLayout.LayoutParams) {
                    ((FrameLayout.LayoutParams) lp).gravity = Gravity.CENTER_VERTICAL | Gravity.END;
                } else if (lp instanceof RelativeLayout.LayoutParams) {
                    RelativeLayout.LayoutParams rllp = (RelativeLayout.LayoutParams) lp;
                    rllp.removeRule(RelativeLayout.ABOVE);
                    rllp.removeRule(RelativeLayout.BELOW);
                    rllp.removeRule(RelativeLayout.ALIGN_TOP);
                    rllp.removeRule(RelativeLayout.ALIGN_BOTTOM);
                    rllp.removeRule(RelativeLayout.ALIGN_PARENT_TOP);
                    rllp.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
                    rllp.removeRule(RelativeLayout.ALIGN_BASELINE);
                    rllp.addRule(RelativeLayout.CENTER_VERTICAL);
                    rllp.addRule(RelativeLayout.ALIGN_PARENT_END);
                } else if (lp.getClass().getName().contains("ConstraintLayout$LayoutParams")) {
                    trySetIntField(lp, "topToTop", 0);
                    trySetIntField(lp, "bottomToBottom", 0);
                    trySetIntField(lp, "topToBottom", -1);
                    trySetIntField(lp, "bottomToTop", -1);
                    trySetIntField(lp, "baselineToBaseline", -1);
                    trySetIntField(lp, "startToStart", 0);
                    trySetIntField(lp, "endToEnd", 0);
                    trySetIntField(lp, "startToEnd", -1);
                    trySetIntField(lp, "endToStart", -1);
                    trySetFloatField(lp, "horizontalBias", 1.0f);
                    trySetFloatField(lp, "verticalBias", 0.5f);
                }
                numView.setLayoutParams(lp);
            }

            numView.setTranslationY(0.0f);
            numView.setScaleX(1.0f);
            numView.setScaleY(1.0f);
            numView.requestLayout();
            if (unitView != null) {
                unitView.setVisibility(View.GONE);
            }
        } finally {
            INTERNAL_UPDATE.set(prev);
        }
    }

    private static void applyNumStyle(TextView tv) {
        Boolean prev = INTERNAL_UPDATE.get();
        INTERNAL_UPDATE.set(Boolean.TRUE);
        try {
            tv.setSingleLine(true);
            tv.setMaxLines(1);
            tv.setEllipsize(null);
            tv.setMinWidth(0);
            tv.setMinimumWidth(0);
            tv.setMaxWidth(Integer.MAX_VALUE);
            tv.setIncludeFontPadding(false);
            tv.setLineSpacing(0.0f, 1.0f);
            tv.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, SPEED_TEXT_SIZE_DP);
            tv.setTypeface(buildNormalTypeface(tv.getTypeface()));
            int endPx = dpToPx(tv.getResources(), RIGHT_GAP_DP);
            tv.setPadding(0, 0, endPx, 0);
            tv.setTranslationY(0.0f);
        } finally {
            INTERNAL_UPDATE.set(prev);
        }
    }

    private static void ensureStyleIfDrifted(TextView tv) {
        float expectedPx = dpToPxFloat(tv.getResources(), SPEED_TEXT_SIZE_DP);
        if (Math.abs(tv.getTextSize() - expectedPx) > 1.0f) {
            applyNumStyle(tv);
        }
    }

    private static void forceGone(View v) {
        if (v.getVisibility() == View.GONE) {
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

    private static void clearText(TextView tv) {
        Boolean prev = INTERNAL_UPDATE.get();
        INTERNAL_UPDATE.set(Boolean.TRUE);
        try {
            tv.setText("");
        } finally {
            INTERNAL_UPDATE.set(prev);
        }
    }

    private static void syncNumText(SpeedPair pair) {
        String combined = buildCombined(pair);
        CharSequence current = pair.numView.getText();
        if (current != null && combined.equals(current.toString())) {
            return;
        }
        Boolean prev = INTERNAL_UPDATE.get();
        INTERNAL_UPDATE.set(Boolean.TRUE);
        try {
            pair.numView.setText(combined);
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

    private static boolean isNumView(Object obj) {
        if (!(obj instanceof TextView)) {
            return false;
        }
        synchronized (LOCK) {
            return NUM_VIEWS.containsKey(obj);
        }
    }

    private static Typeface buildNormalTypeface(Typeface base) {
        Typeface src = base != null ? base : Typeface.DEFAULT;
        return Typeface.create(src, SPEED_FONT_WEIGHT, false);
    }

    private static float dpToPxFloat(Resources res, float dp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, res.getDisplayMetrics());
    }

    private static int dpToPx(Resources res, float dp) {
        return Math.round(dpToPxFloat(res, dp));
    }

    private static void trySetIntField(Object obj, String name, int val) {
        try {
            XposedHelpers.setIntField(obj, name, val);
        } catch (Throwable ignored) {
        }
    }

    private static void trySetFloatField(Object obj, String name, float val) {
        try {
            XposedHelpers.setFloatField(obj, name, val);
        } catch (Throwable ignored) {
        }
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

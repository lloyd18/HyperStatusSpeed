package com.example.hyperstatusspeed;

import android.content.res.Resources;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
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
    private static final int SPEED_FONT_WEIGHT = 400;

    private static final Pattern NUM_PATTERN = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*$");
    private static final Pattern COMBINED_PATTERN = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(B|KB|MB|GB|TB)(?:/s)?\\s*$", Pattern.CASE_INSENSITIVE);

    private static final Set<LinearLayout> SPEED_CONTAINERS =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<TextView> NUMBER_VIEWS =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<TextView> UNIT_VIEWS =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static final ThreadLocal<Boolean> INTERNAL_UPDATE =
        ThreadLocal.withInitial(() -> Boolean.FALSE);

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + "loaded proc=" + lpparam.processName);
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
                        String entry = safeEntryName((Resources) param.thisObject, id);
                        if (entry == null) {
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
            XposedBridge.log(TAG + "hookResources failed: " + t);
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
                        String entry = safeEntryName(inflater.getContext().getResources(), resId);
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
                LinearLayout.class,
                "setOrientation",
                int.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (SPEED_CONTAINERS.contains(param.thisObject)) {
                            param.args[0] = LinearLayout.HORIZONTAL;
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setOrientation failed: " + t);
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
                        Object obj = param.thisObject;
                        boolean isNum = NUMBER_VIEWS.contains(obj);
                        boolean isUnit = UNIT_VIEWS.contains(obj);
                        if (!isNum && !isUnit) {
                            return;
                        }
                        Object arg0 = param.args[0];
                        if (!(arg0 instanceof CharSequence)) {
                            return;
                        }
                        String raw = arg0.toString();
                        if (isNum) {
                            param.args[0] = formatSpeedNumber(raw);
                        } else {
                            param.args[0] = formatSpeedUnit(raw);
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setText failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                TextView.class,
                "setTypeface",
                Typeface.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(INTERNAL_UPDATE.get())) {
                            return;
                        }
                        if (isTrackedTextView(param.thisObject)) {
                            Typeface tf = (Typeface) param.args[0];
                            param.args[0] = buildNormalTypeface(tf);
                        }
                    }
                }
            );
            XposedHelpers.findAndHookMethod(
                TextView.class,
                "setTypeface",
                Typeface.class,
                int.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(INTERNAL_UPDATE.get())) {
                            return;
                        }
                        if (isTrackedTextView(param.thisObject)) {
                            Typeface tf = (Typeface) param.args[0];
                            param.args[0] = buildNormalTypeface(tf);
                            param.args[1] = Typeface.NORMAL;
                        }
                    }
                }
            );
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
                        if (isTrackedTextView(param.thisObject)) {
                            param.args[0] = TypedValue.COMPLEX_UNIT_DIP;
                            param.args[1] = SPEED_TEXT_SIZE_DP;
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setTextSize failed: " + t);
        }
    }

    private static void configureSpeedTree(View root) {
        List<TextView> textViews = new ArrayList<>();
        collectViews(root, textViews);

        if (textViews.isEmpty()) {
            return;
        }

        TextView numView = null;
        TextView unitView = null;
        for (TextView tv : textViews) {
            String idName = safeEntryName(tv.getResources(), tv.getId());
            if (idName != null) {
                String lower = idName.toLowerCase(Locale.US);
                if (lower.contains("unit")) {
                    unitView = tv;
                } else if (lower.contains("num") || lower.contains("speed")) {
                    if (numView == null) {
                        numView = tv;
                    }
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

        NUMBER_VIEWS.add(numView);
        applyTextStyle(numView, false);
        CharSequence curNum = numView.getText();
        if (curNum != null && curNum.length() > 0) {
            numView.setText(formatSpeedNumber(curNum.toString()));
        }

        if (unitView != null) {
            UNIT_VIEWS.add(unitView);
            applyTextStyle(unitView, true);
            CharSequence curUnit = unitView.getText();
            if (curUnit != null && curUnit.length() > 0) {
                unitView.setText(formatSpeedUnit(curUnit.toString()));
            }
        }

        XposedBridge.log(TAG + "configured network_speed textViews=" + textViews.size());
    }

    private static void collectViews(View view, List<TextView> outTextViews) {
        if (view instanceof LinearLayout) {
            LinearLayout ll = (LinearLayout) view;
            SPEED_CONTAINERS.add(ll);
            ll.setOrientation(LinearLayout.HORIZONTAL);
            ll.setGravity(Gravity.CENTER_VERTICAL);
        }
        if (view instanceof TextView) {
            outTextViews.add((TextView) view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectViews(vg.getChildAt(i), outTextViews);
            }
        }
    }

    private static void applyTextStyle(TextView tv, boolean isUnit) {
        INTERNAL_UPDATE.set(Boolean.TRUE);
        try {
            tv.setSingleLine(true);
            tv.setIncludeFontPadding(false);
            tv.setGravity(Gravity.CENTER_VERTICAL);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, SPEED_TEXT_SIZE_DP);
            tv.setTypeface(buildNormalTypeface(tv.getTypeface()));
            if (isUnit) {
                int spacePx = dpToPx(tv.getResources(), 3.0f);
                int endPx = dpToPx(tv.getResources(), 4.0f);
                tv.setPadding(spacePx, 0, endPx, 0);
            }
        } finally {
            INTERNAL_UPDATE.set(Boolean.FALSE);
        }
    }

    private static Typeface buildNormalTypeface(Typeface base) {
        Typeface src = base != null ? base : Typeface.DEFAULT;
        return Typeface.create(src, SPEED_FONT_WEIGHT, false);
    }

    private static String formatSpeedNumber(String raw) {
        if (raw == null) {
            return "";
        }
        Matcher mNum = NUM_PATTERN.matcher(raw);
        if (mNum.matches()) {
            try {
                double val = Double.parseDouble(mNum.group(1));
                return String.format(Locale.US, "%.1f", val);
            } catch (NumberFormatException ignored) {
                return raw;
            }
        }
        Matcher mComb = COMBINED_PATTERN.matcher(raw);
        if (mComb.matches()) {
            try {
                double val = Double.parseDouble(mComb.group(1));
                String unit = mComb.group(2).toUpperCase(Locale.US).substring(0, 1);
                return String.format(Locale.US, "%.1f %s", val, unit);
            } catch (NumberFormatException ignored) {
                return raw;
            }
        }
        return raw;
    }

    private static String formatSpeedUnit(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim().toUpperCase(Locale.US);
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
        return raw;
    }

    private static boolean isTrackedTextView(Object obj) {
        return NUMBER_VIEWS.contains(obj) || UNIT_VIEWS.contains(obj);
    }

    private static int dpToPx(Resources res, float dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, res.getDisplayMetrics()));
    }

    private static String safeEntryName(Resources res, int id) {
        if (res == null || id == 0) {
            return null;
        }
        try {
            return res.getResourceEntryName(id);
        } catch (Throwable t) {
            return null;
        }
    }
}

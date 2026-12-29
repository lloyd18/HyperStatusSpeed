package com.example.hyperstatusspeed;

import android.app.KeyguardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ReplacementSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.RelativeLayout;
import android.widget.TextView;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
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
    private static final String SETTING_SHOW_NETWORK_SPEED = "status_bar_show_network_speed";

    private static final float BAR_LEFT_GAP_DP = 5.5f;
    private static final float BAR_WIDTH_DP = 1.3f;
    private static final float BAR_RIGHT_GAP_DP = 5.5f;
    private static final float ICON_TO_SPEED_GAP_DP = 4.0f;
    private static final float MAX_HOST_HEIGHT_DP = 80.0f;
    private static final float MAX_FALLBACK_ICON_WIDTH_DP = 64.0f;
    private static final long REDISCOVER_INTERVAL_MS = 300L;
    private static final long FALLBACK_INTERVAL_MS = 200L;

    private static final Pattern NUM_PATTERN = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*$");
    private static final Pattern COMBINED_PATTERN = Pattern.compile(
        "^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(KB|MB|GB|TB|B|K|M|G|T)(?:/s)?\\s*$",
        Pattern.CASE_INSENSITIVE
    );

    private static final Object LOCK = new Object();
    private static final WeakHashMap<TextView, SpeedPair> SPEED_PAIRS = new WeakHashMap<>();
    private static final WeakHashMap<TextView, Boolean> NUM_VIEWS = new WeakHashMap<>();
    private static final WeakHashMap<TextView, Boolean> UNIT_VIEWS = new WeakHashMap<>();
    private static final WeakHashMap<View, SpeedPair> SPEED_ROOT_PAIRS = new WeakHashMap<>();
    private static final WeakHashMap<TextView, ClockHolder> CLOCK_HOLDERS = new WeakHashMap<>();
    private static final Set<ViewGroup> ATTACHED_HOSTS =
        Collections.newSetFromMap(new WeakHashMap<>());
    private static final ConcurrentHashMap<Integer, String> ENTRY_NAME_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, Method> VISIBLE_STATE_METHODS = new ConcurrentHashMap<>();
    private static final Set<Class<?>> NO_VISIBLE_STATE_CLASSES =
        Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static final ThreadLocal<Boolean> INTERNAL_UPDATE =
        ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static volatile String latestSpeedText = "";
    private static volatile boolean speedHooked = false;
    private static volatile boolean settingObserverRegistered = false;
    private static volatile int cachedSettingState = -1;
    private static volatile String settingSource = "none";
    private static volatile boolean allReqHiddenLogged = false;
    private static int reqVisLogCount = 0;
    private static int speedTextLogCount = 0;
    private static volatile boolean speedMethodsLogged = false;
    private static final Rect EMPTY_RECT = new Rect(0, 0, 0, 0);
    private static final Set<Class<?>> SPEED_CLASS_HOOKED =
        Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Method SET_MEASURED_DIM_METHOD = findSetMeasuredDimMethod();
    private static final Set<Network> ACTIVE_NETWORKS = new HashSet<>();
    private static volatile boolean networkCallbackRegistered = false;
    private static volatile int cachedNetworkState = -1;

    private static final class SpeedPair {
        final View root;
        final TextView numView;
        final TextView unitView;
        int requestedVis;
        String rawNum = "";
        String rawUnit = "";

        SpeedPair(View root, TextView numView, TextView unitView, int requestedVis) {
            this.root = root;
            this.numView = numView;
            this.unitView = unitView;
            this.requestedVis = requestedVis;
        }
    }

    private static final class ScanResult {
        int count = 0;
        float maxRight = Float.NEGATIVE_INFINITY;
        StringBuilder debug = null;
    }

    private static final class ClockHolder {
        final TextView clock;
        KeyguardManager km;
        ViewGroup host;
        TextView speedView;
        final List<View> notifContainers = new ArrayList<>();
        final List<View> fallbackIcons = new ArrayList<>();
        final int[] hostLoc = new int[2];
        final int[] tmpLoc = new int[2];
        int lastOrientation = -1;
        long lastRescanMs = 0L;
        long lastFallbackMs = 0L;
        boolean listenerAdded = false;
        boolean attachedLogged = false;
        boolean loggedPortraitSnap = false;
        boolean loggedLandscapeSnap = false;
        boolean loggedLandscapeEmpty = false;
        boolean noHostLogged = false;
        int attachAttempts = 0;
        String lastRenderKey = "";
        String lastDiagReason = "";
        int diagCount = 0;
        boolean loggedDrawZero = false;
        boolean loggedDraw = false;

        ClockHolder(TextView clock) {
            this.clock = clock;
            try {
                this.km = (KeyguardManager) clock.getContext().getSystemService(Context.KEYGUARD_SERVICE);
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class VerticalBarSpan extends ReplacementSpan {
        private final float leftGapPx;
        private final float barWidthPx;
        private final float rightGapPx;
        private final Rect digitBounds = new Rect();

        VerticalBarSpan(float leftGapPx, float barWidthPx, float rightGapPx) {
            this.leftGapPx = leftGapPx;
            this.barWidthPx = barWidthPx;
            this.rightGapPx = rightGapPx;
        }

        @Override
        public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            return Math.round(leftGapPx + barWidthPx + rightGapPx);
        }

        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint paint) {
            paint.getTextBounds("0", 0, 1, digitBounds);
            float dTop = y + digitBounds.top;
            float dBottom = y + digitBounds.bottom;
            if (digitBounds.height() <= 0) {
                Paint.FontMetrics pf = paint.getFontMetrics();
                dTop = y + pf.ascent * 0.72f;
                dBottom = y + pf.descent * 0.08f;
            }
            Paint.Style oldStyle = paint.getStyle();
            boolean oldAA = paint.isAntiAlias();
            paint.setStyle(Paint.Style.FILL);
            paint.setAntiAlias(true);
            float barLeft = x + leftGapPx;
            float radius = barWidthPx * 0.5f;
            canvas.drawRoundRect(barLeft, dTop, barLeft + barWidthPx, dBottom, radius, radius, paint);
            paint.setStyle(oldStyle);
            paint.setAntiAlias(oldAA);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + "loaded v1.9-diag2 proc=" + lpparam.processName);
        hookLayoutInflater();
        hookViewBehavior();
        hookClockClass(lpparam.classLoader);
    }

    private void hookClockClass(ClassLoader cl) {
        String[] clockClasses = new String[] {
            "com.android.systemui.statusbar.policy.Clock",
            "com.android.systemui.statusbar.views.MiuiClock",
            "com.android.systemui.statusbar.views.MiuiStatusBarClock"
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
                        SpeedPair rootPair;
                        synchronized (LOCK) {
                            rootPair = SPEED_ROOT_PAIRS.get(param.thisObject);
                        }
                        if (rootPair == null) {
                            return;
                        }
                        int prevVis = rootPair.requestedVis;
                        rootPair.requestedVis = vis;
                        if (prevVis != vis) {
                            boolean doLog = false;
                            synchronized (LOCK) {
                                if (reqVisLogCount < 6) {
                                    reqVisLogCount++;
                                    doLog = true;
                                }
                            }
                            if (doLog) {
                                XposedBridge.log(TAG + "speedReqVis " + prevVis + "->" + vis
                                    + " root=" + rootPair.root.getClass().getSimpleName()
                                    + " set=" + cachedSettingState
                                    + " net=" + cachedNetworkState);
                                if (vis == View.VISIBLE) {
                                    final SpeedPair probePair = rootPair;
                                    probePair.root.postDelayed(() -> XposedBridge.log(
                                        TAG + "speedProbe"
                                        + " vis=" + probePair.root.getVisibility()
                                        + " shown=" + probePair.root.isShown()
                                        + " size=" + probePair.root.getWidth() + "x" + probePair.root.getHeight()
                                        + " num=[" + probePair.numView.getText() + "]"
                                        + " unit=[" + (probePair.unitView != null ? probePair.unitView.getText() : "") + "]"
                                        + " latest=[" + latestSpeedText + "]"), 3000L);
                                }
                            }
                        }
                        hideOriginalSpeedView(rootPair.root);
                        if (rootPair != null && prevVis != vis) {
                            if (cachedSettingState == -1 || cachedNetworkState == -1) {
                                if (!hasAnyVisibleSpeedRoot()) {
                                    clearSpeedData();
                                }
                                refreshAllOverlays();
                            } else if (cachedSettingState == 1) {
                                if (vis == View.VISIBLE) {
                                    allReqHiddenLogged = false;
                                } else if (!hasAnyVisibleSpeedRoot() && !allReqHiddenLogged) {
                                    allReqHiddenLogged = true;
                                    XposedBridge.log(TAG + "allSpeedRootsHidden while setting=1 src=" + settingSource
                                        + " netState=" + cachedNetworkState);
                                }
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
                        if (pair != null && (isNum || isUnit)) {
                            String raw = param.args[0] instanceof CharSequence
                                ? param.args[0].toString()
                                : "";
                            hideOriginalSpeedView(pair.root);
                            boolean enabled = isSpeedEnabled();
                            boolean doLog = false;
                            synchronized (LOCK) {
                                if (speedTextLogCount < 6) {
                                    speedTextLogCount++;
                                    doLog = true;
                                }
                            }
                            if (!enabled) {
                                if (doLog) {
                                    XposedBridge.log(TAG + "speedSetText drop"
                                        + " kind=" + (isNum ? "num" : "unit")
                                        + " raw=[" + raw.replace('\n', ' ') + "]"
                                        + " set=" + cachedSettingState
                                        + " net=" + cachedNetworkState
                                        + " anyReqVis=" + (hasAnyVisibleSpeedRoot() ? 1 : 0));
                                }
                                return;
                            }
                            if (isNum) {
                                updateRawFromNum(pair, raw);
                            } else {
                                pair.rawUnit = formatSpeedUnit(raw);
                            }
                            String combined = buildCombined(pair);
                            if (doLog) {
                                XposedBridge.log(TAG + "speedSetText ok"
                                    + " kind=" + (isNum ? "num" : "unit")
                                    + " raw=[" + raw.replace('\n', ' ') + "]"
                                    + " combined=[" + combined + "]"
                                    + " set=" + cachedSettingState
                                    + " net=" + cachedNetworkState);
                            }
                            if (!combined.isEmpty() && !combined.equals(latestSpeedText)) {
                                latestSpeedText = combined;
                                refreshAllOverlays();
                            }
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(INTERNAL_UPDATE.get())) {
                            return;
                        }
                        TextView tv = (TextView) param.thisObject;
                        if (isClockCandidate(tv)) {
                            ClockHolder holder = tryRegisterClock(tv);
                            if (holder != null) {
                                tv.post(() -> updateOverlay(holder));
                            }
                        }
                    }
                }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook setText failed: " + t);
        }
    }

    private static void ensureSettingObserver(Context ctx) {
        if (ctx == null) {
            return;
        }
        synchronized (LOCK) {
            if (settingObserverRegistered) {
                return;
            }
            settingObserverRegistered = true;
        }
        Context app = ctx.getApplicationContext();
        final Context appCtx = app != null ? app : ctx;
        ensureNetworkCallback(appCtx);
        int initial = readSettingState(appCtx);
        if (initial == 0) {
            clearSpeedData();
        }
        try {
            ContentResolver cr = appCtx.getContentResolver();
            ContentObserver obs = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    onChange(selfChange, null);
                }

                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    int prevState = cachedSettingState;
                    int newState = readSettingState(appCtx);
                    if (newState != prevState) {
                        allReqHiddenLogged = false;
                        XposedBridge.log(TAG + "speedSettingChanged " + prevState + "->" + newState
                            + " src=" + settingSource
                            + " anyReqVis=" + (hasAnyVisibleSpeedRoot() ? 1 : 0));
                    }
                    if (newState == 0 || (newState == -1 && !hasAnyVisibleSpeedRoot())) {
                        clearSpeedData();
                    }
                    refreshAllOverlays();
                }
            };
            Uri sysUri = Settings.System.getUriFor(SETTING_SHOW_NETWORK_SPEED);
            if (sysUri != null) {
                cr.registerContentObserver(sysUri, false, obs);
            }
            Uri secUri = Settings.Secure.getUriFor(SETTING_SHOW_NETWORK_SPEED);
            if (secUri != null) {
                cr.registerContentObserver(secUri, false, obs);
            }
            Uri gloUri = Settings.Global.getUriFor(SETTING_SHOW_NETWORK_SPEED);
            if (gloUri != null) {
                cr.registerContentObserver(gloUri, false, obs);
            }
            XposedBridge.log(TAG + "speedSetting state=" + initial
                + " src=" + settingSource
                + " anyReqVis=" + (hasAnyVisibleSpeedRoot() ? 1 : 0));
        } catch (Throwable t) {
            XposedBridge.log(TAG + "registerSettingObserver failed: " + t);
        }
    }

    private static int readSettingState(Context ctx) {
        if (ctx == null) {
            return cachedSettingState;
        }
        ContentResolver cr = ctx.getContentResolver();
        if (cr == null) {
            return cachedSettingState;
        }
        int val = safeGetInt(cr, "system");
        if (val == 0 || val == 1) {
            settingSource = "system";
            cachedSettingState = val;
            return val;
        }
        val = safeGetInt(cr, "secure");
        if (val == 0 || val == 1) {
            settingSource = "secure";
            cachedSettingState = val;
            return val;
        }
        val = safeGetInt(cr, "global");
        if (val == 0 || val == 1) {
            settingSource = "global";
            cachedSettingState = val;
            return val;
        }
        settingSource = "none";
        cachedSettingState = -1;
        return -1;
    }

    private static int safeGetInt(ContentResolver cr, String table) {
        try {
            if ("system".equals(table)) {
                return Settings.System.getInt(cr, SETTING_SHOW_NETWORK_SPEED, -1);
            }
            if ("secure".equals(table)) {
                return Settings.Secure.getInt(cr, SETTING_SHOW_NETWORK_SPEED, -1);
            }
            if ("global".equals(table)) {
                return Settings.Global.getInt(cr, SETTING_SHOW_NETWORK_SPEED, -1);
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static boolean hasAnyVisibleSpeedRoot() {
        synchronized (LOCK) {
            if (SPEED_ROOT_PAIRS.isEmpty()) {
                return false;
            }
            for (SpeedPair p : SPEED_ROOT_PAIRS.values()) {
                if (p != null && p.requestedVis == View.VISIBLE) {
                    return true;
                }
            }
            return false;
        }
    }

    private static void ensureNetworkCallback(Context ctx) {
        if (ctx == null) {
            return;
        }
        synchronized (LOCK) {
            if (networkCallbackRegistered) {
                return;
            }
            networkCallbackRegistered = true;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                cachedNetworkState = -1;
                XposedBridge.log(TAG + "networkCallback skipped: ConnectivityManager is null");
                return;
            }
            Network active = cm.getActiveNetwork();
            if (active == null) {
                cachedNetworkState = 0;
                clearSpeedData();
            } else {
                cachedNetworkState = -1;
            }
            NetworkRequest req = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    int prevState;
                    int count;
                    synchronized (LOCK) {
                        prevState = cachedNetworkState;
                        ACTIVE_NETWORKS.add(network);
                        count = ACTIVE_NETWORKS.size();
                        cachedNetworkState = 1;
                    }
                    if (prevState != 1) {
                        allReqHiddenLogged = false;
                        XposedBridge.log(TAG + "netStateChanged " + prevState + "->1 count=" + count);
                    }
                    refreshAllOverlays();
                }

                @Override
                public void onLost(Network network) {
                    int prevState;
                    boolean becomeEmpty = false;
                    synchronized (LOCK) {
                        prevState = cachedNetworkState;
                        boolean removed = ACTIVE_NETWORKS.remove(network);
                        if (removed && ACTIVE_NETWORKS.isEmpty()) {
                            cachedNetworkState = 0;
                            becomeEmpty = true;
                        }
                    }
                    if (becomeEmpty) {
                        clearSpeedData();
                        if (prevState != 0) {
                            XposedBridge.log(TAG + "netStateChanged " + prevState + "->0 count=0");
                        }
                        refreshAllOverlays();
                    }
                }
            };
            cm.registerNetworkCallback(req, cb, new Handler(Looper.getMainLooper()));
            XposedBridge.log(TAG + "networkCallback registered initState=" + cachedNetworkState);
        } catch (Throwable t) {
            cachedNetworkState = -1;
            XposedBridge.log(TAG + "registerNetworkCallback failed: " + t);
        }
    }

    private static boolean isSpeedEnabled() {
        int state = cachedSettingState;
        if (state == 0) {
            return false;
        }
        int netState = cachedNetworkState;
        if (netState == 0) {
            return false;
        }
        if (state == 1) {
            return netState == 1 || hasAnyVisibleSpeedRoot();
        }
        return hasAnyVisibleSpeedRoot();
    }

    private static void clearSpeedData() {
        latestSpeedText = "";
        synchronized (LOCK) {
            for (SpeedPair p : SPEED_ROOT_PAIRS.values()) {
                if (p != null) {
                    p.rawNum = "";
                    p.rawUnit = "";
                }
            }
        }
    }

    private static void configureSpeedTree(final View root) {
        ensureSettingObserver(root.getContext());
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

        final SpeedPair pair = new SpeedPair(root, numView, unitView, root.getVisibility());
        synchronized (LOCK) {
            SPEED_ROOT_PAIRS.put(root, pair);
            SPEED_PAIRS.put(numView, pair);
            NUM_VIEWS.put(numView, Boolean.TRUE);
            if (unitView != null) {
                SPEED_PAIRS.put(unitView, pair);
                UNIT_VIEWS.put(unitView, Boolean.TRUE);
            }
        }

        if (isSpeedEnabled()) {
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
        }

        speedHooked = true;
        if (!speedMethodsLogged) {
            speedMethodsLogged = true;
            StringBuilder ms = new StringBuilder();
            for (Method m : root.getClass().getDeclaredMethods()) {
                if (ms.length() > 0) {
                    ms.append(",");
                }
                ms.append(m.getName());
            }
            XposedBridge.log(TAG + "speedMethods cls=" + root.getClass().getName()
                + " m=[" + ms.toString() + "]");
        }
        hideOriginalSpeedView(root);
        if (isSpeedEnabled()) {
            String combined = buildCombined(pair);
            if (!combined.isEmpty()) {
                latestSpeedText = combined;
            }
        }
        refreshAllOverlays();
        XposedBridge.log(TAG + "registered speed root=" + root.getClass().getSimpleName()
            + " reqVis=" + pair.requestedVis
            + " tvCount=" + textViews.size()
            + " num=" + describeView(numView) + "[" + numView.getText() + "]"
            + " unit=" + describeView(unitView)
            + "[" + (unitView != null ? unitView.getText() : "") + "]");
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

    private static ClockHolder tryRegisterClock(TextView tv) {
        if (!isClockCandidate(tv)) {
            return null;
        }
        ensureSettingObserver(tv.getContext());
        final ClockHolder holder;
        boolean isNew = false;
        synchronized (LOCK) {
            ClockHolder existing = CLOCK_HOLDERS.get(tv);
            if (existing != null) {
                holder = existing;
            } else {
                holder = new ClockHolder(tv);
                CLOCK_HOLDERS.put(tv, holder);
                isNew = true;
            }
        }
        if (isNew) {
            XposedBridge.log(TAG + "registered clock=" + tv.getClass().getName()
                + " id=" + cachedEntryName(tv.getResources(), tv.getId()));
        }
        if (!holder.listenerAdded && tv.isAttachedToWindow()) {
            registerPreDraw(holder);
        }
        tv.post(() -> {
            ensureOverlayAttached(holder);
            if (holder.host != null) {
                updateOverlay(holder);
            }
        });
        return holder;
    }

    private static void registerPreDraw(final ClockHolder holder) {
        if (holder.listenerAdded) {
            return;
        }
        ViewTreeObserver vto = holder.clock.getViewTreeObserver();
        if (vto == null || !vto.isAlive()) {
            return;
        }
        holder.listenerAdded = true;
        vto.addOnPreDrawListener(() -> {
            if (!holder.clock.isAttachedToWindow()) {
                return true;
            }
            if (holder.host == null) {
                if (holder.attachAttempts < 20) {
                    holder.attachAttempts++;
                    ensureOverlayAttached(holder);
                }
                return true;
            }
            updateOverlay(holder);
            return true;
        });
    }

    private static void ensureOverlayAttached(final ClockHolder holder) {
        if (holder.speedView != null && holder.host != null) {
            return;
        }
        TextView clock = holder.clock;
        if (!clock.isAttachedToWindow()) {
            return;
        }
        int maxHostHeight = dpToPx(clock.getResources(), MAX_HOST_HEIGHT_DP);

        ViewGroup preferredHost = null;
        ViewGroup fallbackHost = null;
        List<View> foundContainers = new ArrayList<>();

        ViewParent p = clock.getParent();
        int depth = 0;
        while (p instanceof ViewGroup && depth < 8) {
            ViewGroup vg = (ViewGroup) p;
            int h = vg.getHeight();
            if (h > maxHostHeight) {
                break;
            }

            List<View> localFound = new ArrayList<>();
            collectNotifContainers(vg, clock, null, localFound);
            if (!localFound.isEmpty()) {
                if (vg instanceof FrameLayout || vg instanceof RelativeLayout) {
                    preferredHost = vg;
                    foundContainers = localFound;
                    break;
                } else if (fallbackHost == null && vg.getClass().getName().contains("ConstraintLayout")) {
                    fallbackHost = vg;
                    foundContainers = localFound;
                }
            }
            p = vg.getParent();
            depth++;
        }

        ViewGroup host = preferredHost != null ? preferredHost : fallbackHost;
        if (host == null) {
            if (!holder.noHostLogged && holder.attachAttempts >= 5) {
                holder.noHostLogged = true;
                XposedBridge.log(TAG + "noOverlayHost clock=" + clock.getClass().getSimpleName()
                    + " parent=" + (clock.getParent() != null ? clock.getParent().getClass().getSimpleName() : "null"));
            }
            return;
        }

        synchronized (LOCK) {
            if (ATTACHED_HOSTS.contains(host)) {
                return;
            }
            ATTACHED_HOSTS.add(host);
        }

        host.setClipChildren(false);
        host.setClipToPadding(false);

        TextView speedView = new TextView(clock.getContext());
        speedView.setSingleLine(true);
        speedView.setMaxLines(1);
        speedView.setEllipsize(null);
        speedView.setPadding(0, 0, 0, 0);
        speedView.setIncludeFontPadding(clock.getIncludeFontPadding());
        speedView.setTextSize(TypedValue.COMPLEX_UNIT_PX, clock.getTextSize());
        speedView.setTypeface(clock.getTypeface());
        speedView.setLetterSpacing(clock.getLetterSpacing());
        speedView.setFontFeatureSettings(clock.getFontFeatureSettings());
        speedView.setTextColor(clock.getCurrentTextColor());
        speedView.setVisibility(View.GONE);
        speedView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        ViewGroup.LayoutParams lp;
        if (host instanceof FrameLayout) {
            lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START
            );
        } else if (host instanceof RelativeLayout) {
            lp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            );
        } else {
            lp = new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            );
        }

        holder.host = host;
        holder.speedView = speedView;
        holder.notifContainers.clear();
        holder.notifContainers.addAll(foundContainers);

        host.addView(speedView, lp);
        speedView.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateOverlay(holder));

        if (!holder.listenerAdded) {
            registerPreDraw(holder);
        }

        if (!holder.attachedLogged) {
            holder.attachedLogged = true;
            XposedBridge.log(TAG + "attachedOverlay host=" + describeView(host)
                + " h=" + host.getHeight()
                + " clock=" + clock.getClass().getSimpleName()
                + " containers=" + describeViewList(foundContainers));
        }
    }

    private static ViewGroup findSearchRoot(ViewGroup host, int maxHostHeight) {
        ViewGroup cur = host;
        int depth = 0;
        while (depth < 3) {
            ViewParent p = cur.getParent();
            if (!(p instanceof ViewGroup)) {
                break;
            }
            ViewGroup pg = (ViewGroup) p;
            int h = pg.getHeight();
            if (h <= 0 || h > maxHostHeight) {
                break;
            }
            cur = pg;
            depth++;
        }
        return cur;
    }

    private static boolean isNotifContainer(View v) {
        if (v == null) {
            return false;
        }
        String entry = cachedEntryName(v.getResources(), v.getId());
        if ("notification_icon_area".equals(entry)
            || "notification_icon_area_inner".equals(entry)
            || "notificationIcons".equals(entry)) {
            return true;
        }
        String cls = v.getClass().getName();
        return cls.contains("NotificationIconContainer");
    }

    private static void collectNotifContainers(View v, View skipClock, View skipSpeed, List<View> out) {
        if (v == null || v == skipClock || v == skipSpeed) {
            return;
        }
        if (isNotifContainer(v)) {
            out.add(v);
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectNotifContainers(vg.getChildAt(i), skipClock, skipSpeed, out);
            }
        }
    }

    private static void refreshAllOverlays() {
        List<ClockHolder> holders;
        synchronized (LOCK) {
            holders = new ArrayList<>(CLOCK_HOLDERS.values());
        }
        for (final ClockHolder holder : holders) {
            if (holder.host == null || !holder.host.isAttachedToWindow()) {
                continue;
            }
            holder.host.post(() -> updateOverlay(holder));
        }
    }

    private static void updateOverlay(ClockHolder holder) {
        TextView speedView = holder.speedView;
        ViewGroup host = holder.host;
        TextView clock = holder.clock;
        if (speedView == null || host == null || clock == null) {
            return;
        }
        if (!host.isAttachedToWindow() || !clock.isAttachedToWindow()) {
            return;
        }

        boolean shouldShow = speedHooked
            && isSpeedEnabled()
            && latestSpeedText != null
            && !latestSpeedText.isEmpty()
            && !isKeyguardLocked(holder)
            && clock.isShown()
            && clock.getAlpha() >= 0.05f
            && clock.getWidth() > 0;

        CharSequence clockText = clock.getText();
        if (clockText == null || clockText.length() == 0) {
            shouldShow = false;
        }

        if (!shouldShow) {
            String reason = !speedHooked ? "noHook"
                : !isSpeedEnabled() ? "disabled"
                : (latestSpeedText == null || latestSpeedText.isEmpty()) ? "emptyText"
                : isKeyguardLocked(holder) ? "locked"
                : !clock.isShown() ? "clkHidden"
                : clock.getAlpha() < 0.05f ? "clkAlpha"
                : clock.getWidth() <= 0 ? "clkW0"
                : (clockText == null || clockText.length() == 0) ? "clkEmpty"
                : "other";
            if (!reason.equals(holder.lastDiagReason) && holder.diagCount < 8) {
                holder.lastDiagReason = reason;
                holder.diagCount++;
                XposedBridge.log(TAG + "overlaySkip reason=" + reason
                    + " clk=" + clock.getClass().getSimpleName()
                    + " set=" + cachedSettingState
                    + " net=" + cachedNetworkState
                    + " anyReqVis=" + (hasAnyVisibleSpeedRoot() ? 1 : 0)
                    + " latest=[" + latestSpeedText + "]"
                    + " preDraw=" + (holder.listenerAdded ? 1 : 0));
            }
            holder.lastRenderKey = "";
            setSpeedVisibility(speedView, View.GONE);
            return;
        }

        Resources res = clock.getResources();
        int curOri = res.getConfiguration().orientation;
        boolean isLand = (curOri == Configuration.ORIENTATION_LANDSCAPE);
        boolean oriChanged = (holder.lastOrientation != curOri);
        if (oriChanged) {
            holder.lastOrientation = curOri;
            holder.notifContainers.clear();
            holder.fallbackIcons.clear();
            holder.lastRescanMs = 0L;
            holder.lastFallbackMs = 0L;
            holder.lastRenderKey = "";
            if (isLand) {
                holder.loggedLandscapeSnap = false;
                holder.loggedLandscapeEmpty = false;
            } else {
                holder.loggedPortraitSnap = false;
            }
        }

        int maxHostHeight = dpToPx(res, MAX_HOST_HEIGHT_DP);
        ViewGroup searchRoot = findSearchRoot(host, maxHostHeight);

        host.getLocationInWindow(holder.hostLoc);
        float hostScaleX = host.getScaleX();
        if (Math.abs(hostScaleX) < 0.01f) {
            hostScaleX = 1.0f;
        }
        float hostScaleY = host.getScaleY();
        if (Math.abs(hostScaleY) < 0.01f) {
            hostScaleY = 1.0f;
        }

        float clockLeft = getRelativeLeft(clock, host, holder.hostLoc, holder.tmpLoc, hostScaleX);
        float clockTop = getRelativeTop(clock, host, holder.hostLoc, holder.tmpLoc, hostScaleY);
        if (Float.isNaN(clockLeft) || Float.isNaN(clockTop)) {
            setSpeedVisibility(speedView, View.GONE);
            return;
        }

        float clockTextRight;
        Layout clockLayout = clock.getLayout();
        if (clockLayout != null && clockLayout.getLineCount() > 0) {
            clockTextRight = clockLeft + (clock.getCompoundPaddingLeft() + clockLayout.getLineRight(0)) * clock.getScaleX();
        } else {
            clockTextRight = clockLeft + (clock.getCompoundPaddingLeft() + clock.getPaint().measureText(clockText.toString())) * clock.getScaleX();
        }

        int screenW = res.getDisplayMetrics().widthPixels;
        float maxIconLeft = Math.max(
            clockTextRight + dpToPx(res, 120.0f),
            (screenW * 0.50f - holder.hostLoc[0]) / hostScaleX
        );

        long now = SystemClock.uptimeMillis();
        boolean needRediscover = holder.notifContainers.isEmpty();
        if (!needRediscover) {
            for (int i = 0; i < holder.notifContainers.size(); i++) {
                if (!isDescendantOf(holder.notifContainers.get(i), searchRoot)) {
                    needRediscover = true;
                    break;
                }
            }
        }
        if (needRediscover && (oriChanged || now - holder.lastRescanMs >= REDISCOVER_INTERVAL_MS)) {
            holder.lastRescanMs = now;
            holder.notifContainers.clear();
            collectNotifContainers(searchRoot, clock, speedView, holder.notifContainers);
        }

        boolean wantSnapLog = isLand ? !holder.loggedLandscapeSnap : !holder.loggedPortraitSnap;
        ScanResult scan = new ScanResult();
        if (wantSnapLog) {
            scan.debug = new StringBuilder();
        }

        for (int i = 0; i < holder.notifContainers.size(); i++) {
            View container = holder.notifContainers.get(i);
            if (isViewAncestorVisible(container, searchRoot)) {
                scanVisibleIcons(
                    container,
                    host,
                    clock,
                    speedView,
                    holder.hostLoc,
                    holder.tmpLoc,
                    hostScaleX,
                    clockTextRight,
                    maxIconLeft,
                    scan
                );
            }
        }

        if (scan.count == 0 && now - holder.lastRescanMs >= REDISCOVER_INTERVAL_MS) {
            holder.lastRescanMs = now;
            List<View> refreshed = new ArrayList<>();
            collectNotifContainers(searchRoot, clock, speedView, refreshed);
            if (!refreshed.equals(holder.notifContainers)) {
                holder.notifContainers.clear();
                holder.notifContainers.addAll(refreshed);
                for (int i = 0; i < holder.notifContainers.size(); i++) {
                    View container = holder.notifContainers.get(i);
                    if (isViewAncestorVisible(container, searchRoot)) {
                        scanVisibleIcons(
                            container,
                            host,
                            clock,
                            speedView,
                            holder.hostLoc,
                            holder.tmpLoc,
                            hostScaleX,
                            clockTextRight,
                            maxIconLeft,
                            scan
                        );
                    }
                }
            }
        }

        String snapSource = "primary";
        if (scan.count == 0) {
            if (oriChanged || now - holder.lastFallbackMs >= FALLBACK_INTERVAL_MS) {
                holder.lastFallbackMs = now;
                holder.fallbackIcons.clear();
                ScanResult fb = new ScanResult();
                if ((isLand && !holder.loggedLandscapeEmpty) || wantSnapLog) {
                    fb.debug = new StringBuilder();
                }
                scanFallbackIcons(
                    searchRoot,
                    host,
                    clock,
                    speedView,
                    holder.hostLoc,
                    holder.tmpLoc,
                    hostScaleX,
                    clockTextRight,
                    maxIconLeft,
                    fb,
                    holder.fallbackIcons
                );
                if (fb.count > 0) {
                    scan.count = fb.count;
                    scan.maxRight = fb.maxRight;
                    scan.debug = fb.debug;
                    snapSource = "fallback";
                } else if (isLand && !holder.loggedLandscapeEmpty) {
                    holder.loggedLandscapeEmpty = true;
                    logLandscapeEmpty(searchRoot, holder, clockTextRight, maxIconLeft, fb.debug);
                }
            } else if (!holder.fallbackIcons.isEmpty()) {
                for (int i = 0; i < holder.fallbackIcons.size(); i++) {
                    View fv = holder.fallbackIcons.get(i);
                    if (isViewAncestorVisible(fv, searchRoot)) {
                        scanVisibleIcons(
                            fv,
                            host,
                            clock,
                            speedView,
                            holder.hostLoc,
                            holder.tmpLoc,
                            hostScaleX,
                            clockTextRight,
                            maxIconLeft,
                            scan
                        );
                    }
                }
                if (scan.count > 0) {
                    snapSource = "fallback";
                }
            }
        }

        boolean hasIcons = scan.count > 0 && scan.maxRight > clockTextRight + 1.0f;
        if (hasIcons && wantSnapLog) {
            if (isLand) {
                holder.loggedLandscapeSnap = true;
            } else {
                holder.loggedPortraitSnap = true;
            }
            XposedBridge.log(TAG + "notifSnap ori=" + (isLand ? "L" : "P")
                + " src=" + snapSource
                + " count=" + scan.count
                + " clockR=" + Math.round(clockTextRight)
                + " maxIconR=" + Math.round(scan.maxRight)
                + " root=" + describeView(searchRoot)
                + " items=[" + (scan.debug != null ? scan.debug.toString() : "") + "]");
        }

        syncClockTypography(clock, speedView);

        String renderKey = (hasIcons ? "I:" : "B:") + latestSpeedText;
        if (!renderKey.equals(holder.lastRenderKey)) {
            holder.lastRenderKey = renderKey;
            CharSequence content = hasIcons
                ? latestSpeedText
                : buildBarPrefixedText(res, latestSpeedText);
            Boolean prev = INTERNAL_UPDATE.get();
            INTERNAL_UPDATE.set(Boolean.TRUE);
            try {
                speedView.setText(content);
            } finally {
                INTERNAL_UPDATE.set(prev);
            }
        }

        setSpeedVisibility(speedView, View.VISIBLE);

        float alpha = clock.getAlpha();
        if (Math.abs(speedView.getAlpha() - alpha) > 0.01f) {
            speedView.setAlpha(alpha);
        }

        float targetX = hasIcons
            ? scan.maxRight + dpToPx(res, ICON_TO_SPEED_GAP_DP)
            : clockTextRight;
        float targetTx = targetX - speedView.getLeft();
        if (Math.abs(speedView.getTranslationX() - targetTx) > 0.25f) {
            speedView.setTranslationX(targetTx);
        }

        int clockBase = clock.getBaseline();
        int speedBase = speedView.getBaseline();
        if (clockBase > 0 && speedBase > 0) {
            float targetTy = (clockTop + clockBase) - (speedView.getTop() + speedBase);
            if (Math.abs(speedView.getTranslationY() - targetTy) > 0.25f) {
                speedView.setTranslationY(targetTy);
            }
        } else {
            float targetTy = (clockTop + clock.getHeight() * 0.5f) - (speedView.getTop() + speedView.getHeight() * 0.5f);
            if (speedView.getHeight() > 0 && Math.abs(speedView.getTranslationY() - targetTy) > 0.25f) {
                speedView.setTranslationY(targetTy);
            }
        }
        int svW = speedView.getWidth();
        if ((svW > 0 && !holder.loggedDraw) || (svW == 0 && !holder.loggedDrawZero)) {
            if (svW > 0) {
                holder.loggedDraw = true;
            } else {
                holder.loggedDrawZero = true;
            }
            XposedBridge.log(TAG + "overlayDraw text=[" + latestSpeedText + "]"
                + " host=" + host.getWidth() + "x" + host.getHeight()
                + " clip=" + host.getClipChildren()
                + " clk=" + Math.round(clockLeft) + "->" + Math.round(clockTextRight)
                + ",t" + Math.round(clockTop)
                + ",w" + clock.getWidth()
                + ",h" + clock.getHeight()
                + ",b" + clockBase
                + ",c" + Integer.toHexString(clock.getCurrentTextColor())
                + ",s" + Math.round(clock.getTextSize())
                + ",a" + String.format(Locale.US, "%.2f", alpha)
                + " sv=" + speedView.getLeft() + "," + speedView.getTop()
                + "," + svW + "x" + speedView.getHeight()
                + ",tx" + Math.round(speedView.getTranslationX())
                + ",ty" + Math.round(speedView.getTranslationY())
                + ",b" + speedBase
                + ",c" + Integer.toHexString(speedView.getCurrentTextColor())
                + ",s" + Math.round(speedView.getTextSize())
                + ",vis" + speedView.getVisibility()
                + " targetX=" + Math.round(targetX)
                + " hasIcons=" + (hasIcons ? 1 : 0));
        }
    }

    private static void logLandscapeEmpty(
        ViewGroup searchRoot,
        ClockHolder holder,
        float clockTextRight,
        float maxIconLeft,
        StringBuilder fbDebug
    ) {
        StringBuilder cs = new StringBuilder();
        for (int i = 0; i < holder.notifContainers.size(); i++) {
            View c = holder.notifContainers.get(i);
            if (i > 0) {
                cs.append(", ");
            }
            cs.append(describeView(c))
                .append(":vis").append(c.getVisibility())
                .append(":a").append(String.format(Locale.US, "%.2f", c.getAlpha()))
                .append(":att").append(isDescendantOf(c, searchRoot) ? 1 : 0);
            if (c instanceof ViewGroup) {
                cs.append(":n").append(((ViewGroup) c).getChildCount());
            }
        }
        XposedBridge.log(TAG + "landEmpty root=" + describeView(searchRoot)
            + " clockR=" + Math.round(clockTextRight)
            + " maxL=" + Math.round(maxIconLeft)
            + " containers=[" + cs.toString() + "]"
            + " skipped=[" + (fbDebug != null ? fbDebug.toString() : "") + "]");
    }

    private static void syncClockTypography(TextView clock, TextView speedView) {
        float sizePx = clock.getTextSize();
        if (Math.abs(speedView.getTextSize() - sizePx) > 0.1f) {
            speedView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        }
        int color = clock.getCurrentTextColor();
        if (speedView.getCurrentTextColor() != color) {
            speedView.setTextColor(color);
        }
        if (speedView.getTypeface() != clock.getTypeface()) {
            speedView.setTypeface(clock.getTypeface());
        }
        float ls = clock.getLetterSpacing();
        if (Math.abs(speedView.getLetterSpacing() - ls) > 0.001f) {
            speedView.setLetterSpacing(ls);
        }
        String ff = clock.getFontFeatureSettings();
        String curFf = speedView.getFontFeatureSettings();
        if ((ff == null && curFf != null) || (ff != null && !ff.equals(curFf))) {
            speedView.setFontFeatureSettings(ff);
        }
    }

    private static CharSequence buildBarPrefixedText(Resources res, String speed) {
        SpannableStringBuilder ssb = new SpannableStringBuilder();
        ssb.append("|");
        ssb.setSpan(
            new VerticalBarSpan(
                dpToPx(res, BAR_LEFT_GAP_DP),
                dpToPx(res, BAR_WIDTH_DP),
                dpToPx(res, BAR_RIGHT_GAP_DP)
            ),
            0,
            1,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        );
        ssb.append(speed);
        return ssb;
    }

    private static void setSpeedVisibility(View v, int vis) {
        if (v.getVisibility() == vis) {
            return;
        }
        Boolean prev = INTERNAL_UPDATE.get();
        INTERNAL_UPDATE.set(Boolean.TRUE);
        try {
            v.setVisibility(vis);
        } finally {
            INTERNAL_UPDATE.set(prev);
        }
    }

    private static boolean isKeyguardLocked(ClockHolder holder) {
        try {
            if (holder.km != null && holder.km.isKeyguardLocked()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isDescendantOf(View view, ViewGroup ancestor) {
        if (view == null || ancestor == null) {
            return false;
        }
        if (view == ancestor) {
            return true;
        }
        ViewParent p = view.getParent();
        while (p != null) {
            if (p == ancestor) {
                return true;
            }
            p = p.getParent();
        }
        return false;
    }

    private static boolean isViewAncestorVisible(View view, ViewGroup stopAt) {
        if (view == null || stopAt == null) {
            return false;
        }
        View cur = view;
        while (cur != null && cur != stopAt) {
            if (cur.getVisibility() != View.VISIBLE || cur.getAlpha() < 0.05f || cur.getScaleX() < 0.05f) {
                return false;
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        return cur == stopAt;
    }

    private static boolean isExcludedContainer(View v) {
        String entry = cachedEntryName(v.getResources(), v.getId()).toLowerCase(Locale.US);
        if (entry.isEmpty()) {
            return false;
        }
        return entry.contains("system_icon")
            || entry.contains("statusicons")
            || entry.contains("status_icon_area")
            || entry.contains("battery")
            || entry.contains("mobile")
            || entry.contains("wifi")
            || entry.contains("signal")
            || entry.contains("carrier")
            || entry.contains("operator")
            || entry.contains("privacy")
            || entry.contains("cutout")
            || entry.contains("network_speed");
    }

    private static boolean isExcludedIconName(String entryLower) {
        if (entryLower.isEmpty()) {
            return false;
        }
        return entryLower.contains("battery")
            || entryLower.contains("signal")
            || entryLower.contains("wifi")
            || entryLower.contains("mobile")
            || entryLower.contains("carrier")
            || entryLower.contains("operator")
            || entryLower.contains("privacy")
            || entryLower.contains("cutout")
            || entryLower.contains("location")
            || entryLower.contains("alarm")
            || entryLower.contains("bluetooth")
            || entryLower.contains("hotspot")
            || entryLower.contains("volte")
            || entryLower.contains("speed");
    }

    private static void scanVisibleIcons(
        View v,
        ViewGroup host,
        View skipClock,
        View skipSpeed,
        int[] hostLoc,
        int[] tmpLoc,
        float hostScaleX,
        float clockTextRight,
        float maxIconLeft,
        ScanResult out
    ) {
        if (v == null || v == skipClock || v == skipSpeed) {
            return;
        }
        if (v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.25f || v.getScaleX() < 0.25f) {
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                scanVisibleIcons(
                    vg.getChildAt(i),
                    host,
                    skipClock,
                    skipSpeed,
                    hostLoc,
                    tmpLoc,
                    hostScaleX,
                    clockTextRight,
                    maxIconLeft,
                    out
                );
            }
            return;
        }
        int w = v.getWidth();
        int h = v.getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        int vs = getVisibleState(v);
        if (vs == 2) {
            return;
        }
        float left = getRelativeLeft(v, host, hostLoc, tmpLoc, hostScaleX);
        if (Float.isNaN(left)) {
            return;
        }
        float right = left + w * Math.abs(v.getScaleX());
        if (right <= clockTextRight + 1.0f || left >= maxIconLeft) {
            return;
        }
        out.count++;
        if (right > out.maxRight) {
            out.maxRight = right;
        }
        if (out.debug != null) {
            if (out.debug.length() > 0) {
                out.debug.append(", ");
            }
            out.debug.append(v.getClass().getSimpleName())
                .append(":").append(Math.round(left)).append("->").append(Math.round(right))
                .append(":vs").append(vs);
        }
    }

    private static void scanFallbackIcons(
        View v,
        ViewGroup host,
        View skipClock,
        View skipSpeed,
        int[] hostLoc,
        int[] tmpLoc,
        float hostScaleX,
        float clockTextRight,
        float maxIconLeft,
        ScanResult out,
        List<View> outIcons
    ) {
        if (v == null || v == skipClock || v == skipSpeed) {
            return;
        }
        boolean isSpeedRoot;
        synchronized (LOCK) {
            isSpeedRoot = SPEED_ROOT_PAIRS.containsKey(v);
        }
        if (isSpeedRoot) {
            return;
        }
        if (v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.05f || v.getScaleX() < 0.05f) {
            return;
        }
        if (isExcludedContainer(v)) {
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                scanFallbackIcons(
                    vg.getChildAt(i),
                    host,
                    skipClock,
                    skipSpeed,
                    hostLoc,
                    tmpLoc,
                    hostScaleX,
                    clockTextRight,
                    maxIconLeft,
                    out,
                    outIcons
                );
            }
            return;
        }

        String cls = v.getClass().getName();
        String entryLower = cachedEntryName(v.getResources(), v.getId()).toLowerCase(Locale.US);
        if (isExcludedIconName(entryLower)) {
            return;
        }
        boolean isIconLike = cls.contains("StatusBarIconView")
            || cls.contains("NotificationIcon")
            || (v instanceof ImageView && ((ImageView) v).getDrawable() != null);
        if (!isIconLike) {
            return;
        }

        int w = v.getWidth();
        int h = v.getHeight();
        if (w <= 0 || h <= 0 || w > dpToPx(v.getResources(), MAX_FALLBACK_ICON_WIDTH_DP)) {
            return;
        }
        float left = getRelativeLeft(v, host, hostLoc, tmpLoc, hostScaleX);
        if (Float.isNaN(left)) {
            return;
        }
        float right = left + w * Math.abs(v.getScaleX());
        float tolLeft = clockTextRight - dpToPx(v.getResources(), 4.0f);
        if (left < tolLeft || left >= maxIconLeft || right <= clockTextRight + 1.0f) {
            return;
        }

        int vs = getVisibleState(v);
        if (vs == 2 || v.getAlpha() < 0.25f || v.getScaleX() < 0.25f) {
            if (out.debug != null) {
                if (out.debug.length() > 0) {
                    out.debug.append(", ");
                }
                out.debug.append(v.getClass().getSimpleName())
                    .append(":").append(Math.round(left)).append("->").append(Math.round(right))
                    .append(":vs").append(vs)
                    .append(":a").append(String.format(Locale.US, "%.2f", v.getAlpha()))
                    .append(":sx").append(String.format(Locale.US, "%.2f", v.getScaleX()));
            }
            return;
        }

        out.count++;
        if (right > out.maxRight) {
            out.maxRight = right;
        }
        outIcons.add(v);
        if (out.debug != null) {
            if (out.debug.length() > 0) {
                out.debug.append(", ");
            }
            out.debug.append(v.getClass().getSimpleName())
                .append(":").append(Math.round(left)).append("->").append(Math.round(right))
                .append(":vs").append(vs);
        }
    }

    private static int getVisibleState(View v) {
        Class<?> cls = v.getClass();
        if (NO_VISIBLE_STATE_CLASSES.contains(cls)) {
            return -1;
        }
        Method m = VISIBLE_STATE_METHODS.get(cls);
        if (m == null) {
            try {
                m = cls.getMethod("getVisibleState");
                VISIBLE_STATE_METHODS.put(cls, m);
            } catch (Throwable t) {
                NO_VISIBLE_STATE_CLASSES.add(cls);
                return -1;
            }
        }
        try {
            Object res = m.invoke(v);
            return res instanceof Integer ? (Integer) res : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static float getRelativeLeft(View child, ViewGroup host, int[] hostLoc, int[] tmpLoc, float hostScaleX) {
        if (child.isAttachedToWindow() && host.isAttachedToWindow()) {
            child.getLocationInWindow(tmpLoc);
            return (tmpLoc[0] - hostLoc[0]) / hostScaleX;
        }
        return getVisualLeftInHost(child, host);
    }

    private static float getRelativeTop(View child, ViewGroup host, int[] hostLoc, int[] tmpLoc, float hostScaleY) {
        if (child.isAttachedToWindow() && host.isAttachedToWindow()) {
            child.getLocationInWindow(tmpLoc);
            return (tmpLoc[1] - hostLoc[1]) / hostScaleY;
        }
        return getVisualTopInHost(child, host);
    }

    private static float getVisualLeftInHost(View child, ViewGroup host) {
        float left = 0.0f;
        View cur = child;
        while (cur != null && cur != host) {
            left += cur.getLeft() + cur.getTranslationX();
            ViewParent parent = cur.getParent();
            if (!(parent instanceof View)) {
                return Float.NaN;
            }
            View pv = (View) parent;
            left -= pv.getScrollX();
            cur = pv;
        }
        return cur == host ? left : Float.NaN;
    }

    private static float getVisualTopInHost(View child, ViewGroup host) {
        float top = 0.0f;
        View cur = child;
        while (cur != null && cur != host) {
            top += cur.getTop() + cur.getTranslationY();
            ViewParent parent = cur.getParent();
            if (!(parent instanceof View)) {
                return Float.NaN;
            }
            View pv = (View) parent;
            top -= pv.getScrollY();
            cur = pv;
        }
        return cur == host ? top : Float.NaN;
    }

    private static String describeView(View v) {
        if (v == null) {
            return "null";
        }
        return v.getClass().getSimpleName() + "(" + cachedEntryName(v.getResources(), v.getId()) + ")";
    }

    private static String describeViewList(List<View> views) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < views.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(describeView(views.get(i)));
        }
        sb.append("]");
        return sb.toString();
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

    private static Method findSetMeasuredDimMethod() {
        try {
            Method m = View.class.getDeclaredMethod("setMeasuredDimension", int.class, int.class);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "findSetMeasuredDimMethod failed: " + t);
            return null;
        }
    }

    private static void ensureSpeedRootCollapsed(Class<?> rootCls) {
        if (rootCls == null) {
            return;
        }
        Class<?> targetCls = rootCls;
        Method onMeasure = null;
        while (targetCls != null && onMeasure == null) {
            try {
                onMeasure = targetCls.getDeclaredMethod("onMeasure", int.class, int.class);
            } catch (NoSuchMethodException ignored) {
                targetCls = targetCls.getSuperclass();
            }
        }
        if (onMeasure == null || !SPEED_CLASS_HOOKED.add(targetCls)) {
            return;
        }
        try {
            XposedBridge.hookMethod(
                onMeasure,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (SET_MEASURED_DIM_METHOD == null || !(param.thisObject instanceof View)) {
                            return;
                        }
                        View v = (View) param.thisObject;
                        boolean isSpeedRoot;
                        synchronized (LOCK) {
                            isSpeedRoot = SPEED_ROOT_PAIRS.containsKey(v);
                        }
                        if (!isSpeedRoot) {
                            return;
                        }
                        try {
                            SET_MEASURED_DIM_METHOD.invoke(v, 0, 0);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            );
            XposedBridge.log(TAG + "hooked onMeasure on " + targetCls.getName());
        } catch (Throwable t) {
            XposedBridge.log(TAG + "hook onMeasure failed: " + t);
        }
    }

    private static void hideOriginalSpeedView(View root) {
        if (root == null) {
            return;
        }
        ensureSpeedRootCollapsed(root.getClass());
        if (root.getAlpha() != 0.0f) {
            root.setAlpha(0.0f);
        }
        Rect curClip = root.getClipBounds();
        if (curClip == null || !curClip.isEmpty()) {
            root.setClipBounds(EMPTY_RECT);
        }
        if (root instanceof ViewGroup && !((ViewGroup) root).getClipChildren()) {
            ((ViewGroup) root).setClipChildren(true);
        }
        if (root.getPaddingLeft() != 0 || root.getPaddingTop() != 0
            || root.getPaddingRight() != 0 || root.getPaddingBottom() != 0) {
            root.setPadding(0, 0, 0, 0);
        }
        ViewGroup.LayoutParams lp = root.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            if (mlp.leftMargin != 0 || mlp.rightMargin != 0
                || mlp.getMarginStart() != 0 || mlp.getMarginEnd() != 0) {
                mlp.leftMargin = 0;
                mlp.rightMargin = 0;
                mlp.setMarginStart(0);
                mlp.setMarginEnd(0);
                root.setLayoutParams(mlp);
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

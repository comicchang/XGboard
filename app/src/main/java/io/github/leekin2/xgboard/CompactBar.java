package io.github.leekin2.xgboard;

import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOverlay;
import android.view.ViewParent;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import io.github.leekin2.xgboard.xiaomi.XiaomiBarEngine;
import io.github.leekin2.xgboard.xiaomi.XiaomiHyperMaterial;
import io.github.libxposed.api.XposedInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.lsposed.hiddenapibypass.HiddenApiBypass;

/**
 * Slims HyperOS's bottom bar under the keyboard (36dp when compact is enabled), keeps it
 * capsule-free and transparent over {@link XiaomiHyperMaterial}'s single-piece backdrop when bar
 * glass is active, protects the bar against white-toast / vivid-button color sampling glitches,
 * and stabilizes insets/padding across chat apps and landscape mode.
 */
final class CompactBar implements View.OnLayoutChangeListener {
    private static final int TARGET_DP = 36;
    /** How far the cursor slider is drawn above the bar's top edge. */
    private static final int LIFT_DP = 12;
    private static final String PHRASE = "com.miui.phrase";
    private static final String[] BUTTONS = {"input_bottom_button_left", "input_bottom_button_right"};
    private static final String[] SCALED = {
            "red_point_left", "red_point_right", "mec_logo",
            "input_bottom_seek_bar", "guide_rec_img", "guide_cir_img"
    };

    private static final int TAG_ORIG_MARGIN = 0x7e0a11b5;
    private static final int TAG_ORIG_HEIGHT = 0x7e0a11b6;
    private static final int CLIP_TAG = 0x7e0b5a10;
    private static final int LIFT_TAG = 0x7e0b5a11;
    private static final int OVERLAY_PAD_KEY = 0x7e0b5a12;
    private static final int INPUT_MIN_KEY = 0x7e0b5a13;
    private static final int PILL_ACTIVE_KEY = 0x7e0b5a14;
    private static final int WRAPPER_BG_TAG = 0x7e0b5a16;
    private static final int RECHECK_TAG = 0x7e0b5a18;

    /** Gboard 读取的 OEM 键盘底部预留系统属性（dp），含折叠屏专用属性。 */
    private static final String[] KB_PAD_BOTTOM_PROPS = {
            "ro.com.google.ime.kb_pad_port_b", "ro.com.google.ime.kb_pad_land_b",
            "ro.com.google.ime.kbp_fport_b", "ro.com.google.ime.kbp_fland_b"
    };

    private static final Map<ViewGroup, CompactBar> ATTACHED = new WeakHashMap<>();
    private static volatile WeakReference<View> liveBar = new WeakReference<>(null);
    private static volatile boolean compactDefault = true;
    private static final Map<View, Boolean> CLIPPED = new WeakHashMap<>();

    /** Matches ThemeData's @mg_base colours exactly so the bar blends seamlessly with the keyboard. */
    private static final int THEME_DARK = 0xFF202329;
    private static final int THEME_LIGHT = 0xFFF3F5F8;

    private boolean layoutUpdatePosted;

    /** True when the HyperOS bottom bar is attached, visible, and laid out (used by GboardExtras). */
    public static boolean isBottomBarActive() {
        View bar = liveBar.get();
        return bar != null && bar.isAttachedToWindow() && bar.isShown() && bar.getHeight() > 0;
    }

    /** True when slim-bar mode owns the keyboard bottom spacing. */
    private static boolean compactOn() {
        try {
            return GlassPrefs.get().getBoolean(Prefs.COMPACT_BAR, compactDefault);
        } catch (Throwable t) {
            return compactDefault;
        }
    }

    /** 独立开关：是否消除底部挖孔导致的不可调死区。 */
    private static boolean bottomCutoutOff() {
        try {
            return GlassPrefs.get().getBoolean(Prefs.REMOVE_BOTTOM_CUTOUT, true);
        } catch (Throwable t) {
            return true;
        }
    }

    /** Hooks the HyperOS plugin loader to reach the bar manager inside the keyboard process. */
    static final class Hooks {
        private final XGboardModule module;
        private final XposedInterface xposed;
        private final boolean compact;

        Hooks(XGboardModule module, boolean compact) {
            this.module = module;
            this.xposed = module;
            this.compact = compact;
        }

        Hooks(XposedInterface xposed, boolean compact) {
            this.module = xposed instanceof XGboardModule m ? m : null;
            this.xposed = xposed;
            this.compact = compact;
        }

        private void doHook(Method method, XposedInterface.Hooker hooker) {
            if (module != null) {
                module.hook(method, hooker);
            } else if (xposed != null) {
                method.setAccessible(true);
                xposed.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(hooker);
            }
        }

        private void logInfo(String msg) {
            if (module != null) {
                module.info(msg);
            } else {
                Log.i(XGboardModule.TAG, msg);
                if (xposed != null) {
                    try { xposed.log(Log.INFO, XGboardModule.TAG, msg); } catch (Throwable ignored) { }
                }
            }
        }

        private void logError(String msg, Throwable t) {
            if (module != null) {
                module.error(msg, t);
            } else {
                Log.e(XGboardModule.TAG, msg, t);
                if (xposed != null) {
                    try { xposed.log(Log.ERROR, XGboardModule.TAG, msg + ": " + t); } catch (Throwable ignored) { }
                }
            }
        }

        void install(ClassLoader loader) throws Exception {
            compactDefault = compact;
            ensurePrefsWatcher();
            SharedPreferences prefs = GlassPrefs.get();
            boolean compactNow = prefs.getBoolean(Prefs.COMPACT_BAR, compact);
            boolean barGlassNow = prefs.getBoolean(Prefs.GLASS, true)
                    && prefs.getBoolean(Prefs.BAR_GLASS, true);
            try {
                XiaomiBarEngine.notifyCompactBar(compactNow);
                XiaomiBarEngine.notifyBarGlass(barGlassNow);
            } catch (Throwable ignored) { }

            Class<?> injector = Class.forName(
                    "android.inputmethodservice.InputMethodServiceInjector", false, loader);
            for (Method m : injector.getDeclaredMethods()) {
                if (!m.getName().equals("addMiuiBottomView")) continue;
                Class<?>[] types = m.getParameterTypes();
                int index = -1;
                for (int i = 0; i < types.length; i++) {
                    if (ViewGroup.class.isAssignableFrom(types[i])) index = i;
                }
                if (index < 0) continue;
                final int areaIndex = index;
                doHook(m, chain -> {
                    Object result = chain.proceed();
                    try {
                        if (chain.getArg(areaIndex) instanceof ViewGroup area) attach(area);
                    } catch (Throwable failure) {
                        logError("bottom bar skipped", failure);
                    }
                    return result;
                });
            }
            hookTabletLandscape(injector);
            hookBarRecolor(injector);
            hookManagerRecolor(loader);
            hookInputViewNavPadding(loader);
            hookDisplayCutoutBottom();
            hookSystemPadProperty();
            hookBarIconCopies();
            hookPopups();
            logInfo("bottom bar hooks ready");
        }

        private void hookInputViewNavPadding(ClassLoader loader) {
            try {
                Class<?> inputView = Class.forName(
                        "com.google.android.libraries.inputmethod.inputview.InputView", false, loader);
                for (String name : new String[]{"setPadding", "setPaddingRelative"}) {
                    Method m = inputView.getMethod(name, int.class, int.class, int.class, int.class);
                    doHook(m, chain -> {
                        if (chain.getThisObject() instanceof View v && inputView.isInstance(v)
                                && chain.getArg(3) instanceof Integer bottom) {
                            View bar = liveBar.get();
                            if (bar != null && bar.isAttachedToWindow() && bar.isShown()) {
                                float density = v.getResources().getDisplayMetrics().density;
                                int dp;
                                try { dp = GlassPrefs.get().getInt(Prefs.BOTTOM_PADDING, 0); }
                                catch (Throwable t) { dp = 0; }
                                int want = dp > 0
                                        ? Math.round(Math.max(0, Math.min(64, dp)) * density)
                                        : 0;
                                int nav = navBottomInset(v);
                                int limit = (nav > 0 ? nav : Math.round(32f * density)) + Math.round(8f * density);
                                boolean rewrite = (compactOn() || bottomCutoutOff())
                                        ? bottom != want
                                        : ((bottom > 0 && bottom <= limit) || (bottom == 0 && want > 0))
                                                && bottom != want;
                                if (rewrite) {
                                    Object[] args = chain.getArgs().toArray();
                                    args[3] = want;
                                    return chain.proceed(args);
                                }
                            }
                        }
                        return chain.proceed();
                    });
                }
            } catch (Throwable failure) {
                logError("input view nav padding guard unavailable", failure);
            }
        }

        private static int navBottomInset(View v) {
            try {
                WindowInsets wi = v.getRootWindowInsets();
                if (wi == null) return 0;
                return wi.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom;
            } catch (Throwable ignored) {
                return 0;
            }
        }

        /**
         * Android 15+ Gboard（KeyboardPaddings）在启用 auto_edge_to_edge_keyboard 时，
         * 会通过 Display.getCutout().getSafeInsetBottom() 扣除 navBarHeight 作为 keyboard_bottom_frame 高度。
         * 当折叠屏等设备 180° 倒持使挖孔落到底部时，Gboard 会在 HyperOS 底栏上方额外叠加 140px 不可调死区。
         * 直接在 Display.getCutout() 与 WindowInsets.getDisplayCutout() 返回值层构造底部归零的 DisplayCutout
         * 副本（内存字段本身归零，绕过 ART 对 getSafeInsetBottom() 的内联），保留顶部与左右挖孔、不关闭 edge-to-edge。
         * 注意：绝不再单独 hook getSafeInsetBottom()，否则本方法内判定 dc.getSafeInsetBottom() > 0 会被短路跳过。
         */
        private static android.view.DisplayCutout stripBottomCutout(android.view.DisplayCutout orig) {
            if (orig == null) return null;
            int bottom = orig.getSafeInsetBottom();
            Rect bottomRect = orig.getBoundingRectBottom();
            if (bottom <= 0 && (bottomRect == null || bottomRect.isEmpty())) return orig;
            android.graphics.Insets safe = android.graphics.Insets.of(
                    orig.getSafeInsetLeft(), orig.getSafeInsetTop(), orig.getSafeInsetRight(), 0);
            return new android.view.DisplayCutout(
                    safe,
                    orig.getBoundingRectLeft(),
                    orig.getBoundingRectTop(),
                    orig.getBoundingRectRight(),
                    new Rect(),
                    orig.getWaterfallInsets());
        }

        private void hookDisplayCutoutBottom() {
            int hooked = 0;
            try {
                Method m = android.view.Display.class.getDeclaredMethod("getCutout");
                doHook(m, chain -> {
                    Object res = chain.proceed();
                    if (bottomCutoutOff() && res instanceof android.view.DisplayCutout dc) {
                        return stripBottomCutout(dc);
                    }
                    return res;
                });
                hooked++;
            } catch (Throwable failure) {
                logError("Display.getCutout guard unavailable", failure);
            }
            try {
                Method m = WindowInsets.class.getDeclaredMethod("getDisplayCutout");
                doHook(m, chain -> {
                    Object res = chain.proceed();
                    if (bottomCutoutOff() && res instanceof android.view.DisplayCutout dc) {
                        return stripBottomCutout(dc);
                    }
                    return res;
                });
                hooked++;
            } catch (Throwable failure) {
                logError("WindowInsets.getDisplayCutout guard unavailable", failure);
            }
            logInfo("display cutout bottom guard ready hooks=" + hooked);
        }

        /** 仅在 ROM 确实配置了正值 kb_pad_*_b 底部预留属性时清零，未设置时不凭空造值。 */
        private void hookSystemPadProperty() {
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                for (Method m : sp.getDeclaredMethods()) {
                    if (!m.getName().equals("get") || m.getReturnType() != String.class) continue;
                    Class<?>[] types = m.getParameterTypes();
                    if (types.length == 0 || types[0] != String.class) continue;
                    doHook(m, chain -> {
                        Object orig = chain.proceed();
                        if (chain.getArg(0) instanceof String key && isKbPadBottomProp(key)
                                && (compactOn() || bottomCutoutOff()) && orig instanceof String s && !s.isEmpty()) {
                            try {
                                if (Float.parseFloat(s) > 0f) return "0";
                            } catch (NumberFormatException ignored) { }
                        }
                        return orig;
                    });
                }
            } catch (Throwable failure) {
                logError("keyboard pad property unavailable", failure);
            }
        }

        private static boolean isKbPadBottomProp(String key) {
            for (String p : KB_PAD_BOTTOM_PROPS) {
                if (p.equals(key)) return true;
            }
            return false;
        }

        /**
         * Blocks pixel-sampled vivid or white-toast color glitches (e.g. incognito/password voice
         * toast turning a dark bottom bar pure white with dark icons) before HyperOS applies them.
         */
        private void hookBarRecolor(Class<?> injector) {
            for (Method m : injector.getDeclaredMethods()) {
                if (!m.getName().equals("customizeBottomViewColor") || m.getReturnType() != void.class) continue;
                try {
                    doHook(m, chain -> {
                        if (shouldRejectColorUpdate(chain.getArgs())) {
                            refreshBar();
                            try { XiaomiBarEngine.refreshBarState(); } catch (Throwable ignored) { }
                            return null;
                        }
                        Object result = chain.proceed();
                        refreshBar();
                        return result;
                    });
                } catch (Throwable failure) {
                    logError("bar recolour watch unavailable", failure);
                }
            }
        }

        private void hookManagerRecolor(ClassLoader loader) {
            try {
                Class<?> modules = Class.forName("android.inputmethodservice.InputMethodModuleManager");
                Method load = modules.getDeclaredMethod("loadDex", ClassLoader.class, String.class);
                Set<ClassLoader> done = Collections.synchronizedSet(
                        Collections.newSetFromMap(new WeakHashMap<>()));
                tryHookLoadedManager(modules, loader, done);
                doHook(load, chain -> {
                    Object result = chain.proceed();
                    try {
                        if (chain.getArg(0) instanceof ClassLoader cl) {
                            hookBottomManager(cl, done);
                        }
                    } catch (Throwable failure) {
                        logError("bar manager recolour watch unavailable", failure);
                    }
                    return result;
                });
            } catch (Throwable failure) {
                logError("bar manager recolour watch unavailable", failure);
            }
        }

        private void tryHookLoadedManager(Class<?> modules, ClassLoader loader, Set<ClassLoader> done) {
            try { hookBottomManager(loader, done); } catch (Throwable ignored) { }
            try {
                for (Field f : modules.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    Object v = f.get(null);
                    if (v instanceof ClassLoader cl) {
                        try { hookBottomManager(cl, done); } catch (Throwable ignored) { }
                    } else if (v instanceof Map<?, ?> map) {
                        for (Object val : map.values()) {
                            if (val instanceof ClassLoader cl) {
                                try { hookBottomManager(cl, done); } catch (Throwable ignored) { }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) { }
        }

        private void hookBottomManager(ClassLoader cl, Set<ClassLoader> done) throws ClassNotFoundException {
            if (cl == null) return;
            Class<?> mgr = Class.forName("com.miui.inputmethod.InputMethodBottomManager", false, cl);
            if (!done.add(mgr.getClassLoader())) return;
            int hookedColor = 0, hookedInsets = 0;
            for (Method m : mgr.getDeclaredMethods()) {
                if (m.getName().equals("setBottomColor") && m.getReturnType() == void.class) {
                    doHook(m, c -> {
                        if (shouldRejectColorUpdate(c.getArgs())) {
                            refreshBar();
                            try { XiaomiBarEngine.refreshBarState(); } catch (Throwable ignored) { }
                            return null;
                        }
                        Object r = c.proceed();
                        refreshBar();
                        return r;
                    });
                    hookedColor++;
                } else if (m.getName().equals("afterComputeInsets") && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == InputMethodService.Insets.class) {
                    doHook(m, c -> {
                        if (!(c.getArg(0) instanceof InputMethodService.Insets insets)) {
                            return c.proceed();
                        }
                        boolean floating = isFloatingKeyboard(mgr, insets);
                        if (floating) {
                            return c.proceed();
                        }
                        int saved = insets.contentTopInsets;
                        insets.contentTopInsets = 0;
                        try {
                            Object r = c.proceed();
                            ensureBarTouchable(insets, false);
                            return r;
                        } finally {
                            insets.contentTopInsets = saved;
                        }
                    });
                    hookedInsets++;
                }
            }
            logInfo("bottom manager hooks ready: color=" + hookedColor + ", insets=" + hookedInsets);
        }

        /** Safely expands touchableRegion across the visible docked bottom bar (exact height). */
        private static void ensureBarTouchable(InputMethodService.Insets insets, boolean floating) {
            if (floating || insets == null
                    || insets.touchableInsets != InputMethodService.Insets.TOUCHABLE_INSETS_REGION
                    || insets.touchableRegion == null) {
                return;
            }
            View bar = liveBar.get();
            if (bar == null || !bar.isAttachedToWindow() || !bar.isShown()) {
                return;
            }
            int w = bar.getWidth();
            int h = bar.getHeight();
            if (w <= 0 || h <= 0) return;
            try {
                int[] loc = new int[2];
                bar.getLocationInWindow(loc);
                if (loc[1] <= 0) return;
                int screenW = bar.getResources().getDisplayMetrics().widthPixels;
                int left = 0;
                int top = loc[1];
                int right = Math.max(w, screenW);
                int bottom = top + h;
                if (right > left && bottom > top) {
                    insets.touchableRegion.union(new Rect(left, top, right, bottom));
                }
            } catch (Throwable ignored) { }
        }

        private static volatile Field bottomHelperField;
        private static volatile Field bottomImsField;

        private static boolean isFloatingKeyboard(Class<?> mgr, InputMethodService.Insets insets) {
            if (insets.touchableInsets != InputMethodService.Insets.TOUCHABLE_INSETS_REGION
                    || insets.touchableRegion == null) {
                return false;
            }
            Rect tb = insets.touchableRegion.getBounds();
            if (tb.width() <= 0 || tb.height() <= 0) return false;
            try {
                Field hf = bottomHelperField;
                if (hf == null || hf.getDeclaringClass() != mgr) {
                    hf = mgr.getDeclaredField("sBottomViewHelper");
                    hf.setAccessible(true);
                    bottomHelperField = hf;
                }
                Object helper = hf.get(null);
                if (helper == null) return false;
                Field imsField = bottomImsField;
                if (imsField == null || imsField.getDeclaringClass() != helper.getClass()) {
                    imsField = helper.getClass().getDeclaredField("mInputMethodService");
                    imsField.setAccessible(true);
                    bottomImsField = imsField;
                }
                if (!(imsField.get(helper) instanceof InputMethodService ims)) return false;
                DisplayMetrics dm = ims.getResources().getDisplayMetrics();
                int screenW = dm.widthPixels;
                int screenH = dm.heightPixels;
                return screenW > 0 && screenH > 0
                        && tb.width() < screenW - 40
                        && tb.bottom < screenH - Math.round(60 * dm.density);
            } catch (Throwable ignored) {
                return false;
            }
        }

        /**
         * Guards both glass and opaque bar modes against pixel-sampled color glitches:
         * - While bar glass is active: reject opaque/mismatched recolors so the bar stays
         *   transparent glass and icons stay locked to the real keyboard theme.
         * - While bar glass is off (solid bar): reject sudden bright/white colors (e.g. incognito
         *   "Voice input not supported here" toast) or vivid button samples when the active
         *   keyboard theme is dark.
         */
        private static boolean shouldRejectColorUpdate(List<Object> args) {
            if (args == null) return false;
            SharedPreferences prefs = GlassPrefs.get();
            boolean glassOn = prefs.getBoolean(Prefs.GLASS, true);
            boolean barGlassOn = glassOn && prefs.getBoolean(Prefs.BAR_GLASS, true);
            boolean glassTheme = prefs.getBoolean(Prefs.GLASS_THEME, true);
            boolean dark = resolveAuthoritativeDark(liveBar.get());

            if (barGlassOn && !popupOverBar()) {
                return true;
            }
            for (Object a : args) {
                if (!(a instanceof Integer i)) continue;
                int c = i;
                if ((c >>> 24) >= 0x80) {
                    // Reject white/bright toast samples over dark keyboards even when bar glass is off.
                    if (dark && (Color.luminance(c | 0xFF000000) > 0.5f || !matchesTheme(c, true))) {
                        return true;
                    }
                    if ((glassOn || glassTheme) && (vivid(c) || !matchesTheme(c, dark))) {
                        return true;
                    }
                    return false;
                }
            }
            return false;
        }

        private void hookBarIconCopies() {
            try {
                Method add = ViewOverlay.class.getDeclaredMethod("add", Drawable.class);
                doHook(add, chain -> {
                    Object d = chain.getArg(0);
                    if (d != null && d.getClass().getName().endsWith("OfficialBarIcons")) return null;
                    return chain.proceed();
                });
            } catch (Throwable failure) {
                logError("bar icon copy fix unavailable", failure);
            }
        }

        private void hookTabletLandscape(Class<?> injector) {
            try {
                Method m = injector.getDeclaredMethod("getModuleContext", android.content.Context.class);
                doHook(m, chain -> {
                    Object result = chain.proceed();
                    try {
                        if (result instanceof android.content.Context ctx) {
                            Configuration c = ctx.getResources().getConfiguration();
                            if (c.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                                Configuration portrait = new Configuration(c);
                                portrait.orientation = Configuration.ORIENTATION_PORTRAIT;
                                return ctx.createConfigurationContext(portrait);
                            }
                        }
                    } catch (Throwable failure) {
                        logError("tablet bar skipped", failure);
                    }
                    return result;
                });
            } catch (Throwable failure) {
                logError("tablet bar unavailable", failure);
            }
        }

        private void hookPopups() {
            for (Method m : PopupWindow.class.getDeclaredMethods()) {
                String n = m.getName();
                if (!n.equals("showAtLocation") && !n.equals("showAsDropDown")) continue;
                doHook(m, chain -> {
                    Object result = chain.proceed();
                    try {
                        if (chain.getThisObject() instanceof PopupWindow popup) watch(popup);
                    } catch (Throwable ignored) { }
                    return result;
                });
            }
        }
    }

    // ---- Popup Overlap Watching ----

    private static final long[] RECHECK_MS = {150, 450, 1100};

    static void watch(PopupWindow popup) {
        View content = popup.getContentView();
        if (content == null) return;
        View root = content.getRootView();
        synchronized (CLIPPED) {
            if (!CLIPPED.containsKey(root)) {
                CLIPPED.put(root, Boolean.FALSE);
                root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> check(v));
                root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) { check(v); }
                    @Override public void onViewDetachedFromWindow(View v) {
                        cancelRechecks(v);
                        synchronized (CLIPPED) { CLIPPED.put(v, Boolean.FALSE); }
                        if (!popupOverBar()) {
                            panelColor = null;
                        }
                        refreshBar();
                    }
                });
            }
        }
        cancelRechecks(root);
        Runnable[] tasks = new Runnable[RECHECK_MS.length + 1];
        tasks[0] = () -> check(root);
        root.post(tasks[0]);
        for (int i = 0; i < RECHECK_MS.length; i++) {
            Runnable r = () -> check(root);
            tasks[i + 1] = r;
            root.postDelayed(r, RECHECK_MS[i]);
        }
        root.setTag(RECHECK_TAG, tasks);
        check(root);
    }

    private static void cancelRechecks(View root) {
        if (root == null) return;
        if (root.getTag(RECHECK_TAG) instanceof Runnable[] prev) {
            for (Runnable r : prev) {
                if (r != null) root.removeCallbacks(r);
            }
            root.setTag(RECHECK_TAG, null);
        }
    }

    /** Marks whether this popup currently covers the bar, then repaints the bar accordingly. */
    private static void check(View root) {
        View bar = liveBar.get();
        boolean covers = false;
        int visible = 0;
        if (bar != null && bar.isAttachedToWindow() && root.isAttachedToWindow()
                && root.isShown() && root.getHeight() > 0) {
            int[] at = new int[2];
            bar.getLocationOnScreen(at);
            int barTop = at[1];
            root.getLocationOnScreen(at);
            covers = at[1] < barTop && at[1] + root.getHeight() > barTop + 1;
            visible = barTop - at[1];
        }
        clip(root, covers ? visible : -1);
        boolean sharedHyper = bar != null && XiaomiHyperMaterial.isCoveringBar(bar);
        boolean glassy = covers && (sharedHyper || glassPanel(root));
        Integer color = covers && !glassy ? panelColor(root) : null;
        lift(root, (covers && !sharedHyper && glassPanel(root)) ? root.getHeight() - visible : 0);
        Boolean was;
        synchronized (CLIPPED) { was = CLIPPED.put(root, covers); }
        boolean repaint = !Boolean.valueOf(covers).equals(was);
        if (covers && !Objects.equals(panelColor, color)) {
            panelColor = color;
            repaint = true;
        } else if (!covers && !popupOverBar() && panelColor != null) {
            panelColor = null;
            repaint = true;
        }
        if (repaint) refreshBar();
    }

    private static void lift(View root, int px) {
        if (!(root instanceof ViewGroup g) || g.getChildCount() == 0) return;
        View content = g.getChildAt(0);
        if (!(content.getLayoutParams() instanceof ViewGroup.MarginLayoutParams lp)) return;
        Object saved = content.getTag(LIFT_TAG);
        if (px <= 0 && saved == null) return;
        int base = saved instanceof Integer i ? i : lp.bottomMargin;
        int want = base + Math.max(0, px);
        if (px <= 0) content.setTag(LIFT_TAG, null);
        else content.setTag(LIFT_TAG, base);
        if (lp.bottomMargin != want) {
            if (root.isInLayout() || content.isInLayout()) {
                final int target = want;
                content.post(() -> {
                    if (content.getLayoutParams() instanceof ViewGroup.MarginLayoutParams cur
                            && cur.bottomMargin != target) {
                        cur.bottomMargin = target;
                        content.setLayoutParams(cur);
                    }
                });
            } else {
                lp.bottomMargin = want;
                content.setLayoutParams(lp);
            }
        }
    }

    private static void clip(View root, int height) {
        if (height > 0) {
            Rect r = root.getClipBounds();
            if (r == null || r.top != 0 || r.left != 0 || r.right != root.getWidth() || r.bottom != height) {
                root.setClipBounds(new Rect(0, 0, root.getWidth(), height));
            }
            root.setTag(CLIP_TAG, Boolean.TRUE);
        } else if (root.getTag(CLIP_TAG) != null) {
            root.setTag(CLIP_TAG, null);
            root.setClipBounds(null);
        }
    }

    private static volatile Integer panelColor;

    private static boolean glassPanel(View root) {
        if (!(root instanceof ViewGroup g) || g.getChildCount() == 0) return false;
        if (!(g.getChildAt(0).getBackground() instanceof LayerDrawable layers)) return false;
        for (int i = 0; i < layers.getNumberOfLayers(); i++) {
            Drawable d = layers.getDrawable(i);
            String n = d == null ? "" : d.getClass().getName();
            if (n.endsWith("TopEdgeHighlight") || n.contains("BlurDrawable")) return true;
        }
        return false;
    }

    private static Integer panelColor(View root) {
        View v = root;
        for (int depth = 0; depth < 5 && v != null; depth++) {
            Integer shown = shownColor(v.getBackground());
            if (shown != null) return shown;
            v = v instanceof ViewGroup g && g.getChildCount() > 0 ? g.getChildAt(0) : null;
        }
        return null;
    }

    private static final int SAMPLE = 16;
    private static final Bitmap PIXELS =
            Bitmap.createBitmap(SAMPLE, SAMPLE, Bitmap.Config.ARGB_8888);
    private static final Canvas PIXEL_CANVAS = new Canvas(PIXELS);

    private static Integer shownColor(Drawable bg) {
        if (!(bg instanceof ColorDrawable) && !(bg instanceof GradientDrawable)) return null;
        try {
            Drawable.ConstantState state = bg.getConstantState();
            Drawable copy = state == null ? null : state.newDrawable();
            if (copy == null) return null;
            copy.setBounds(0, 0, SAMPLE, SAMPLE);
            synchronized (PIXELS) {
                PIXELS.eraseColor(0);
                copy.draw(PIXEL_CANVAS);
                int c = PIXELS.getPixel(SAMPLE / 2, SAMPLE / 2);
                return (c >>> 24) == 0xff ? c : null;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean popupOverBar() {
        synchronized (CLIPPED) {
            for (Map.Entry<View, Boolean> e : CLIPPED.entrySet()) {
                if (Boolean.TRUE.equals(e.getValue()) && e.getKey().isAttachedToWindow()) return true;
            }
        }
        return false;
    }

    private static void refreshBar() {
        View bar = liveBar.get();
        if (bar != null) bar.post(() -> glass(bar));
    }

    // ---- Bar Slimming & Layout ----

    static void attach(ViewGroup area) {
        CompactBar bar;
        synchronized (ATTACHED) {
            bar = ATTACHED.get(area);
            if (bar == null) {
                bar = new CompactBar();
                ATTACHED.put(area, bar);
                area.addOnLayoutChangeListener(bar);
            }
        }
        bar.apply(area);
    }

    @Override
    public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
        if (v instanceof ViewGroup area) apply(area);
    }

    private static volatile int lastCompactNotified = -1;

    /** Idempotent & layout-safe: defers LayoutParams writes when called during layout traversal. */
    void apply(ViewGroup area) {
        if (area.getChildCount() == 0) return;
        View root = area.getChildAt(0);
        Resources res = root.getResources();
        float density = res.getDisplayMetrics().density;
        String pkg = root.getContext().getPackageName();
        int stock = dimen(res, pkg, "input_bottom_height");
        if (stock <= 0) {
            pkg = PHRASE;
            stock = dimen(res, pkg, "input_bottom_height");
        }
        boolean compactNow = GlassPrefs.get().getBoolean(Prefs.COMPACT_BAR, compactDefault);
        int compactFlag = compactNow ? 1 : 0;
        if (lastCompactNotified != compactFlag) {
            lastCompactNotified = compactFlag;
            try { XiaomiBarEngine.notifyCompactBar(compactNow); } catch (Throwable ignored) { }
        }

        if (stock > 0) {
            if (area.isInLayout() || root.isInLayout()) {
                if (!layoutUpdatePosted) {
                    layoutUpdatePosted = true;
                    final String resolvedPkg = pkg;
                    final int resolvedStock = stock;
                    final boolean targetCompact = compactNow;
                    area.post(() -> {
                        layoutUpdatePosted = false;
                        if (area.isAttachedToWindow() && area.getChildCount() > 0) {
                            applyBarDimensions(area, area.getChildAt(0), res, resolvedPkg,
                                    resolvedStock, density, targetCompact);
                        }
                    });
                }
            } else {
                applyBarDimensions(area, root, res, pkg, stock, density, compactNow);
            }
        }

        keepOverlaysAboveBar(area);
        View bar = find(root, res, pkg, "input_bottom_view");
        if (bar != null) liveBar = new WeakReference<>(bar);
        glass(bar);
    }

    private static void applyBarDimensions(
            ViewGroup area,
            View root,
            Resources res,
            String pkg,
            int stock,
            float density,
            boolean compactNow) {
        ViewGroup.LayoutParams rootLp = root.getLayoutParams();
        if (rootLp == null) return;
        int target = Math.round(TARGET_DP * density);
        if (compactNow && target < stock) {
            boolean changed = false;
            if (root.getTag(TAG_ORIG_HEIGHT) == null) {
                root.setTag(TAG_ORIG_HEIGHT, rootLp.height);
            }
            if (rootLp.height != target) {
                rootLp.height = target;
                changed = true;
            }
            int button = dimen(res, pkg, "input_bottom_button_height");
            int buttonTop = Math.max(0, (target - (button > 0 ? button : Math.round(30 * density))) / 2);
            for (String name : BUTTONS) {
                View view = find(root, res, pkg, name);
                if (view != null) {
                    saveOriginalTop(view);
                    changed |= setTop(view, buttonTop);
                }
            }
            int stockTop = dimen(res, pkg, "input_bottom_button_margin_top");
            for (String name : SCALED) {
                View view = find(root, res, pkg, name);
                if (view == null || !(view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams)) continue;
                int original = saveOriginalTop(view);
                int scaled = name.startsWith("red_point") ? buttonTop - (stockTop - original)
                        : Math.round(original * (float) target / stock);
                if (name.equals("input_bottom_seek_bar")) {
                    scaled = 0;
                    float lift = -LIFT_DP * density;
                    if (view.getTranslationY() != lift) view.setTranslationY(lift);
                    ViewParent up = view.getParent();
                    for (int depth = 0; up instanceof ViewGroup group && depth < 8; depth++) {
                        if (group.getClipChildren()) group.setClipChildren(false);
                        if (group.getClipToPadding()) group.setClipToPadding(false);
                        if (group.getClipToOutline()) group.setClipToOutline(false);
                        if (group == area.getParent()) break;
                        up = group.getParent();
                    }
                }
                changed |= setTop(view, Math.max(0, scaled));
            }
            if (changed) root.requestLayout();
        } else if (!compactNow && root.getTag(TAG_ORIG_HEIGHT) instanceof Integer origH) {
            boolean changed = false;
            root.setTag(TAG_ORIG_HEIGHT, null);
            int restoreH = origH > 0 ? origH : stock;
            if (rootLp.height != restoreH) {
                rootLp.height = restoreH;
                changed = true;
            }
            for (String name : BUTTONS) {
                View view = find(root, res, pkg, name);
                if (view != null && view.getTag(TAG_ORIG_MARGIN) instanceof Integer origTop) {
                    view.setTag(TAG_ORIG_MARGIN, null);
                    changed |= setTop(view, origTop);
                }
            }
            for (String name : SCALED) {
                View view = find(root, res, pkg, name);
                if (view != null) {
                    if (name.equals("input_bottom_seek_bar") && view.getTranslationY() != 0.0f) {
                        view.setTranslationY(0.0f);
                    }
                    if (view.getTag(TAG_ORIG_MARGIN) instanceof Integer origTop) {
                        view.setTag(TAG_ORIG_MARGIN, null);
                        changed |= setTop(view, origTop);
                    }
                }
            }
            if (changed) root.requestLayout();
        }
    }

    private static int saveOriginalTop(View view) {
        if (view.getTag(TAG_ORIG_MARGIN) instanceof Integer saved) return saved;
        int cur = view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp ? mlp.topMargin : 0;
        view.setTag(TAG_ORIG_MARGIN, cur);
        return cur;
    }

    // ---- Glass Coordination (Capsule-Free, Single-Piece Backdrop) ----

    private static volatile boolean blurBroken;
    private static volatile boolean hiddenApiReady;
    private static volatile int lastEngineGlassBits = -1;
    private static volatile int lastEngineBarGlass = -1;
    private static volatile int lastEngineOpaquePopup = -1;
    private static volatile WeakReference<View> lastGlassBar;
    private static volatile boolean hyperCallbackRegistered;
    private static volatile Integer plainColor;
    private static volatile Method viewRootMethod;
    private static volatile Method blurSetRadiusMethod;
    private static volatile Method blurSetVisibleMethod;
    private static volatile Method createBlurMethod;
    private static volatile boolean systemBlur = true;
    private static volatile boolean blurWatched;
    private static volatile boolean prefsWatched;

    private static final SharedPreferences.OnSharedPreferenceChangeListener PREFS_LISTENER =
            (sp, key) -> {
                if (key == null || Prefs.GLASS.equals(key) || Prefs.BAR_GLASS.equals(key)
                        || Prefs.GLASS_OPACITY.equals(key) || Prefs.GLASS_BLUR.equals(key)
                        || Prefs.GLASS_THEME.equals(key) || Prefs.COMPACT_BAR.equals(key)) {
                    boolean compactChanged = key == null || Prefs.COMPACT_BAR.equals(key);
                    refreshBar();
                    if (compactChanged) {
                        List<Map.Entry<ViewGroup, CompactBar>> entries;
                        synchronized (ATTACHED) {
                            entries = new java.util.ArrayList<>(ATTACHED.entrySet());
                        }
                        for (Map.Entry<ViewGroup, CompactBar> e : entries) {
                            ViewGroup area = e.getKey();
                            CompactBar cb = e.getValue();
                            if (area != null && cb != null && area.isAttachedToWindow()) {
                                area.post(() -> {
                                    if (area.isAttachedToWindow()) {
                                        try { cb.apply(area); } catch (Throwable ignored) { }
                                    }
                                });
                            }
                        }
                    }
                }
            };

    private static void ensurePrefsWatcher() {
        if (prefsWatched) return;
        prefsWatched = true;
        try {
            GlassPrefs.get().registerOnSharedPreferenceChangeListener(PREFS_LISTENER);
        } catch (Throwable ignored) { }
    }

    private static void syncBarEngine(
            boolean glassEnabled,
            boolean glassTheme,
            boolean night,
            boolean barGlass,
            boolean opaquePopup) {
        try {
            int glassBits = (glassEnabled ? 1 : 0) | (glassTheme ? 2 : 0) | (night ? 4 : 0);
            if (lastEngineGlassBits != glassBits) {
                lastEngineGlassBits = glassBits;
                XiaomiBarEngine.notifyGlassState(glassEnabled, glassTheme, night);
            }
            int bg = barGlass ? 1 : 0;
            if (lastEngineBarGlass != bg) {
                lastEngineBarGlass = bg;
                XiaomiBarEngine.notifyBarGlass(barGlass);
            }
            int op = opaquePopup ? 1 : 0;
            if (lastEngineOpaquePopup != op) {
                lastEngineOpaquePopup = op;
                XiaomiBarEngine.notifyOpaquePopupCoveringBar(opaquePopup);
            }
        } catch (Throwable ignored) { }
    }

    private static void refreshHyperGlass() {
        WeakReference<View> ref = lastGlassBar;
        View bar = ref != null ? ref.get() : null;
        if (bar != null && bar.isAttachedToWindow()) {
            bar.post(() -> {
                try { glass(bar); } catch (Throwable ignored) { }
            });
        }
    }

    private static boolean resolveAuthoritativeDark(View bar) {
        Boolean detected = XiaomiHyperMaterial.getDetectedDarkMode(bar);
        if (detected != null) return detected;
        try {
            return (Resources.getSystem().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void glass(View bar) {
        if (bar == null || bar.getWidth() <= 0 || !bar.isAttachedToWindow()) return;
        lastGlassBar = new WeakReference<>(bar);
        ensurePrefsWatcher();
        if (!hyperCallbackRegistered) {
            hyperCallbackRegistered = true;
            XiaomiHyperMaterial.setOnActivatedCallback(CompactBar::refreshHyperGlass);
        }

        SharedPreferences prefs = GlassPrefs.get();
        Integer panel = popupOverBar() ? panelColor : null;
        boolean glassEnabled = prefs.getBoolean(Prefs.GLASS, true);
        boolean barGlassPref = prefs.getBoolean(Prefs.BAR_GLASS, true);
        boolean on = glassEnabled && barGlassPref;
        boolean glassTheme = prefs.getBoolean(Prefs.GLASS_THEME, true);
        boolean opaquePanel = !on && panel != null;
        Drawable bg = bar.getBackground();

        // Always update HyperMaterial BEFORE checking night/coverage so detected theme is fresh.
        if (glassEnabled) {
            XiaomiHyperMaterial.requestUpdate(bar);
        }

        boolean night = resolveAuthoritativeDark(bar);
        syncBarEngine(glassEnabled, glassTheme, night, on, opaquePanel);

        int themeColor = night ? THEME_DARK : THEME_LIGHT;
        int color;
        if ((glassEnabled && on && glassTheme) || (!on && glassTheme)) {
            color = themeColor;
            plainColor = themeColor;
        } else {
            if (bg instanceof GlassLayer layer) color = layer.color;
            else if (bg instanceof MiGlassBarMarker marker) color = marker.color;
            else if (bg instanceof PanelColor borrowed) color = borrowed.original;
            else if (bg instanceof ColorDrawable solid) color = solid.getColor();
            else {
                Integer sampled = shownColor(bg);
                color = sampled != null ? sampled : (plainColor != null ? plainColor : themeColor);
            }
            // Reject white-toast or vivid-button glitches on dark keyboards in ALL modes.
            boolean badColor = (night && (Color.luminance(color | 0xFF000000) > 0.5f || !matchesTheme(color, true)))
                    || ((glassEnabled || glassTheme) && (vivid(color) || !matchesTheme(color, night)));
            if (badColor) {
                color = (plainColor != null && matchesTheme(plainColor, night)) ? plainColor : themeColor;
            } else {
                plainColor = color;
            }
        }

        if (opaquePanel) {
            int safePanel = (night && Color.luminance(panel | 0xFF000000) > 0.5f) ? themeColor : panel;
            if (!(bg instanceof PanelColor shown) || shown.getColor() != safePanel) {
                bar.setBackground(new PanelColor(safePanel, color));
            }
            return;
        }

        if (!on) {
            restoreWrapperBackgrounds(bar);
            if (bg instanceof GlassLayer layer) {
                layer.release();
                bar.setBackground(new ColorDrawable(color));
            } else if (bg instanceof MiGlassBarMarker || bg instanceof PanelColor
                    || (bg instanceof ColorDrawable solid && solid.getColor() != color)
                    || bg == null) {
                bar.setBackground(new ColorDrawable(color));
            }
            return;
        }

        // Ensure hidden API access BEFORE calling View.getViewRootImpl().
        ensureHiddenApi();
        Object currentRoot = viewRoot(bar);
        if (currentRoot == null) return;
        watchBlur(bar);
        clearWrapperBackgrounds(bar);

        if (XiaomiHyperMaterial.isCoveringBar(bar)) {
            // Single-piece decorView HyperMaterial backdrop covers keyboard + bar seamlessly;
            // keep the bar itself completely transparent (capsule-free icons only).
            boolean foreignBg = bg != null && !(bg instanceof MiGlassBarMarker)
                    && !(bg instanceof GlassLayer) && !(bg instanceof PanelColor);
            if (bg instanceof GlassLayer layer) {
                layer.release();
            }
            if (!(bg instanceof MiGlassBarMarker marker) || !marker.sameRoot(currentRoot)
                    || marker.color != color) {
                bar.setBackground(new MiGlassBarMarker(color, currentRoot));
            }
            if (foreignBg) {
                try { XiaomiBarEngine.refreshBarState(); } catch (Throwable ignored) { }
            }
            return;
        }

        int blurStrength = Math.max(0, Math.min(100, parse(prefs.getString(Prefs.GLASS_BLUR, "20"), 20)));
        int opacityPct = Math.max(0, Math.min(100, prefs.getInt(Prefs.GLASS_OPACITY, 40)));
        int radius = XiaomiHyperMaterial.computeBlurRadiusPx(bar.getContext(), blurStrength);
        boolean blurOn = !blurBroken && radius > 0 && systemBlur;
        int tint = XiaomiHyperMaterial.computeBackdropTintColor(night, opacityPct, blurOn);

        if (blurBroken || !blurOn) {
            if (bg instanceof GlassLayer layer) {
                layer.release();
            }
            if (!(bg instanceof ColorDrawable cd) || bg instanceof MiGlassBarMarker
                    || bg instanceof PanelColor || cd.getColor() != tint) {
                bar.setBackground(new ColorDrawable(tint));
            }
            return;
        }

        if (bg instanceof GlassLayer layer && layer.sameRoot(currentRoot)) {
            layer.update(color, tint, radius, true);
            bar.invalidate();
            return;
        }

        try {
            Method create = createBlurMethod;
            if (create == null || create.getDeclaringClass() != currentRoot.getClass()) {
                create = currentRoot.getClass().getDeclaredMethod("createBackgroundBlurDrawable");
                create.setAccessible(true);
                createBlurMethod = create;
            }
            Drawable blur = (Drawable) create.invoke(currentRoot);
            if (blur == null) {
                bar.setBackground(new ColorDrawable(
                        XiaomiHyperMaterial.computeBackdropTintColor(night, opacityPct, false)));
                return;
            }
            ensureBlurMethods(blur);
            if (blurSetRadiusMethod != null) blurSetRadiusMethod.invoke(blur, radius);
            if (blurSetVisibleMethod != null) blurSetVisibleMethod.invoke(blur, true, false);
            bar.setBackground(new GlassLayer(blur, tint, color, radius, true, currentRoot));
            bar.postOnAnimation(() -> {
                if (bar.isAttachedToWindow()) bar.invalidate();
            });
        } catch (Throwable failure) {
            if (failure instanceof NoSuchMethodException || failure instanceof NoSuchFieldException) {
                blurBroken = true;
            }
            Log.w(XGboardModule.TAG, "bar glass unavailable: " + failure);
            bar.setBackground(new ColorDrawable(
                    XiaomiHyperMaterial.computeBackdropTintColor(night, opacityPct, false)));
        }
    }

    private static void ensureHiddenApi() {
        if (hiddenApiReady) return;
        hiddenApiReady = true;
        try {
            HiddenApiBypass.addHiddenApiExemptions("L");
        } catch (Throwable ignored) { }
    }

    private static void ensureBlurMethods(Drawable blur) {
        if (blur == null) return;
        if (blurSetRadiusMethod == null) {
            try {
                Method m = blur.getClass().getDeclaredMethod("setBlurRadius", int.class);
                m.setAccessible(true);
                blurSetRadiusMethod = m;
            } catch (Throwable ignored) { }
        }
        if (blurSetVisibleMethod == null) {
            try {
                Method m = blur.getClass().getDeclaredMethod("setVisible", boolean.class, boolean.class);
                m.setAccessible(true);
                blurSetVisibleMethod = m;
            } catch (Throwable ignored) { }
        }
    }

    private static void clearWrapperBackgrounds(View bar) {
        if (bar.getElevation() != 0f) bar.setElevation(0f);
        ViewParent p = bar.getParent();
        for (int depth = 0; p instanceof View v && depth < 6; depth++) {
            if (v instanceof LinearLayout && v.getId() == android.R.id.content) break;
            if (v.getElevation() != 0f) v.setElevation(0f);
            Drawable bg = v.getBackground();
            if (bg != null) {
                if (v.getTag(WRAPPER_BG_TAG) == null) v.setTag(WRAPPER_BG_TAG, bg);
                v.setBackground(null);
            }
            if (v.getParent() instanceof LinearLayout panel
                    && panel.findViewById(android.R.id.inputArea) != null) {
                break;
            }
            p = v.getParent();
        }
    }

    private static void restoreWrapperBackgrounds(View bar) {
        ViewParent p = bar.getParent();
        for (int depth = 0; p instanceof View v && depth < 6; depth++) {
            if (v.getTag(WRAPPER_BG_TAG) instanceof Drawable orig) {
                v.setTag(WRAPPER_BG_TAG, null);
                if (v.getBackground() == null) v.setBackground(orig);
            }
            if (v.getParent() instanceof LinearLayout panel
                    && panel.findViewById(android.R.id.inputArea) != null) {
                break;
            }
            p = v.getParent();
        }
    }

    private static boolean vivid(int c) {
        int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
        return Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) > 40;
    }

    private static boolean matchesTheme(int c, boolean night) {
        int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
        int luma = (r * 299 + g * 587 + b * 114) / 1000;
        return night ? luma < 140 : luma > 110;
    }

    private static Object viewRoot(View view) {
        ensureHiddenApi();
        try {
            Method m = viewRootMethod;
            if (m == null) {
                m = View.class.getDeclaredMethod("getViewRootImpl");
                m.setAccessible(true);
                viewRootMethod = m;
            }
            return m.invoke(view);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void watchBlur(View bar) {
        if (blurWatched || bar == null || Build.VERSION.SDK_INT < 31) return;
        blurWatched = true;
        try {
            WindowManager wm = bar.getContext().getSystemService(WindowManager.class);
            if (wm == null) return;
            systemBlur = wm.isCrossWindowBlurEnabled();
            wm.addCrossWindowBlurEnabledListener(enabled -> {
                if (systemBlur != enabled) {
                    systemBlur = enabled;
                    refreshBar();
                }
            });
        } catch (Throwable t) {
            Log.w(XGboardModule.TAG, "blur state unavailable: " + t);
        }
    }

    private static int parse(String value, int def) {
        if (value == null) return def;
        try { return Integer.parseInt(value.trim()); } catch (Throwable t) { return def; }
    }

    // ---- Drawables ----

    private static final class PanelColor extends ColorDrawable {
        int original;
        private final boolean built;

        PanelColor(int color, int original) {
            super(color);
            this.original = original;
            built = true;
        }

        @Override public void setColor(int color) {
            if (built) original = color;
            else super.setColor(color);
        }
    }

    /** Transparent marker on the bar when XiaomiHyperMaterial renders the single-piece backdrop. */
    private static final class MiGlassBarMarker extends ColorDrawable {
        int color;
        private final WeakReference<Object> rootRef;
        private final boolean built;

        MiGlassBarMarker(int color, Object root) {
            super(0);
            this.color = color;
            this.rootRef = new WeakReference<>(root);
            built = true;
        }

        boolean sameRoot(Object root) {
            Object held = rootRef.get();
            return held != null && held == root;
        }

        @Override public void setColor(int nextColor) {
            if (built) {
                boolean night = resolveAuthoritativeDark(liveBar.get());
                if (night && (Color.luminance(nextColor | 0xFF000000) > 0.5f || !matchesTheme(nextColor, true))) {
                    try { XiaomiBarEngine.refreshBarState(); } catch (Throwable ignored) { }
                    return;
                }
                this.color = nextColor;
                refreshBar();
            } else {
                super.setColor(nextColor);
            }
        }

        @Override public void draw(Canvas canvas) {
            // Single-piece XiaomiHyperMaterial backdrop already draws behind the bar.
        }
    }

    /** Fallback blur + airy tint layer when XiaomiHyperMaterial is not covering the bar. */
    private static final class GlassLayer extends LayerDrawable {
        final Drawable blur;
        final ColorDrawable tint;
        int color;
        int radius;
        private final WeakReference<Object> rootRef;
        private boolean blurVisible;
        private boolean blurDrawBroken;

        GlassLayer(Drawable blur, int tintColor, int original, int radius, boolean blurVisible, Object root) {
            super(new Drawable[]{blur, new ColorDrawable(tintColor)});
            this.blur = blur;
            this.tint = (ColorDrawable) getDrawable(1);
            this.color = original;
            this.radius = radius;
            this.blurVisible = blurVisible;
            this.rootRef = new WeakReference<>(root);
        }

        boolean sameRoot(Object root) {
            Object held = rootRef.get();
            return held != null && held == root;
        }

        void update(int original, int tintColor, int nextRadius, boolean visible) {
            this.color = original;
            if (tint.getColor() != tintColor) tint.setColor(tintColor);
            ensureBlurMethods(blur);
            if (this.radius != nextRadius && blurSetRadiusMethod != null) {
                try {
                    blurSetRadiusMethod.invoke(blur, Math.max(0, nextRadius));
                    this.radius = nextRadius;
                } catch (Throwable ignored) { }
            }
            if (this.blurVisible != visible && blurSetVisibleMethod != null) {
                this.blurVisible = visible;
                try { blurSetVisibleMethod.invoke(blur, visible, false); } catch (Throwable ignored) { }
            }
            invalidateSelf();
        }

        void release() {
            this.blurVisible = false;
            ensureBlurMethods(blur);
            if (blurSetVisibleMethod != null) {
                try { blurSetVisibleMethod.invoke(blur, false, false); } catch (Throwable ignored) { }
            }
        }

        @Override public void draw(Canvas canvas) {
            if (blurVisible && !blurDrawBroken && blur != null && canvas.isHardwareAccelerated()) {
                int save = canvas.save();
                try {
                    blur.draw(canvas);
                } catch (Throwable t) {
                    blurDrawBroken = true;
                } finally {
                    canvas.restoreToCount(save);
                }
            }
            tint.draw(canvas);
        }
    }

    // ---- Voice Pill Overlay Guard (Layout-Safe) ----

    private static void keepOverlaysAboveBar(ViewGroup area) {
        if (!(area.getParent() instanceof LinearLayout panel)) return;
        if (!(panel.getParent() instanceof ViewGroup content)) return;
        int barHeight = area.getVisibility() == View.VISIBLE ? area.getHeight() : 0;
        if (barHeight <= 0) return;
        View input = panel.findViewById(android.R.id.inputArea);
        if (!(input instanceof ViewGroup inputArea) || inputArea == area
                || inputArea.getVisibility() != View.VISIBLE) {
            return;
        }
        int h = inputArea.getHeight();
        int baseMin = inputArea.getTag(INPUT_MIN_KEY) instanceof Integer saved
                ? saved : inputArea.getMinimumHeight();
        inputArea.setTag(INPUT_MIN_KEY, baseMin);
        boolean wasPill = Boolean.TRUE.equals(inputArea.getTag(PILL_ACTIVE_KEY));
        boolean pill = false;
        if (h > 0 && inputArea.isShown()) {
            int natural = wasPill ? Math.max(0, h - barHeight) : h;
            int enterLimit = barHeight * 2;
            int exitLimit = barHeight * 3;
            pill = wasPill ? (natural > 0 && natural < exitLimit) : (natural > 0 && natural < enterLimit);
        }
        inputArea.setTag(PILL_ACTIVE_KEY, pill);
        int wantMin = pill
                ? Math.max(baseMin, (wasPill ? Math.max(0, h - barHeight) : h) + barHeight)
                : baseMin;
        boolean inLayout = area.isInLayout() || inputArea.isInLayout();
        if (Math.abs(inputArea.getMinimumHeight() - wantMin) > 2) {
            if (inLayout) {
                final int targetMin = wantMin;
                inputArea.post(() -> {
                    if (Math.abs(inputArea.getMinimumHeight() - targetMin) > 2) {
                        inputArea.setMinimumHeight(targetMin);
                    }
                });
            } else {
                inputArea.setMinimumHeight(wantMin);
            }
        }
        for (int i = 0; i < content.getChildCount(); i++) {
            View child = content.getChildAt(i);
            if (child == panel || !(child instanceof ViewGroup)) continue;
            int base = child.getTag(OVERLAY_PAD_KEY) instanceof Integer saved
                    ? saved : child.getPaddingBottom();
            child.setTag(OVERLAY_PAD_KEY, base);
            boolean canLift = pill && child.getHeight() > barHeight * 2;
            int want = base + (canLift ? barHeight : 0);
            if (child.getPaddingBottom() != want) {
                if (inLayout || child.isInLayout()) {
                    final int targetPad = want;
                    child.post(() -> {
                        if (child.getPaddingBottom() != targetPad) {
                            child.setPadding(child.getPaddingLeft(), child.getPaddingTop(),
                                    child.getPaddingRight(), targetPad);
                        }
                    });
                } else {
                    child.setPadding(child.getPaddingLeft(), child.getPaddingTop(),
                            child.getPaddingRight(), want);
                }
            }
        }
    }

    private static boolean setTop(View view, int top) {
        if (!(view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) || mlp.topMargin == top) {
            return false;
        }
        mlp.topMargin = top;
        view.setLayoutParams(mlp);
        return true;
    }

    private static final Map<String, Integer> IDS = new ConcurrentHashMap<>();

    private static int id(Resources res, String pkg, String type, String name) {
        String key = pkg + ':' + type + '/' + name;
        Integer id = IDS.get(key);
        if (id == null) {
            id = res.getIdentifier(name, type, pkg);
            IDS.put(key, id);
        }
        return id;
    }

    private static View find(View root, Resources res, String pkg, String name) {
        int id = id(res, pkg, "id", name);
        return id == 0 ? null : root.findViewById(id);
    }

    private static int dimen(Resources res, String pkg, String name) {
        try {
            int id = id(res, pkg, "dimen", name);
            return id == 0 ? 0 : res.getDimensionPixelSize(id);
        } catch (Throwable ignored) {
            return 0;
        }
    }
}

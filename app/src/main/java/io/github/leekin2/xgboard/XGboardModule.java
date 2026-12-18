package io.github.leekin2.xgboard;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.inputmethodservice.InputMethodService;
import android.util.Log;
import android.view.Window;
import dev.jason.gboardpatches.extension.flagsettings.GboardFlagRuntimeContext;
import io.github.leekin2.xgboard.xiaomi.XiaomiClipboardEngine;
import io.github.leekin2.xgboard.xiaomi.XiaomiHyperMaterial;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;

/**
 * LSPosed entry. Coordinates:
 * - Pure-Java HyperOS bar & clipboard engine (io.github.leekin2.xgboard.xiaomi),
 * - Single-owner keyboard glass (XiaomiHyperMaterial with lazy glass.dex fallback),
 * - Gboard extras (hidden flags, voice/dictation, gestures), and
 * - Optional secondary clipboard group engine only when explicitly needed.
 * Any failure leaves the target app stock.
 */
public final class XGboardModule extends XposedModule {
    static final String TAG = "XGboard";
    static final String GBOARD = "com.google.android.inputmethod.latin";
    static final String GBOARD_SERVICE = "com.android.inputmethod.latin.LatinIME";
    private static final String PHRASE = "com.miui.phrase";
    private static final String MILINK = "com.milink.service";
    private static final String SETTINGS = "com.android.settings";
    private static final String ANDROID_PKG = "android";

    private volatile boolean systemServer;
    private volatile String processName;
    private volatile XposedModuleInterface.ModuleLoadedParam loadedParam;
    private volatile ClipFixEngine engine;
    private volatile boolean clipFixLoadFailed;
    private volatile SharedPreferences prefs;
    private volatile boolean prefsErrorLogged;
    private volatile GboardExtras extras;
    // 暂时搁置本地 LLM 语音润色，改由 xgboard-doubao 接管语音输入
    // private volatile VoicePolishHook voicePolish;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        loadedParam = param;
        systemServer = param.isSystemServer();
        processName = param.getProcessName();
        if (systemServer) {
            // Remote preferences and ClipFixEngine are never used in system_server.
            return;
        }
        ensurePrefs();
    }

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        try {
            XiaomiClipboardEngine.installSystemServer(this, param.getClassLoader());
        } catch (Throwable f) {
            error("bar engine system_server", f);
        }
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (systemServer || !param.isFirstPackage()) return;
        String pkg = param.getPackageName();
        if (!shouldRunClipFix(pkg)) return;
        ClipFixEngine e = ensureClipFixEngine();
        if (e != null) {
            try {
                e.onPackageLoaded(param);
            } catch (Throwable f) {
                error("engine " + pkg, f);
            }
            if (GBOARD.equals(pkg) && isGboardMainProcess() && isClipboardGroupFilterEnabled()) {
                try {
                    EngineLocale.install(this, ClipFixEngine.class.getClassLoader());
                } catch (Throwable f) {
                    error("locale hooks unavailable", f);
                }
            }
        }
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (systemServer || !param.isFirstPackage()) return;
        SharedPreferences currentPrefs = ensurePrefs();
        String pkg = param.getPackageName();
        ClipFixEngine e = engine;
        if (e != null && shouldRunClipFix(pkg)) {
            try {
                e.onPackageReady(param);
            } catch (Throwable f) {
                error("engine ready " + pkg, f);
            }
        }
        if (KashiBridge.enabled(currentPrefs)) {
            try {
                if (PHRASE.equals(pkg)) {
                    KashiBridge.installPhrase(this, param.getClassLoader());
                } else if (SETTINGS.equals(pkg)) {
                    KashiBridge.installSettings(this, param.getClassLoader());
                } else if (MILINK.equals(pkg)) {
                    XiaomiClipboardEngine.installMilink(this, param.getClassLoader());
                }
            } catch (Throwable failure) {
                error("bar engine " + pkg, failure);
            }
        }
        if (!GBOARD.equals(pkg)) return;
        // Skip Gboard side processes (e.g. :train): keyboard UI, flags and dictation live in the main process.
        if (!isGboardMainProcess()) return;
        ClassLoader loader = param.getClassLoader();
        try {
            installGlass(loader);
            info("glass hooks ready");
        } catch (Throwable failure) {
            error("glass unavailable", failure);
        }
        if (KashiBridge.enabled(currentPrefs)) {
            try {
                KashiBridge.installKeyboard(
                        this,
                        flag(Prefs.COMPACT_BAR, true),
                        flag(Prefs.GLASS, true),
                        flag(Prefs.GLASS_THEME, true),
                        flag(Prefs.BAR_GLASS, true));
            } catch (Throwable failure) {
                error("bar engine unavailable", failure);
            }
        }
        // Always install CompactBar hooks in the Gboard main process so live preference toggles
        // and nav-padding / insets stability guards remain active regardless of startup flags.
        try {
            new CompactBar.Hooks(this, flag(Prefs.COMPACT_BAR, true)).install(loader);
        } catch (Throwable failure) {
            error("compact bar unavailable", failure);
        }
        // Install GboardExtras last so cold DexKit scans never delay bar or glass hooks.
        try {
            GboardExtras ex = new GboardExtras(this, currentPrefs);
            extras = ex;
            ex.install(loader, param.getApplicationInfo());
        } catch (Throwable failure) {
            error("extras unavailable", failure);
        }
        // 暂时搁置本地 LLM 语音润色，改由 xgboard-doubao 接管语音输入
        /*
        try {
            VoicePolishHook vp = new VoicePolishHook(this, currentPrefs);
            voicePolish = vp;
            vp.install(loader, param.getApplicationInfo());
        } catch (Throwable failure) {
            error("voice polish unavailable", failure);
        }
        */
    }

    private SharedPreferences ensurePrefs() {
        if (systemServer) return null;
        SharedPreferences p = prefs;
        if (p != null) {
            if (!GlassPrefs.isAttached()) GlassPrefs.attach(p);
            return p;
        }
        try {
            p = getRemotePreferences(Prefs.GROUP);
            if (p != null) {
                prefs = p;
                GlassPrefs.attach(p);
            }
        } catch (Throwable failure) {
            if (!prefsErrorLogged) {
                prefsErrorLogged = true;
                error("settings unavailable; defaults used", failure);
            }
        }
        return p;
    }

    private ClipFixEngine ensureClipFixEngine() {
        ClipFixEngine e = engine;
        if (e != null || clipFixLoadFailed) return e;
        synchronized (this) {
            e = engine;
            if (e != null || clipFixLoadFailed) return e;
            try {
                e = ClipFixEngine.load(this);
                XposedModuleInterface.ModuleLoadedParam lp = loadedParam;
                if (lp != null) e.onModuleLoaded(lp);
                engine = e;
            } catch (Throwable failure) {
                clipFixLoadFailed = true;
                error("clipboard engine unavailable", failure);
            }
            return engine;
        }
    }

    private boolean isGboardMainProcess() {
        String proc = processName;
        if (proc == null || proc.isEmpty()) {
            try { proc = android.app.Application.getProcessName(); } catch (Throwable ignored) { }
        }
        return GBOARD.equals(proc);
    }

    private boolean isClipboardGroupFilterEnabled() {
        try {
            SharedPreferences clip = getRemotePreferences(ClipFixEngine.GROUP);
            return clip != null && clip.getBoolean("clipboard_group_filter", false);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Strict process/package gate for the secondary clipboard engine:
     * - Never runs in system_server (android), com.android.settings, or Gboard side processes.
     * - While the built-in bar engine is enabled, never runs in com.miui.phrase or com.milink.service,
     *   and runs in the Gboard main process only when clipboard_group_filter is enabled.
     */
    private boolean shouldRunClipFix(String pkg) {
        if (systemServer || pkg == null || ANDROID_PKG.equals(pkg) || SETTINGS.equals(pkg)) {
            return false;
        }
        boolean barOn = KashiBridge.enabled(ensurePrefs());
        if (PHRASE.equals(pkg) || MILINK.equals(pkg)) {
            return !barOn;
        }
        if (GBOARD.equals(pkg)) {
            if (!isGboardMainProcess()) return false;
            return !barOn || isClipboardGroupFilterEnabled();
        }
        return false;
    }

    private boolean flag(String key, boolean def) {
        SharedPreferences p = ensurePrefs();
        try { return p == null ? def : p.getBoolean(key, def); } catch (Throwable t) { return def; }
    }

    private static Window windowOf(InputMethodService ime) {
        if (ime == null) return null;
        try {
            Dialog dlg = ime.getWindow();
            return dlg != null ? dlg.getWindow() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void installGlass(ClassLoader loader) throws Exception {
        GlassRuntime glass = GlassRuntime.load(this);
        Class<?> service = Class.forName(GBOARD_SERVICE, false, loader);
        Method configure = service.getMethod("onConfigureWindow", Window.class, boolean.class, boolean.class);
        Method shown = service.getMethod("onWindowShown");
        Method hidden = service.getMethod("onWindowHidden");

        hook(configure, chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (service.isInstance(self) && self instanceof InputMethodService ime) {
                prepare(ime);
                GboardExtras ex = extras;
                if (ex != null) ex.attachIme(ime);
                // VoicePolishHook vp = voicePolish;
                // if (vp != null) vp.attachIme(ime);
                Window win = (Window) chain.getArg(0);
                boolean isFullscreen = Boolean.TRUE.equals(chain.getArg(1));
                boolean isCandidatesOnly = Boolean.TRUE.equals(chain.getArg(2));
                boolean excluded = isFullscreen || isCandidatesOnly;
                Runnable fallback = () -> {
                    try { glass.afterConfigureWindow(win, isFullscreen, isCandidatesOnly); }
                    catch (Throwable ignored) { }
                };
                boolean handled = XiaomiHyperMaterial.onConfigureWindow(ime, win, excluded, fallback);
                if (handled) {
                    if (win != null && glass.isActiveFor(win)) {
                        glass.disable(win);
                    }
                } else {
                    glass.afterConfigureWindow(win, isFullscreen, isCandidatesOnly);
                }
            }
            return result;
        });

        hook(shown, chain -> {
            Object self = chain.getThisObject();
            if (service.isInstance(self) && self instanceof InputMethodService ime) {
                prepare(ime);
            }
            Object result = chain.proceed();
            if (service.isInstance(self) && self instanceof InputMethodService ime) {
                GboardExtras ex = extras;
                if (ex != null) ex.onWindowShown(ime);
                // VoicePolishHook vp = voicePolish;
                // if (vp != null) vp.attachIme(ime);
                Window win = windowOf(ime);
                if (win != null) {
                    Runnable fallback = () -> {
                        try { glass.onWindowShown(ime); } catch (Throwable ignored) { }
                    };
                    boolean handled = XiaomiHyperMaterial.onWindowShown(ime, win, fallback);
                    if (handled) {
                        if (glass.isActiveFor(win)) {
                            glass.disable(win);
                        }
                    } else {
                        glass.onWindowShown(ime);
                    }
                }
            }
            return result;
        });

        hook(hidden, chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (service.isInstance(self) && self instanceof InputMethodService ime) {
                GboardExtras ex = extras;
                if (ex != null) ex.onWindowHidden();
                // VoicePolishHook vp = voicePolish;
                // if (vp != null) vp.onWindowHidden();
                Window win = windowOf(ime);
                if (win != null) {
                    XiaomiHyperMaterial.onWindowHidden(win);
                    if (glass.isActiveFor(win)) {
                        glass.onWindowHidden(ime);
                    }
                }
            }
            return result;
        });
    }

    private void prepare(InputMethodService ime) {
        ensurePrefs();
        GboardFlagRuntimeContext.attach(ime);
        if (flag(Prefs.GLASS, true) && flag(Prefs.GLASS_THEME, true)) {
            GlassSetup.ensure(ime);
        }
    }

    void hook(Executable method, XposedInterface.Hooker hooker) {
        method.setAccessible(true);
        hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(hooker);
    }

    void info(String message) {
        Log.i(TAG, message);
        try { log(Log.INFO, TAG, message); } catch (Throwable ignored) { }
    }

    void error(String message, Throwable failure) {
        Log.e(TAG, message, failure);
        try { log(Log.ERROR, TAG, message + ": " + failure); } catch (Throwable ignored) { }
    }
}

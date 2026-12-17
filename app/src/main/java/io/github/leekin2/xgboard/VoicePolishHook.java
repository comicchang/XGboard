package io.github.leekin2.xgboard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Gboard 原生语音停麦后自动 AI 整理 Hook（libxposed API 100 透明旁路观察器）。
 *
 * <p>不替换 Gboard 原生识别器，仅在停麦防抖（350ms）后提取本次新增整段文本，
 * 经 {@link VoicePolishProvider} 委托本机端侧小模型整理并原子就地替换；
 * 开关关闭、无权限、服务不可用或超时一律静默跳过、保留原文，且绝不记录任何明文。
 */
final class VoicePolishHook {

    static final String ACTION_VISIBILITY_PING = "io.github.leekin2.xgboard.ACTION_VOICE_POLISH_PING";

    private static final String FACILITATOR_CANDIDATE = "kki";
    private static final int SNAPSHOT_BEFORE_CHARS = 4000;
    private static final long DEBOUNCE_MS = 350L;
    private static final long FALLBACK_STOP_DELAY_MS = 1600L;
    private static final int MIN_CHARS = 8;
    private static final int MAX_CHARS = 2000;

    private final XGboardModule module;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "xgboard-voice-polish");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger sessionSeq = new AtomicInteger(0);

    private volatile InputMethodService imeService;
    private volatile Context appContext;
    private volatile boolean pingReceiverRegistered;
    private volatile String currentEditorKey = "";
    private volatile VoiceSession activeSession;
    private volatile Runnable pendingDebounceTask;
    private volatile Runnable pendingFallbackStopTask;
    private volatile int pendingRewriteSessionId = 0;

    VoicePolishHook(XGboardModule module, SharedPreferences prefs) {
        this.module = module;
        this.prefs = prefs;
    }

    void attachIme(InputMethodService ime) {
        if (ime == null) return;
        this.imeService = ime;
        if (this.appContext == null) {
            try {
                this.appContext = ime.getApplicationContext();
            } catch (Throwable ignored) { }
        }
        ensurePingReceiver();
        try {
            String newKey = editorKey(ime.getCurrentInputEditorInfo());
            if (!newKey.equals(currentEditorKey)) {
                currentEditorKey = newKey;
                invalidatePendingTasks();
            }
        } catch (Throwable ignored) { }
    }

    void onWindowHidden() {
        invalidatePendingTasks();
    }

    void install(ClassLoader loader) {
        if (loader == null) return;
        hookStartInput();
        VoiceBinding binding = resolveVoiceBinding(loader);
        if (binding == null) {
            module.info("voice polish: facilitator signature not found; skipped");
            return;
        }
        try {
            module.hook(binding.getRecognizerMethod, chain -> {
                Object realRecog = chain.proceed();
                if (realRecog == null) return null;
                if (Proxy.isProxyClass(realRecog.getClass())
                        && Proxy.getInvocationHandler(realRecog) instanceof RecognizerObserverHandler) {
                    return realRecog;
                }
                return Proxy.newProxyInstance(
                        loader,
                        new Class<?>[]{binding.recognizerInterface},
                        new RecognizerObserverHandler(loader, binding, realRecog));
            });
            module.info("voice polish: observer hooked on "
                    + binding.facilitatorClass.getName() + "." + binding.getRecognizerMethod.getName());
        } catch (Throwable t) {
            module.error("voice polish hook failed", t);
        }
    }

    private void hookStartInput() {
        try {
            Method m = InputMethodService.class.getDeclaredMethod(
                    "onStartInput", EditorInfo.class, boolean.class);
            module.hook(m, chain -> {
                Object res = chain.proceed();
                Object self = chain.getThisObject();
                if (self instanceof InputMethodService ime) {
                    imeService = ime;
                    if (appContext == null) {
                        try { appContext = ime.getApplicationContext(); } catch (Throwable ignored) { }
                    }
                    ensurePingReceiver();
                }
                Object arg0 = chain.getArg(0);
                String newKey = arg0 instanceof EditorInfo ei ? editorKey(ei) : "";
                if (!newKey.equals(currentEditorKey)) {
                    currentEditorKey = newKey;
                    invalidatePendingTasks();
                }
                return res;
            });
        } catch (Throwable ignored) { }
    }

    private boolean isEnabled() {
        try {
            return prefs == null || prefs.getBoolean(Prefs.VOICE_POLISH, true);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private final class RecognizerObserverHandler implements InvocationHandler {
        private final ClassLoader loader;
        private final VoiceBinding binding;
        private final Object target;

        RecognizerObserverHandler(ClassLoader loader, VoiceBinding binding, Object target) {
            this.loader = loader;
            this.binding = binding;
            this.target = target;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            try {
                if (method.equals(binding.recogStartMethod) && args != null && args.length == 3) {
                    VoiceSession s = beginVoiceSession();
                    Object wrappedCb = wrapCallback(loader, binding, args[2], s);
                    return invokeTarget(method, new Object[]{args[0], args[1], wrappedCb});
                }
                if (method.equals(binding.recogRetryBatchMethod) && args != null && args.length == 4) {
                    VoiceSession s = beginVoiceSession();
                    Object wrappedCb = wrapCallback(loader, binding, args[3], s);
                    return invokeTarget(method, new Object[]{args[0], args[1], args[2], wrappedCb});
                }
                if (method.equals(binding.recogStopListeningMethod)) {
                    VoiceSession s = activeSession;
                    if (s != null) scheduleFallbackStop(s);
                } else if (method.equals(binding.recogStopRecognitionMethod)
                        || method.equals(binding.recogShutdownMethod)) {
                    VoiceSession s = activeSession;
                    if (s != null) onVoiceRecognitionStopped(s, "recog_stop");
                }
            } catch (Throwable t) {
                module.error("voice polish observer", t);
            }
            return invokeTarget(method, args);
        }

        private Object invokeTarget(Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException ite) {
                throw ite.getTargetException();
            }
        }
    }

    private Object wrapCallback(
            ClassLoader loader, VoiceBinding binding, Object realCb, VoiceSession session) {
        if (realCb == null || binding.callbackInterface == null) return realCb;
        return Proxy.newProxyInstance(
                loader,
                new Class<?>[]{binding.callbackInterface},
                (proxy, method, args) -> {
                    try {
                        if (method.equals(binding.cbOnTranscription)) {
                            session.sawTranscription = true;
                            if (session.stopDispatched && !session.captureDispatched) {
                                // 停麦后若仍有尾包转写抵达，顺延防抖窗口确保捕获完整末句
                                schedulePostStopDebounce(session, "late_tx");
                            }
                        } else if (method.equals(binding.cbOnStopListening)) {
                            scheduleFallbackStop(session);
                        } else if (method.equals(binding.cbOnStopRecognition)) {
                            onVoiceRecognitionStopped(session, "cb_stop");
                        }
                    } catch (Throwable ignored) { }
                    try {
                        return method.invoke(realCb, args);
                    } catch (InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
    }

    private static final class VoiceSession {
        final int id;
        final String editorKey;
        volatile String baselineBeforeCursor;
        volatile boolean sawTranscription;
        volatile boolean stopDispatched;
        volatile boolean captureDispatched;

        VoiceSession(int id, String editorKey, String baselineBeforeCursor) {
            this.id = id;
            this.editorKey = editorKey;
            this.baselineBeforeCursor = baselineBeforeCursor;
        }
    }

    private VoiceSession beginVoiceSession() {
        invalidatePendingTasks();
        int id = sessionSeq.incrementAndGet();
        String edKey = currentEditorKey();
        String baseline = snapshotBeforeCursor();
        VoiceSession session = new VoiceSession(id, edKey, baseline);
        activeSession = session;
        if (baseline == null && Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> {
                if (activeSession == session && !session.sawTranscription
                        && session.baselineBeforeCursor == null) {
                    session.baselineBeforeCursor = snapshotBeforeCursor();
                }
            });
        }
        return session;
    }

    private void scheduleFallbackStop(VoiceSession session) {
        cancelFallbackStop();
        Runnable task = () -> {
            if (activeSession == session && !session.stopDispatched) {
                onVoiceRecognitionStopped(session, "fallback_stop");
            }
        };
        pendingFallbackStopTask = task;
        mainHandler.postDelayed(task, FALLBACK_STOP_DELAY_MS);
    }

    private void onVoiceRecognitionStopped(VoiceSession session, String trigger) {
        if (session == null || session.stopDispatched) return;
        session.stopDispatched = true;
        cancelFallbackStop();
        if (!isEnabled()) return;
        schedulePostStopDebounce(session, trigger);
    }

    private void schedulePostStopDebounce(VoiceSession session, String trigger) {
        cancelDebounceTask();
        Runnable task = () -> runPostStopCapture(session, trigger);
        pendingDebounceTask = task;
        mainHandler.postDelayed(task, DEBOUNCE_MS);
    }

    private void runPostStopCapture(VoiceSession session, String trigger) {
        if (activeSession != session || session.captureDispatched || !isEnabled()) return;
        if (!session.editorKey.equals(currentEditorKey())) return;
        session.captureDispatched = true;

        InputConnection ic = currentInputConnection();
        if (ic == null) return;
        try { ic.finishComposingText(); } catch (Throwable ignored) { }

        String currentBefore = readBeforeCursor(ic);
        VoiceUtteranceTracker.UtteranceSnapshot snap = VoiceUtteranceTracker.extractUtterance(
                session.baselineBeforeCursor, currentBefore, MIN_CHARS, MAX_CHARS);
        if (snap == null) return;

        final int reqId = session.id;
        pendingRewriteSessionId = reqId;
        module.info("voice polish: dispatch session=" + reqId + " trigger=" + trigger
                + " rawLen=" + snap.utterance.length());

        worker.execute(() -> {
            TaiyiVoiceRewriter.Result res = callRewriteProvider(snap.utterance);
            if (!res.isOk()) {
                // 无权限或不可用时静默跳过，原文不动
                module.info("voice polish: silent_skip session=" + reqId
                        + " status=" + res.status.name() + " reason=" + res.reason
                        + " ms=" + res.latencyMs);
                return;
            }
            String cleaned = VoiceUtteranceTracker.cleanModelOutput(res.text);
            mainHandler.post(() -> applyRewriteOnMainThread(reqId, session, snap, cleaned, res.latencyMs));
        });
    }

    private TaiyiVoiceRewriter.Result callRewriteProvider(String rawText) {
        Context ctx = appContext;
        if (ctx == null && imeService != null) {
            try { ctx = imeService.getApplicationContext(); } catch (Throwable ignored) { }
        }
        if (ctx == null) {
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_UNAVAILABLE, 0L, "no_ctx");
        }
        try {
            Bundle req = new Bundle();
            req.putString(VoicePolishProvider.EXTRA_RAW_TEXT, rawText);
            Bundle resp = ctx.getContentResolver().call(
                    VoicePolishProvider.CONTENT_URI,
                    VoicePolishProvider.METHOD_REWRITE,
                    TaiyiVoiceRewriter.DEFAULT_API,
                    req);
            if (resp != null && resp.containsKey(VoicePolishProvider.EXTRA_STATUS)) {
                String stName = resp.getString(VoicePolishProvider.EXTRA_STATUS, "SKIP_ERROR");
                String reason = resp.getString(VoicePolishProvider.EXTRA_REASON, "");
                long ms = resp.getLong(VoicePolishProvider.EXTRA_LATENCY_MS, 0L);
                String out = resp.getString(VoicePolishProvider.EXTRA_OUT_TEXT, null);
                TaiyiVoiceRewriter.Status st;
                try {
                    st = TaiyiVoiceRewriter.Status.valueOf(stName);
                } catch (Throwable ignored) {
                    st = TaiyiVoiceRewriter.Status.SKIP_ERROR;
                }
                if (st == TaiyiVoiceRewriter.Status.OK && out != null && !out.isEmpty()) {
                    return TaiyiVoiceRewriter.Result.ok(out, ms);
                }
                return TaiyiVoiceRewriter.Result.skip(st, ms, reason);
            }
        } catch (IllegalArgumentException iae) {
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_UNAVAILABLE, 0L, "provider_invisible");
        } catch (Throwable t) {
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_UNAVAILABLE, 0L,
                    "provider_" + t.getClass().getSimpleName());
        }
        return TaiyiVoiceRewriter.Result.skip(
                TaiyiVoiceRewriter.Status.SKIP_UNAVAILABLE, 0L, "empty_provider_resp");
    }

    private void applyRewriteOnMainThread(
            int reqId,
            VoiceSession session,
            VoiceUtteranceTracker.UtteranceSnapshot snap,
            String cleaned,
            long latencyMs) {
        if (pendingRewriteSessionId != reqId) return;
        if (!session.editorKey.equals(currentEditorKey())) return;
        InputConnection ic = currentInputConnection();
        if (ic == null) return;

        String nowBefore = readBeforeCursor(ic);
        if (!VoiceUtteranceTracker.canSafelyReplace(nowBefore, snap, cleaned)) {
            module.info("voice polish: guard_skip session=" + reqId
                    + " rawLen=" + snap.utterance.length() + " outLen=" + cleaned.length());
            return;
        }

        boolean ok = false;
        try {
            ic.beginBatchEdit();
            try {
                ic.finishComposingText();
                if (ic.deleteSurroundingText(snap.deleteCount, 0)) {
                    ok = ic.commitText(cleaned, 1);
                }
            } finally {
                ic.endBatchEdit();
            }
        } catch (Throwable t) {
            module.error("voice polish replace", t);
        }
        pendingRewriteSessionId = 0;
        if (ok) {
            module.info("voice polish: replaced session=" + reqId
                    + " len=" + snap.utterance.length() + "->" + cleaned.length()
                    + " ms=" + latencyMs);
        }
    }

    private void ensurePingReceiver() {
        if (pingReceiverRegistered) return;
        Context ctx = appContext;
        if (ctx == null) return;
        synchronized (this) {
            if (pingReceiverRegistered) return;
            try {
                IntentFilter filter = new IntentFilter(ACTION_VISIBILITY_PING);
                BroadcastReceiver rx = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        // 接收 XGboard 显式握手广播，触发 Android 隐式包可见性建立。
                    }
                };
                if (Build.VERSION.SDK_INT >= 33) {
                    ctx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED);
                } else {
                    ctx.registerReceiver(rx, filter);
                }
                pingReceiverRegistered = true;
            } catch (Throwable ignored) { }
        }
    }

    private void invalidatePendingTasks() {
        pendingRewriteSessionId = 0;
        cancelDebounceTask();
        cancelFallbackStop();
    }

    private void cancelDebounceTask() {
        Runnable r = pendingDebounceTask;
        if (r != null) {
            mainHandler.removeCallbacks(r);
            pendingDebounceTask = null;
        }
    }

    private void cancelFallbackStop() {
        Runnable r = pendingFallbackStopTask;
        if (r != null) {
            mainHandler.removeCallbacks(r);
            pendingFallbackStopTask = null;
        }
    }

    private InputConnection currentInputConnection() {
        InputMethodService ims = imeService;
        if (ims == null) return null;
        try { return ims.getCurrentInputConnection(); } catch (Throwable ignored) { return null; }
    }

    private String currentEditorKey() {
        InputMethodService ims = imeService;
        if (ims != null) {
            try {
                EditorInfo ei = ims.getCurrentInputEditorInfo();
                if (ei != null) return editorKey(ei);
            } catch (Throwable ignored) { }
        }
        return currentEditorKey;
    }

    private static String editorKey(EditorInfo ei) {
        if (ei == null) return "";
        return (ei.packageName == null ? "" : ei.packageName)
                + "#" + ei.fieldId + "#" + ei.inputType
                + "#" + (ei.fieldName == null ? "" : ei.fieldName);
    }

    private String snapshotBeforeCursor() {
        InputConnection ic = currentInputConnection();
        return ic == null ? null : readBeforeCursor(ic);
    }

    private static String readBeforeCursor(InputConnection ic) {
        try {
            CharSequence cs = ic.getTextBeforeCursor(SNAPSHOT_BEFORE_CHARS, 0);
            return cs == null ? "" : cs.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class VoiceBinding {
        Class<?> facilitatorClass;
        Method getRecognizerMethod;
        Class<?> recognizerInterface;
        Method recogStartMethod;
        Method recogRetryBatchMethod;
        Method recogStopListeningMethod;
        Method recogStopRecognitionMethod;
        Method recogShutdownMethod;
        Class<?> callbackInterface;
        Method cbOnStopListening;
        Method cbOnStopRecognition;
        Method cbOnTranscription;
    }

    private static VoiceBinding resolveVoiceBinding(ClassLoader loader) {
        try {
            Class<?> facCls = Class.forName(FACILITATOR_CANDIDATE, false, loader);
            VoiceBinding b = new VoiceBinding();
            b.facilitatorClass = facCls;

            Method startInternal = null;
            for (Method m : facCls.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (!Modifier.isStatic(m.getModifiers())
                        && m.getReturnType() == void.class
                        && pt.length == 3
                        && pt[2].isInterface()) {
                    startInternal = m;
                    break;
                }
            }
            if (startInternal == null) return null;
            Class<?> kmyCls = startInternal.getParameterTypes()[0];
            Class<?> klwCls = startInternal.getParameterTypes()[1];
            Class<?> kmqCls = startInternal.getParameterTypes()[2];
            b.callbackInterface = kmqCls;

            for (Method m : facCls.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 1 && pt[0] == kmyCls && m.getReturnType().isInterface()) {
                    b.getRecognizerMethod = m;
                    b.recognizerInterface = m.getReturnType();
                    break;
                }
            }
            if (b.getRecognizerMethod == null || b.recognizerInterface == null) return null;

            for (Method m : b.recognizerInterface.getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 3 && pt[0] == kmyCls && pt[1] == klwCls && pt[2] == kmqCls) {
                    b.recogStartMethod = m;
                } else if (pt.length == 4 && pt[0] == byte[].class
                        && pt[1] == kmyCls && pt[2] == klwCls && pt[3] == kmqCls) {
                    b.recogRetryBatchMethod = m;
                } else if (pt.length == 1 && m.getReturnType() == void.class) {
                    b.recogStopListeningMethod = m;
                } else if (pt.length == 0 && m.getReturnType() == void.class) {
                    if ("h".equals(m.getName())) {
                        b.recogStopRecognitionMethod = m;
                    } else if ("e".equals(m.getName())) {
                        b.recogShutdownMethod = m;
                    }
                }
            }
            if (b.recogStartMethod == null) return null;

            b.cbOnStopListening = findNoArg(kmqCls, "h");
            b.cbOnStopRecognition = findNoArg(kmqCls, "i");
            for (Method m : kmqCls.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 1 && "j".equals(m.getName())) {
                    b.cbOnTranscription = m;
                }
            }
            return b.cbOnStopRecognition != null ? b : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findNoArg(Class<?> cls, String name) {
        try { return cls.getDeclaredMethod(name); } catch (Throwable ignored) { return null; }
    }
}

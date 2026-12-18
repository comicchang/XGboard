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

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Gboard 语音 AI 整理 Hook（libxposed API 100，支持 Rambler 后端直替 + 经典语音旁路整理双模式）。
 *
 * <ul>
 *   <li><b>Rambler 模式（{@code kmy.n == true}，优先替代）</b>：
 *     <ol>
 *       <li>在 {@code getRecognizerMethod} 之前将 {@code kmy.n} 置 {@code false}，让工厂直接返回
 *           {@code NewS3Recognizer}；</li>
 *       <li>在 {@code recogStart} 将传给 {@code NewS3Recognizer} 的 {@code kmy.n} 克隆置 {@code false}
 *           （完整保留构造器外 {@code a:InputStream}），让 Gboard 仅走纯流式 S3 ASR，跳过 Google 云端 Jetson；</li>
 *       <li>停麦后经 {@link VoicePolishProvider}（带独立调用方超时看门狗）调用所选上游整理；
 *           若关闭开关、开启逐字模式、或上游不可用/超时，自动回落原始 ASR 文本；</li>
 *       <li>提交前在 {@link RamblerSessionState} 原子锁内再次校验未取消、未切换输入框、光标前文未被用户
 *           快打逗号/编辑，并按原生 {@code JetsonLiteRecognizer.m} 封装 {@code Laaks;(Laakw; + Laakv;)}
 *           交回 {@code AgenticDictationTextEditor} 上屏与 {@code RamblerUndoStateMachine} 一键撤销。</li>
 *     </ol>
 *   </li>
 *   <li><b>经典流式模式（{@code kmy.n == false}）</b>：零 Proxy 旁路观察，停麦防抖后提取原文并原子替换；</li>
 *   <li>开关关闭或 prefs 不可用时 fail-closed（100% 透传）；绝不记录任何明文或异常 message。</li>
 * </ul>
 */
final class VoicePolishHook {

    static final String ACTION_VISIBILITY_PING = "io.github.leekin2.xgboard.ACTION_VOICE_POLISH_PING";

    private static final String FACILITATOR_CANDIDATE = "kki";
    private static final int SNAPSHOT_BEFORE_CHARS = 4000;
    private static final int SNAPSHOT_AFTER_CHARS = 4000;
    private static final long DEBOUNCE_MS = 350L;
    private static final long FALLBACK_STOP_DELAY_MS = 1600L;
    private static final long RAMBLER_ASR_WAIT_MS = 20000L;
    private static final long PROVIDER_CALL_TIMEOUT_MS = 16000L;

    private final XGboardModule module;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** Rambler 终态与经典观察器使用独立单线程执行器，避免经典超时排队阻塞 Rambler 送出终态回调。 */
    private final ExecutorService ramblerWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "xgboard-vp-rambler");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService legacyWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "xgboard-vp-legacy");
        t.setDaemon(true);
        return t;
    });
    /** 独立有界 Binder/Provider 调用池（上限 2 线程），防止连续超时累积阻塞线程，同时隔离主 worker。 */
    private final ExecutorService providerCallPool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "xgboard-vp-rpc");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger sessionSeq = new AtomicInteger(0);
    private final Set<Method> hookedMethods = ConcurrentHashMap.newKeySet();
    private final Map<Object, VoiceSession> callbackSessions =
            Collections.synchronizedMap(new WeakHashMap<>());

    private volatile InputMethodService imeService;
    private volatile Context appContext;
    private volatile boolean pingReceiverRegistered;
    private volatile boolean prefsListenerRegistered;
    private volatile boolean imeWindowVisible = true;
    private volatile String currentEditorKey = "";
    private volatile VoiceSession activeSession;
    private volatile RamblerSessionState activeRamblerSession;
    private volatile RamblerProtoBridge ramblerBridge;
    private volatile VoiceBinding activeBinding;
    private volatile Runnable pendingDebounceTask;
    private volatile Runnable pendingFallbackStopTask;
    private volatile Runnable pendingRamblerDeadlineTask;
    private volatile int pendingRewriteSessionId = 0;

    private final SharedPreferences.OnSharedPreferenceChangeListener prefsListener =
            (p, key) -> {
                if ((key == null || Prefs.VOICE_POLISH.equals(key)) && !isEnabled()) {
                    mainHandler.post(this::onFeatureDisabled);
                }
            };

    VoicePolishHook(XGboardModule module, SharedPreferences prefs) {
        this.module = module;
        this.prefs = prefs;
    }

    private void ensurePrefsListener() {
        if (prefsListenerRegistered) return;
        SharedPreferences p = livePrefs();
        if (p == null) return;
        synchronized (this) {
            if (prefsListenerRegistered) return;
            try {
                p.registerOnSharedPreferenceChangeListener(prefsListener);
                prefsListenerRegistered = true;
            } catch (Throwable ignored) { }
        }
    }

    /** 开关关闭时立刻取消全部待执行任务与活跃 Rambler 会话；执行前复核开关，防关闭后迅速重开误杀新会话。 */
    private void onFeatureDisabled() {
        if (isEnabled()) return;
        invalidatePendingTasks();
    }

    void attachIme(InputMethodService ime) {
        if (ime == null) return;
        this.imeService = ime;
        this.imeWindowVisible = true;
        ensurePrefsListener();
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
        this.imeWindowVisible = false;
        invalidatePendingTasks();
    }

    void install(ClassLoader loader) {
        if (loader == null) return;
        ensurePrefsListener();
        hookStartInput();
        VoiceBinding binding = resolveVoiceBinding(loader);
        if (binding == null) {
            module.info("voice polish: facilitator signature not found; skipped");
            return;
        }
        this.activeBinding = binding;
        this.ramblerBridge = RamblerProtoBridge.resolve(binding.kmyClass, binding.aaksClass);
        try {
            module.hook(binding.getRecognizerMethod, chain -> {
                // 在工厂分流前把 Jetson 请求的 kmy.n 置 false，确保工厂始终返回 NewS3Recognizer（不选 JetsonLite）
                Object arg0 = chain.getArg(0);
                Object realRecog;
                RamblerProtoBridge rb = ramblerBridge;
                if (isEnabled() && rb != null && rb.isJetsonRequest(arg0)) {
                    Object plainKmy = null;
                    try {
                        plainKmy = rb.cloneAsPlainAsr(arg0);
                    } catch (Throwable t) {
                        logErrClass("voice polish[rambler] factory clone", t);
                    }
                    if (plainKmy != null) {
                        Object[] newArgs = chain.getArgs().toArray();
                        newArgs[0] = plainKmy;
                        realRecog = chain.proceed(newArgs);
                    } else {
                        realRecog = chain.proceed();
                    }
                } else {
                    realRecog = chain.proceed();
                }
                // 无条件挂载识别器 hook，实际拦截由调用时 isEnabled() 门控，防止启动关闭→运行中打开复用旧识别器失效
                if (realRecog != null) {
                    ensureRecognizerHooked(realRecog.getClass(), binding);
                }
                return realRecog;
            });
            module.info("voice polish: observer hooked on "
                    + binding.facilitatorClass.getName() + "." + binding.getRecognizerMethod.getName()
                    + " ramblerReplace=" + (ramblerBridge != null));
        } catch (Throwable t) {
            logErrClass("voice polish hook failed", t);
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

    private SharedPreferences livePrefs() {
        return prefs != null ? prefs : GlassPrefs.remote;
    }

    /**
     * 偏好不可用或读取异常时 fail-closed（返回 false），防止用户关闭后仍误触发拦截或外发请求。
     */
    private boolean isEnabled() {
        try {
            SharedPreferences p = livePrefs();
            return p != null && p.getBoolean(Prefs.VOICE_POLISH, true);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isVerbatimEnabled() {
        try {
            SharedPreferences p = livePrefs();
            return p != null && p.getBoolean(Prefs.RAMBLER_VERBATIM, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 按具体 Method 去重安装 hook，防止中途局部失败后重试造成同一方法重复挂钩。 */
    private boolean hookMethodOnce(Method m, io.github.libxposed.api.XposedInterface.Hooker hooker) {
        if (m == null || !hookedMethods.add(m)) return false;
        try {
            module.hook(m, hooker);
            return true;
        } catch (Throwable t) {
            hookedMethods.remove(m);
            throw t;
        }
    }

    /**
     * 直接 hook 具体识别器实现类，不返回 Proxy；按 Method 去重，防止局部异常重试导致双 hook。
     */
    private void ensureRecognizerHooked(Class<?> recogCls, VoiceBinding binding) {
        if (recogCls == null) return;
        try {
            boolean startAdded = hookConcreteStart(recogCls, binding.recogStartMethod, 0, 2, false, binding);
            hookConcreteStart(recogCls, binding.recogRetryBatchMethod, 1, 3, true, binding);
            if (binding.recogStopListeningMethod != null) {
                Method m = findConcreteMethod(recogCls, binding.recogStopListeningMethod);
                hookMethodOnce(m, chain -> {
                    Object res = chain.proceed();
                    Object thisRecog = chain.getThisObject();
                    RamblerSessionState rs = activeRamblerSession;
                    if (rs != null && rs.matchesRecognizer(thisRecog)) {
                        if (!isEnabled()) {
                            cancelRamblerSession(rs, binding);
                        } else if (!rs.isFinishDispatched() && !rs.isCancelled() && !rs.isStopDelivered()) {
                            scheduleRamblerDeadline(rs, binding, rs.getAttemptSeq());
                        }
                    } else if (rs == null && isEnabled()) {
                        VoiceSession s = activeSession;
                        if (s != null) scheduleFallbackStop(s);
                    }
                    return res;
                });
            }
            for (Method ifaceStop : new Method[]{
                    binding.recogStopRecognitionMethod, binding.recogShutdownMethod}) {
                if (ifaceStop == null) continue;
                Method m = findConcreteMethod(recogCls, ifaceStop);
                hookMethodOnce(m, chain -> {
                    Object res = chain.proceed();
                    Object thisRecog = chain.getThisObject();
                    RamblerSessionState rs = activeRamblerSession;
                    if (rs != null && rs.matchesRecognizer(thisRecog)) {
                        // 仅按 recognizer 实例精确匹配归属会话，绝不跨会话误杀；
                        // 实证 Lknt 自身不调 h()/e()，正常完成时需先收到 realCb.i() 才会释放，
                        // 因此在 stopDelivered==false 期间收到 h()/e() 均为显式取消，即使 worker 已派发也必须立即取消防幽灵提交。
                        if (!rs.isStopDelivered()) {
                            cancelRamblerSession(rs, binding);
                        }
                    } else if (rs == null && isEnabled()) {
                        VoiceSession s = activeSession;
                        if (s != null) onVoiceRecognitionStopped(s, "recog_stop");
                    }
                    return res;
                });
            }
            if (startAdded) {
                module.info("voice polish: recognizer observed on " + recogCls.getName());
            }
        } catch (Throwable t) {
            logErrClass("voice polish recognizer hook", t);
        }
    }

    private boolean hookConcreteStart(
            Class<?> recogCls,
            Method ifaceMethod,
            int kmyArgIndex,
            int cbArgIndex,
            boolean isRetry,
            VoiceBinding binding) {
        if (ifaceMethod == null) return false;
        Method m = findConcreteMethod(recogCls, ifaceMethod);
        if (m == null) return false;
        return hookMethodOnce(m, chain -> {
            if (!isEnabled()) {
                // 总开关关闭后启动新语音前清理可能残留的旧会话与延迟任务，确保 100% 透传零跨会话干扰
                invalidatePendingTasks();
                return chain.proceed();
            }
            Object thisRecog = chain.getThisObject();
            Object kmy = chain.getArg(kmyArgIndex);
            Object realCb = chain.getArg(cbArgIndex);
            RamblerProtoBridge rb = ramblerBridge;
            boolean jetsonReq = isJetsonRequest(binding, rb, kmy);
            if (jetsonReq) {
                // 1) 工厂已按 plainKmy(n=false) 选出 NewS3Recognizer：无论准备是否成功，
                //    都必须先确保传给 NewS3Recognizer 的 kmy.n == false，绝不把 n=true 回落给它。
                Object[] replacementArgs = null;
                RamblerSessionState preparedRs = null;
                boolean createdFresh = false;
                try {
                    Object plainKmy = downgradeJetsonParam(binding, rb, kmy);
                    if (plainKmy != null && rb != null && realCb != null) {
                        RamblerProtoBridge.SurroundingSnapshot snap = rb.readSurroundingSnapshot(kmy);
                        boolean directOnly = (snap == null || snap.hasSelection);
                        RamblerSessionState prev = activeRamblerSession;
                        preparedRs = beginOrAttachRamblerSession(isRetry, snap, directOnly, realCb, thisRecog);
                        createdFresh = (preparedRs != prev);
                        int attempt = preparedRs.getAttemptSeq();
                        Object proxyCb = createRamblerCallbackProxy(binding, rb, preparedRs, attempt);
                        replacementArgs = chain.getArgs().toArray();
                        replacementArgs[kmyArgIndex] = plainKmy;
                        replacementArgs[cbArgIndex] = proxyCb;
                        module.info("voice polish[rambler]: intercept session=" + preparedRs.id
                                + " attempt=" + attempt + " retry=" + isRetry + " directOnly=" + directOnly
                                + " recog=" + recogCls.getName());
                    } else if (plainKmy != null && plainKmy != kmy) {
                        replacementArgs = chain.getArgs().toArray();
                        replacementArgs[kmyArgIndex] = plainKmy;
                    }
                } catch (Throwable t) {
                    logErrClass("voice polish[rambler] prepare", t);
                    if (createdFresh && preparedRs != null) {
                        // proxy 尚未交给识别器，静默作废状态但不向 realCb 投递多余 stop，避免干扰下方回退启动
                        cancelRamblerSessionSilently(preparedRs);
                    }
                    replacementArgs = null;
                }
                // 2) chain.proceed 绝不放在可回退再次 proceed 的 catch 中，保证恰好启动一次识别器
                if (replacementArgs != null) {
                    return chain.proceed(replacementArgs);
                }
                if (activeRamblerSession != null && activeRamblerSession != preparedRs) {
                    cancelRamblerSession(activeRamblerSession, binding);
                } else if (activeRamblerSession == preparedRs) {
                    cancelRamblerSessionSilently(preparedRs);
                }
                activeSession = null;
                Object fallbackPlain = downgradeJetsonParam(binding, rb, kmy);
                if (fallbackPlain != kmy) {
                    Object[] downgraded = chain.getArgs().toArray();
                    downgraded[kmyArgIndex] = fallbackPlain;
                    return chain.proceed(downgraded);
                }
                return chain.proceed();
            }

            // 仅非 Jetson 经典语音路径走零 Proxy 旁路观察；先显式取消任何残留 Rambler 会话防迟到双提交
            cancelRamblerSession(activeRamblerSession, binding);
            if (binding.kmyIsJetsonField == null && rb == null) {
                activeSession = null;
                return chain.proceed();
            }
            try {
                VoiceSession s = beginVoiceSession();
                if (realCb != null) {
                    ensureCallbackHooked(realCb.getClass(), binding);
                    callbackSessions.put(realCb, s);
                }
            } catch (Throwable t) {
                logErrClass("voice polish start observe", t);
            }
            return chain.proceed();
        });
    }

    /** 优先克隆 plainKmy(n=false)；克隆失败时就地将 kmy.n 置 false，确保绝不把 n=true 交给已选出的 NewS3Recognizer。 */
    private Object downgradeJetsonParam(VoiceBinding binding, RamblerProtoBridge rb, Object kmy) {
        if (kmy == null) return null;
        if (rb != null) {
            try {
                return rb.cloneAsPlainAsr(kmy);
            } catch (Throwable t) {
                logErrClass("voice polish[rambler] clone", t);
            }
        }
        if (binding != null && binding.kmyIsJetsonField != null) {
            try {
                binding.kmyIsJetsonField.setBoolean(kmy, false);
            } catch (Throwable t) {
                logErrClass("voice polish[rambler] downgrade flag", t);
            }
        }
        return kmy;
    }

    private static boolean isJetsonRequest(VoiceBinding binding, RamblerProtoBridge rb, Object kmy) {
        if (rb != null) return rb.isJetsonRequest(kmy);
        if (kmy == null || binding == null || binding.kmyIsJetsonField == null) return false;
        try {
            return binding.kmyIsJetsonField.getBoolean(kmy);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private RamblerSessionState beginOrAttachRamblerSession(
            boolean isRetry,
            RamblerProtoBridge.SurroundingSnapshot snap,
            boolean directCommitOnly,
            Object realCb,
            Object recognizer) {
        String edKey = currentEditorKey();
        String before;
        String after;
        boolean verifiableCtx;
        if (snap != null) {
            before = snap.beforeCursor;
            after = snap.afterCursor;
            verifiableCtx = true;
        } else {
            String icBefore = snapshotBeforeCursor();
            String icAfter = snapshotAfterCursor();
            verifiableCtx = (icBefore != null && icAfter != null);
            before = icBefore != null ? icBefore : "";
            after = icAfter != null ? icAfter : "";
        }
        if (isRetry) {
            RamblerSessionState existing = activeRamblerSession;
            if (existing != null && existing.tryAttachRetry(realCb, edKey, before, after, directCommitOnly)) {
                existing.bindRecognizer(recognizer);
                return existing;
            }
        }
        // 若旧会话与新启动复用同一个 realCb，静默封死旧会话，避免异步 post 旧 i() 误杀新会话
        RamblerSessionState oldRs = activeRamblerSession;
        if (oldRs != null && oldRs.getRealCb() == realCb) {
            cancelRamblerSessionSilently(oldRs);
        }
        invalidatePendingTasks();
        activeSession = null;
        int id = sessionSeq.incrementAndGet();
        boolean hasInitSel = snap != null && snap.hasSelection;
        String initSelText = snap != null ? snap.selectedText : "";
        RamblerSessionState rs = new RamblerSessionState(
                id, edKey, realCb, before, after, directCommitOnly, verifiableCtx, hasInitSel, initSelText);
        rs.bindRecognizer(recognizer);
        activeRamblerSession = rs;
        return rs;
    }

    private Object createRamblerCallbackProxy(
            VoiceBinding binding, RamblerProtoBridge rb, RamblerSessionState rs, int myAttempt) {
        ClassLoader cl = binding.callbackInterface.getClassLoader();
        return Proxy.newProxyInstance(
                cl,
                new Class<?>[]{binding.callbackInterface},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        String n = method.getName();
                        if ("equals".equals(n)) return proxy == (args != null && args.length > 0 ? args[0] : null);
                        if ("hashCode".equals(n)) return System.identityHashCode(proxy);
                        if ("toString".equals(n)) return "XGboardRamblerCb#" + rs.id + "@" + myAttempt;
                    }
                    // 校验重试代次，彻底隔离旧识别器迟到回调污染新重试会话
                    if (!rs.isCurrentAttempt(myAttempt)) {
                        return null;
                    }
                    // 总开关关闭后立即停止拦截与提交，按取消安全收尾
                    if (!isEnabled()) {
                        cancelRamblerSession(rs, binding);
                        return null;
                    }
                    Object targetCb = rs.getRealCb();

                    if (method.equals(binding.cbOnTranscription)) {
                        if (rs.isCancelled() || rs.isStopDelivered() || rs.isFinishDispatched()
                                || rs.isErroredNoTranscript()
                                || args == null || args.length == 0) {
                            return null;
                        }
                        if (rs.isNativeFallback()) {
                            return invokeCallback(method, targetCb, args);
                        }
                        RamblerProtoBridge.AsrExtraction ext = rb.extractAsr(args[0]);
                        if (!ext.ok) {
                            // 仅在尚未缓存任何前段转写时允许切原生直透，避免已吞前段被永久丢弃
                            if (!rs.hasTranscript()) {
                                rs.markNativeFallback();
                                return invokeCallback(method, targetCb, args);
                            }
                            return null;
                        }
                        rs.onAsrSegments(ext.finalText, ext.interimText, args[0]);
                        return null;
                    }

                    if (method.equals(binding.cbOnStopListening)) {
                        if (rs.isCancelled() || rs.isStopDelivered() || rs.isFinishDispatched()) {
                            return null;
                        }
                        if (!rs.isNativeFallback() && !rs.isErroredNoTranscript()) {
                            scheduleRamblerDeadline(rs, binding, myAttempt);
                        }
                        return invokeCallback(method, targetCb, args);
                    }

                    if (method.equals(binding.cbOnStopRecognition)) {
                        if (rs.isNativeFallback() || rs.isErroredNoTranscript()) {
                            if (activeRamblerSession == rs) {
                                cancelRamblerDeadline();
                                activeRamblerSession = null;
                            }
                            rs.deliverStopOnlyOnce(() -> invokeStopSafe(binding.cbOnStopRecognition, targetCb));
                            return null;
                        }
                        finishRamblerSession(rs, binding, rb, "asr_stop");
                        return null;
                    }

                    if (binding.cbOnError != null && method.equals(binding.cbOnError)) {
                        if (rs.isCancelled() || rs.isStopDelivered() || rs.isFinishDispatched()) {
                            return null;
                        }
                        if (!rs.isNativeFallback() && rs.hasTranscript()) {
                            finishRamblerSession(rs, binding, rb, "asr_err_salvage");
                            return null;
                        }
                        // 无转写错误：锁定错误态防止旧 proxy 迟到复活，透传错误回调，后续 stop 仅送达一次
                        rs.markErroredNoTranscript();
                        if (activeRamblerSession == rs) {
                            cancelRamblerDeadline();
                            activeRamblerSession = null;
                        }
                        return invokeCallback(method, targetCb, args);
                    }

                    return invokeCallback(method, targetCb, args);
                });
    }

    private static Object invokeCallback(Method m, Object target, Object[] args) throws Throwable {
        if (m == null || target == null) return null;
        try {
            return m.invoke(target, args);
        } catch (InvocationTargetException ite) {
            throw ite.getTargetException();
        }
    }

    private void invokeStopSafe(Method cbOnStopRecognition, Object targetCb) {
        if (cbOnStopRecognition == null || targetCb == null) return;
        try {
            cbOnStopRecognition.invoke(targetCb);
        } catch (Throwable t) {
            logErrClass("voice polish[rambler] stop", t);
        }
    }

    private void scheduleRamblerDeadline(RamblerSessionState rs, VoiceBinding binding, int attempt) {
        cancelRamblerDeadline();
        RamblerProtoBridge rb = ramblerBridge;
        if (rs == null || rb == null) return;
        Runnable task = () -> {
            if (activeRamblerSession != rs || !rs.isCurrentAttempt(attempt) || rs.isCancelled()) {
                return;
            }
            if (!isEnabled() || !rs.hasTranscript()) {
                cancelRamblerSession(rs, binding);
            } else {
                finishRamblerSession(rs, binding, rb, "stop_deadline");
            }
        };
        pendingRamblerDeadlineTask = task;
        mainHandler.postDelayed(task, RAMBLER_ASR_WAIT_MS);
    }

    private void cancelRamblerDeadline() {
        Runnable r = pendingRamblerDeadlineTask;
        if (r != null) {
            mainHandler.removeCallbacks(r);
            pendingRamblerDeadlineTask = null;
        }
    }

    private void cancelRamblerSession(RamblerSessionState rs, VoiceBinding binding) {
        if (rs == null) return;
        if (activeRamblerSession == rs) {
            cancelRamblerDeadline();
            activeRamblerSession = null;
        }
        if (rs.cancelAndClaimStop() && binding != null) {
            Object cb = rs.getRealCb();
            mainHandler.post(() -> {
                RamblerSessionState cur = activeRamblerSession;
                if (cur != null && cur != rs && cur.getRealCb() == cb) {
                    return;
                }
                invokeStopSafe(binding.cbOnStopRecognition, cb);
            });
        }
    }

    private void cancelRamblerSessionSilently(RamblerSessionState rs) {
        if (rs == null) return;
        if (activeRamblerSession == rs) {
            cancelRamblerDeadline();
            activeRamblerSession = null;
        }
        rs.cancelSilently();
    }

    private void finishRamblerSession(
            RamblerSessionState rs, VoiceBinding binding, RamblerProtoBridge rb, String trigger) {
        // 一旦已有 worker 或取消流程占锁，直接 return，绝不提前送出 stop 阻断正常提交
        if (rs == null || !rs.tryClaimFinish()) {
            return;
        }
        cancelRamblerDeadline();
        String rawText = rs.buildRawTranscript();
        if (rawText.trim().isEmpty()) {
            if (activeRamblerSession == rs) activeRamblerSession = null;
            Object cb = rs.getRealCb();
            rs.deliverStopOnlyOnce(() -> mainHandler.post(
                    () -> invokeStopSafe(binding.cbOnStopRecognition, cb)));
            return;
        }
        module.info("voice polish[rambler]: dispatch session=" + rs.id
                + " trigger=" + trigger + " rawLen=" + rawText.length());

        ramblerWorker.execute(() -> {
            String outputText = rawText;
            long latencyMs = 0L;
            boolean polished = false;
            try {
                if (isEnabled() && !isVerbatimEnabled() && !rs.isCancelled()) {
                    TaiyiVoiceRewriter.Result res = callRewriteProviderWithWatchdog(rawText);
                    latencyMs = res.latencyMs;
                    if (res.isOk() && isEnabled() && !isVerbatimEnabled()) {
                        String cleaned = VoiceUtteranceTracker.cleanModelOutput(res.text);
                        if (!cleaned.isEmpty()) {
                            outputText = cleaned;
                            polished = true;
                        }
                    } else if (!res.isOk()) {
                        module.info("voice polish[rambler]: fallback_raw session=" + rs.id
                                + " status=" + res.status.name() + " reason=" + res.reason
                                + " ms=" + res.latencyMs);
                    }
                }
            } catch (Throwable t) {
                logErrClass("voice polish[rambler] worker", t);
            }

            final String finalOutput = outputText;
            final boolean wasPolished = polished;
            final long finalMs = latencyMs;
            mainHandler.post(() -> deliverRamblerTerminalOnMain(
                    rs, binding, rb, rawText, finalOutput, wasPolished, finalMs));
        });
    }

    private void deliverRamblerTerminalOnMain(
            RamblerSessionState rs,
            VoiceBinding binding,
            RamblerProtoBridge rb,
            String rawText,
            String outputText,
            boolean wasPolished,
            long latencyMs) {
        if (activeRamblerSession == rs) activeRamblerSession = null;
        // 若在润色期间已被取消或已送达 stop，绝不构造 proto 或提交幽灵文本
        if (rs.isCancelled() || rs.isStopDelivered()) {
            return;
        }
        Object targetCb = rs.getRealCb();
        // 总开关已关闭时绝不再构造 proto 或上屏，仅送一次 stop 收尾
        if (!isEnabled()) {
            rs.deliverStopOnlyOnce(() -> invokeStopSafe(binding.cbOnStopRecognition, targetCb));
            return;
        }

        // 1. 逐字模式回落原文；切换输入框时跳过提交
        String textToCommit = (wasPolished && isVerbatimEnabled()) ? rawText : outputText;
        String liveEditor = currentEditorKey();
        if (!rs.editorKey.equals(liveEditor)) {
            module.info("voice polish[rambler]: editor_changed_skip session=" + rs.id);
            rs.deliverStopOnlyOnce(() -> invokeStopSafe(binding.cbOnStopRecognition, targetCb));
            return;
        }

        // 2. 同输入框内判断能否安全使用 INTENT_EDIT_HISTORY 全文 diff：
        //    必须同时校验无选区、beforeCursor 与 afterCursor 均未被编辑；
        //    否则仅在明确安全（无选区纯追加如快打逗号，或 directOnly 保持原选区/无选区）时才降级 commitText，
        //    绝不覆盖用户新选区或在移走的光标处错位插入。
        InputConnection ic = currentInputConnection();
        String liveBefore = ic == null ? null : readBeforeCursor(ic);
        String liveAfter = ic == null ? null : readAfterCursor(ic);
        CharSequence liveSelected = ic == null ? null : readSelectedText(ic);
        boolean hasLiveSel = liveSelected != null && liveSelected.length() > 0;
        boolean canUseFullDraft = !rs.directCommitOnly
                && ic != null
                && !hasLiveSel
                && VoiceUtteranceTracker.isSurroundingStillIntact(
                        rs.beforeCursor, liveBefore, SNAPSHOT_BEFORE_CHARS)
                && VoiceUtteranceTracker.isAfterCursorStillIntact(
                        rs.afterCursor, liveAfter, SNAPSHOT_AFTER_CHARS);

        Object protoPayload = null;
        if (canUseFullDraft) {
            String fullDraft = VoiceUtteranceTracker.stitchSurroundingText(
                    rs.beforeCursor, rs.afterCursor, textToCommit);
            try {
                protoPayload = rb.buildJetsonFinalTranscription(fullDraft);
            } catch (Throwable t) {
                logErrClass("voice polish[rambler] build proto", t);
                protoPayload = null;
            }
        }
        final Object finalPayload = protoPayload;
        final String fallbackText = textToCommit;
        final boolean directFallbackMode = (finalPayload == null);

        rs.commitAndStopAtomically(
                () -> {
                    boolean delivered = false;
                    boolean protoAttempted = false;
                    try {
                        if (finalPayload != null) {
                            protoAttempted = true;
                            try {
                                binding.cbOnTranscription.invoke(targetCb, finalPayload);
                                delivered = true;
                            } catch (Throwable t) {
                                logErrClass("voice polish[rambler] commit", t);
                            }
                        }
                        if (!delivered) {
                            InputConnection fallbackIc = currentInputConnection();
                            boolean safeToFallback = false;
                            if (fallbackIc != null) {
                                String curBefore = readBeforeCursor(fallbackIc);
                                String curAfter = readAfterCursor(fallbackIc);
                                CharSequence curSel = readSelectedText(fallbackIc);
                                boolean curHasSel = curSel != null && curSel.length() > 0;
                                if (protoAttempted) {
                                    // proto 回调中途抛异常：仅确认尚未被写入且无选区时才允许补插，杜绝双上屏
                                    safeToFallback = !curHasSel
                                            && VoiceUtteranceTracker.isSurroundingStillIntact(
                                                    rs.beforeCursor, curBefore, SNAPSHOT_BEFORE_CHARS)
                                            && VoiceUtteranceTracker.isAfterCursorStillIntact(
                                                    rs.afterCursor, curAfter, SNAPSHOT_AFTER_CHARS);
                                } else if (rs.directCommitOnly) {
                                    safeToFallback = VoiceUtteranceTracker.canSafelyDirectCommitWhenDirectOnly(
                                            rs.hasVerifiableContext,
                                            rs.beforeCursor, rs.afterCursor,
                                            curBefore, curAfter,
                                            SNAPSHOT_BEFORE_CHARS, SNAPSHOT_AFTER_CHARS,
                                            rs.hasInitialSelection, rs.initialSelectedText, curSel);
                                } else {
                                    safeToFallback = VoiceUtteranceTracker.canSafelyDirectCommitAfterDrift(
                                            rs.beforeCursor, rs.afterCursor,
                                            curBefore, curAfter, curSel,
                                            SNAPSHOT_BEFORE_CHARS, SNAPSHOT_AFTER_CHARS);
                                }
                            }
                            if (safeToFallback) {
                                try {
                                    delivered = fallbackIc.commitText(fallbackText, 1);
                                } catch (Throwable t) {
                                    logErrClass("voice polish[rambler] direct commit", t);
                                }
                            } else {
                                module.info("voice polish[rambler]: drift_or_selection_skip session=" + rs.id);
                            }
                        }
                        if (delivered) {
                            module.info("voice polish[rambler]: committed session=" + rs.id
                                    + " polished=" + wasPolished
                                    + " direct=" + directFallbackMode
                                    + " len=" + rawText.length() + "->" + fallbackText.length()
                                    + " ms=" + latencyMs);
                        }
                    } catch (Throwable t) {
                        logErrClass("voice polish[rambler] terminal", t);
                    }
                },
                () -> invokeStopSafe(binding.cbOnStopRecognition, targetCb));
    }

    private void ensureCallbackHooked(Class<?> cbCls, VoiceBinding binding) {
        if (cbCls == null) return;
        try {
            boolean anyAdded = false;
            if (binding.cbOnTranscription != null) {
                Method m = findConcreteMethod(cbCls, binding.cbOnTranscription);
                anyAdded |= hookMethodOnce(m, chain -> {
                    Object res = chain.proceed();
                    if (isEnabled()) {
                        VoiceSession s = sessionForCallback(chain.getThisObject());
                        if (s != null && activeSession == s) {
                            s.sawTranscription = true;
                            if (s.stopDispatched && !s.captureDispatched) {
                                schedulePostStopDebounce(s, "late_tx");
                            }
                        }
                    }
                    return res;
                });
            }
            if (binding.cbOnStopListening != null) {
                Method m = findConcreteMethod(cbCls, binding.cbOnStopListening);
                anyAdded |= hookMethodOnce(m, chain -> {
                    Object res = chain.proceed();
                    if (isEnabled()) {
                        VoiceSession s = sessionForCallback(chain.getThisObject());
                        if (s != null && activeSession == s) scheduleFallbackStop(s);
                    }
                    return res;
                });
            }
            if (binding.cbOnStopRecognition != null) {
                Method m = findConcreteMethod(cbCls, binding.cbOnStopRecognition);
                anyAdded |= hookMethodOnce(m, chain -> {
                    Object res = chain.proceed();
                    if (isEnabled()) {
                        VoiceSession s = sessionForCallback(chain.getThisObject());
                        if (s != null && activeSession == s) onVoiceRecognitionStopped(s, "cb_stop");
                    }
                    return res;
                });
            }
            if (anyAdded) {
                module.info("voice polish: callback observed on " + cbCls.getName());
            }
        } catch (Throwable t) {
            logErrClass("voice polish callback hook", t);
        }
    }

    private VoiceSession sessionForCallback(Object cb) {
        return cb != null ? callbackSessions.get(cb) : null;
    }

    private static Method findConcreteMethod(Class<?> implCls, Method ifaceMethod) {
        try {
            Method m = implCls.getMethod(ifaceMethod.getName(), ifaceMethod.getParameterTypes());
            return Modifier.isAbstract(m.getModifiers()) ? null : m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class VoiceSession {
        final int id;
        final String editorKey;
        volatile String baselineBeforeCursor;
        volatile String baselineAfterCursor;
        volatile boolean sawTranscription;
        volatile boolean stopDispatched;
        volatile boolean captureDispatched;

        VoiceSession(int id, String editorKey, String baselineBeforeCursor, String baselineAfterCursor) {
            this.id = id;
            this.editorKey = editorKey;
            this.baselineBeforeCursor = baselineBeforeCursor;
            this.baselineAfterCursor = baselineAfterCursor;
        }
    }

    private VoiceSession beginVoiceSession() {
        invalidatePendingTasks();
        int id = sessionSeq.incrementAndGet();
        String edKey = currentEditorKey();
        String baseline = snapshotBeforeCursor();
        String baselineAfter = snapshotAfterCursor();
        VoiceSession session = new VoiceSession(id, edKey, baseline, baselineAfter);
        activeSession = session;
        if (baseline == null && Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> {
                if (activeSession == session && !session.sawTranscription
                        && session.baselineBeforeCursor == null) {
                    session.baselineBeforeCursor = snapshotBeforeCursor();
                    session.baselineAfterCursor = snapshotAfterCursor();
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
        if (activeSession != session) return;
        cancelDebounceTask();
        Runnable task = () -> runPostStopCapture(session, trigger);
        pendingDebounceTask = task;
        mainHandler.postDelayed(task, DEBOUNCE_MS);
    }

    private void runPostStopCapture(VoiceSession session, String trigger) {
        if (!imeWindowVisible || activeSession != session || session.captureDispatched
                || !isEnabled() || isVerbatimEnabled()) return;
        // 开麦基线不可用时 fail-closed，绝不把整段既有正文当作本次新增语音删除重写
        if (session.baselineBeforeCursor == null) return;
        if (!session.editorKey.equals(currentEditorKey())) return;

        InputConnection ic = currentInputConnection();
        if (ic == null) return;
        CharSequence sel = readSelectedText(ic);
        if (sel != null && sel.length() > 0) return;
        try { ic.finishComposingText(); } catch (Throwable ignored) { }

        String currentBefore = readBeforeCursor(ic);
        VoiceUtteranceTracker.UtteranceSnapshot snap = VoiceUtteranceTracker.extractUtterance(
                session.baselineBeforeCursor, currentBefore, 1, Integer.MAX_VALUE);
        if (snap == null) return;
        session.captureDispatched = true;

        final int reqId = session.id;
        pendingRewriteSessionId = reqId;
        module.info("voice polish: dispatch session=" + reqId + " trigger=" + trigger
                + " rawLen=" + snap.utterance.length());

        legacyWorker.execute(() -> {
            TaiyiVoiceRewriter.Result res = callRewriteProviderWithWatchdog(snap.utterance);
            if (!res.isOk()) {
                module.info("voice polish: silent_skip session=" + reqId
                        + " status=" + res.status.name() + " reason=" + res.reason
                        + " ms=" + res.latencyMs);
                return;
            }
            String cleaned = VoiceUtteranceTracker.cleanModelOutput(res.text);
            if (cleaned.isEmpty()) return;
            mainHandler.post(() -> applyRewriteOnMainThread(reqId, session, snap, cleaned, res.latencyMs));
        });
    }

    /** 带独立调用方超时看门狗的跨进程整理调用，防止 Provider/Binder 卡死阻塞 worker。 */
    private TaiyiVoiceRewriter.Result callRewriteProviderWithWatchdog(String rawText) {
        final long t0 = System.nanoTime();
        Future<TaiyiVoiceRewriter.Result> fut = providerCallPool.submit(
                (Callable<TaiyiVoiceRewriter.Result>) () -> callRewriteProvider(rawText));
        try {
            return fut.get(PROVIDER_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            fut.cancel(true);
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_TIMEOUT,
                    Math.max(0L, (System.nanoTime() - t0) / 1_000_000L),
                    "provider_watchdog_timeout");
        } catch (Throwable t) {
            fut.cancel(true);
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_ERROR,
                    Math.max(0L, (System.nanoTime() - t0) / 1_000_000L),
                    "provider_exec_" + t.getClass().getSimpleName());
        }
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
                    VoicePolishProvider.contentUri(),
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
        if (!imeWindowVisible || !isEnabled() || isVerbatimEnabled() || pendingRewriteSessionId != reqId) return;
        if (!session.editorKey.equals(currentEditorKey())) return;
        InputConnection ic = currentInputConnection();
        if (ic == null) return;

        // 存在选区或光标后文已改动时绝不 deleteSurroundingText/commitText，防止破坏选区或错位替换
        CharSequence sel = readSelectedText(ic);
        if (sel != null && sel.length() > 0) {
            module.info("voice polish: selection_skip session=" + reqId);
            return;
        }
        if (session.baselineAfterCursor != null
                && !VoiceUtteranceTracker.isAfterCursorStillIntact(
                        session.baselineAfterCursor, readAfterCursor(ic), SNAPSHOT_AFTER_CHARS)) {
            module.info("voice polish: after_changed_skip session=" + reqId);
            return;
        }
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
                    try {
                        ok = ic.commitText(cleaned, 1);
                    } catch (Throwable commitErr) {
                        logErrClass("voice polish commit", commitErr);
                        ok = false;
                    }
                    if (!ok) {
                        // 提交返回 false 或抛异常时立刻回滚原文，避免已删正文丢失
                        try {
                            ic.commitText(snap.utterance, 1);
                        } catch (Throwable rollbackErr) {
                            logErrClass("voice polish rollback", rollbackErr);
                        }
                    }
                }
            } finally {
                ic.endBatchEdit();
            }
        } catch (Throwable t) {
            logErrClass("voice polish replace", t);
        }
        pendingRewriteSessionId = 0;
        if (ok) {
            module.info("voice polish: replaced session=" + reqId
                    + " len=" + snap.utterance.length() + "->" + cleaned.length()
                    + " ms=" + latencyMs);
        }
    }

    /** 涉用户输入路径仅记录异常类名，严禁把可能携带用户文本的 Throwable.getMessage() 写入日志。 */
    private void logErrClass(String stage, Throwable t) {
        String cls = t == null ? "null" : t.getClass().getSimpleName();
        module.info(stage + ": err=" + cls);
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
        activeSession = null;
        cancelRamblerSession(activeRamblerSession, activeBinding);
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

    private String snapshotAfterCursor() {
        InputConnection ic = currentInputConnection();
        return ic == null ? null : readAfterCursor(ic);
    }

    private static CharSequence readSelectedText(InputConnection ic) {
        try {
            return ic.getSelectedText(0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readBeforeCursor(InputConnection ic) {
        try {
            CharSequence cs = ic.getTextBeforeCursor(SNAPSHOT_BEFORE_CHARS, 0);
            return cs == null ? "" : cs.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readAfterCursor(InputConnection ic) {
        try {
            CharSequence cs = ic.getTextAfterCursor(SNAPSHOT_AFTER_CHARS, 0);
            return cs == null ? "" : cs.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class VoiceBinding {
        Class<?> facilitatorClass;
        Class<?> kmyClass;
        Field kmyIsJetsonField;
        Class<?> aaksClass;
        Method getRecognizerMethod;
        Class<?> recognizerInterface;
        Method recogStartMethod;
        Method recogRetryBatchMethod;
        Method recogStopListeningMethod;
        Method recogStopRecognitionMethod;
        Method recogShutdownMethod;
        Class<?> callbackInterface;
        Method cbOnError;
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
            b.kmyClass = kmyCls;
            try {
                Field nf = kmyCls.getDeclaredField("n");
                if (nf.getType() == boolean.class) {
                    nf.setAccessible(true);
                    b.kmyIsJetsonField = nf;
                }
            } catch (Throwable ignored) { }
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
                    b.aaksClass = pt[0];
                } else if (pt.length == 1 && "b".equals(m.getName())) {
                    b.cbOnError = m;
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

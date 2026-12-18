package io.github.leekin2.xgboard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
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
 * Gboard 语音 AI 整理 Hook（libxposed API 100，支持 Rambler 后端直替 + 说话实时候选上屏 + 经典语音旁路整理）。
 *
 * <ul>
 *   <li><b>版本无关解析</b>：通过 DexKit + APK 戳缓存定位 {@code SpeechRecognitionFacilitator} 与
 *       {@code VoiceInputManager$RecognizerCallback}，彻底免疫 Gboard 版本更新混淆改名；</li>
 *   <li><b>Rambler 模式（{@code jetsonVoiceInput == true}，豆包同款交互）</b>：
 *     <ol>
 *       <li>在工厂分流前与识别启动前将 {@code jetsonVoiceInput} 置 {@code false}，直走原生流式
 *           {@code NewS3Recognizer}，跳过 Google 云端 Jetson；</li>
 *       <li>说话过程中通过 {@code InputConnection.setComposingText} 在光标处实时流式展示口语候选
 *           （开麦存在选区时保护选区不覆盖）；</li>
 *       <li>停麦确认后保持候选文本可见，经 {@link VoicePolishProvider}（带独立超时看门狗）调用所选上游整理；
 *           整理完成后通过两步自证协议原子替换候选文本为正式润色文本（兼容润色期手快敲逗号/标点，零丢字零重影）；</li>
 *       <li>未展示候选预览的场景保持原 {@code INTENT_EDIT_HISTORY} 原生 diff 上屏与一键撤销；</li>
 *     </ol>
 *   </li>
 *   <li><b>经典流式模式（{@code jetsonVoiceInput == false}）</b>：零 Proxy 旁路观察，停麦防抖后提取原文并原子替换；</li>
 *   <li>开关关闭或 prefs 不可用时 fail-closed（100% 透传）；绝不记录任何明文或异常 message。</li>
 * </ul>
 */
final class VoicePolishHook {

    static final String ACTION_VISIBILITY_PING = "io.github.leekin2.xgboard.ACTION_VOICE_POLISH_PING";

    /** 调试日志开关（默认关闭，严禁正式版本记录任何明文输入或润色结果）。 */
    private static final boolean DEBUG_LOG = false;

    private static final String FACILITATOR_TAG =
            "com/google/android/apps/inputmethod/libs/voiceime/SpeechRecognitionFacilitator";
    private static final String CALLBACK_IMPL_TAG =
            "com/google/android/apps/inputmethod/libs/voiceime/VoiceInputManager$RecognizerCallback";
    private static final String[] FACILITATOR_FALLBACKS = {"kqv", "kki"};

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
        install(loader, null);
    }

    void install(ClassLoader loader, ApplicationInfo app) {
        if (loader == null) return;
        ensurePrefsListener();
        hookStartInput();
        VoiceBinding binding = resolveVoiceBinding(loader, app);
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
                    + " cbStop=" + binding.cbOnStopRecognition.getName()
                    + " cbTx=" + (binding.cbOnTranscription == null ? "null" : binding.cbOnTranscription.getName())
                    + " ramblerReplace=" + (ramblerBridge != null)
                    + (ramblerBridge == null ? " err=" + RamblerProtoBridge.getLastResolveError() : ""));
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
            for (Method ifaceStop : binding.recogCancelMethods) {
                if (ifaceStop == null) continue;
                Method m = findConcreteMethod(recogCls, ifaceStop);
                hookMethodOnce(m, chain -> {
                    Object res = chain.proceed();
                    Object thisRecog = chain.getThisObject();
                    RamblerSessionState rs = activeRamblerSession;
                    if (rs != null && rs.matchesRecognizer(thisRecog)) {
                        // 仅按 recognizer 实例精确匹配归属会话，绝不跨会话误杀；
                        // 在 stopDelivered==false 期间收到 stopRecognition/shutdown 均为显式取消，即使 worker 已派发也立刻取消。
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
        // 若旧会话与新启动复用同一个 realCb，静默封死旧会话，避免异步 post 旧 stop 误杀新会话
        RamblerSessionState oldRs = activeRamblerSession;
        if (oldRs != null && oldRs.getRealCb() == realCb) {
            clearPreviewOnMainSafe(oldRs);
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
                        if (DEBUG_LOG) {
                            module.info("voice polish[dbg]: tx session=" + rs.id
                                    + " items=" + rb.debugDescribeAaks(args[0])
                                    + " extF=\"" + ext.finalText + "\" extI=\"" + ext.interimText
                                    + "\" merged=\"" + rs.buildRawTranscript() + "\"");
                        }
                        // 说话中实时候选上屏（有初始选区时保护用户选区，等确认后一次性替换）
                        if (!rs.hasInitialSelection && rs.hasTranscript()) {
                            mainHandler.post(() -> updateLiveComposingPreviewOnMain(rs));
                        }
                        return null;
                    }

                    if (binding.cbOnStopListeningMethods.contains(method)) {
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
                        // 无转写错误：锁定错误态防止旧 proxy 迟到复活，清理预览，透传错误回调
                        rs.markErroredNoTranscript();
                        clearPreviewOnMainSafe(rs);
                        if (activeRamblerSession == rs) {
                            cancelRamblerDeadline();
                            activeRamblerSession = null;
                        }
                        return invokeCallback(method, targetCb, args);
                    }

                    return invokeCallback(method, targetCb, args);
                });
    }

    /**
     * 主线程实时刷新光标处的 composing 候选文本（带输入法原生下划线，豆包同款实时反馈）。
     * 每次直接读取最新累积转写，避免异步队列乱序回退。
     */
    private void updateLiveComposingPreviewOnMain(RamblerSessionState rs) {
        if (rs == null || activeRamblerSession != rs
                || rs.isCancelled() || rs.isFinishDispatched() || rs.isStopDelivered()
                || rs.isNativeFallback() || rs.isErroredNoTranscript()
                || !isEnabled() || rs.hasInitialSelection) {
            return;
        }
        if (!rs.editorKey.equals(currentEditorKey())) {
            return;
        }
        String latest = rs.buildRawTranscript();
        if (latest.isEmpty() || latest.equals(rs.getLastPreviewText())) {
            return;
        }
        InputConnection ic = currentInputConnection();
        if (ic == null) return;
        // 首次展示预览前确认无选区，绝不误覆盖用户在说话前/中选中的正文
        if (!rs.hasPreviewShown()) {
            CharSequence sel = readSelectedText(ic);
            if (sel != null && sel.length() > 0) {
                return;
            }
        }
        try {
            boolean ok = ic.setComposingText(latest, 1);
            if (ok) {
                rs.markPreviewShown(latest);
            }
            if (DEBUG_LOG) {
                module.info("voice polish[dbg]: preview session=" + rs.id
                        + " ok=" + ok + " text=\"" + latest + "\"");
            }
        } catch (Throwable t) {
            logErrClass("voice polish[rambler] preview", t);
        }
    }

    /** 安全撤回临时候选预览（仅在同输入框执行；无 composing region 时 setComposingText("", 1) 为无害 no-op）。 */
    private void clearPreviewOnMainSafe(RamblerSessionState rs) {
        if (rs == null || !rs.hasPreviewShown()) return;
        Runnable task = () -> {
            if (!rs.hasPreviewShown()) return;
            if (!rs.editorKey.equals(currentEditorKey())) {
                rs.clearPreviewState();
                return;
            }
            InputConnection ic = currentInputConnection();
            if (ic != null) {
                try {
                    ic.beginBatchEdit();
                    try {
                        ic.setComposingText("", 1);
                        ic.finishComposingText();
                    } finally {
                        ic.endBatchEdit();
                    }
                } catch (Throwable t) {
                    logErrClass("voice polish[rambler] clear preview", t);
                }
            }
            rs.clearPreviewState();
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            mainHandler.post(task);
        }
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
        boolean hadPreview = rs.hasPreviewShown();
        if (rs.cancelAndClaimStop() && binding != null) {
            Object cb = rs.getRealCb();
            mainHandler.post(() -> {
                if (hadPreview) {
                    clearPreviewOnMainSafe(rs);
                }
                RamblerSessionState cur = activeRamblerSession;
                if (cur != null && cur != rs && cur.getRealCb() == cb) {
                    return;
                }
                invokeStopSafe(binding.cbOnStopRecognition, cb);
            });
        } else if (hadPreview) {
            clearPreviewOnMainSafe(rs);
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
            clearPreviewOnMainSafe(rs);
            rs.deliverStopOnlyOnce(() -> mainHandler.post(
                    () -> invokeStopSafe(binding.cbOnStopRecognition, cb)));
            return;
        }
        // 停麦瞬间同步把最终完整 ASR 候选刷新到屏幕，保证润色等待期间显示的是完整原文
        if (!rs.hasInitialSelection) {
            mainHandler.post(() -> refreshFinalPreviewDuringWait(rs, rawText));
        }
        module.info("voice polish[rambler]: dispatch session=" + rs.id
                + " trigger=" + trigger + " rawLen=" + rawText.length());
        if (DEBUG_LOG) {
            module.info("voice polish[dbg]: dispatch session=" + rs.id
                    + " trigger=" + trigger + " raw=\"" + rawText + "\"");
        }

        ramblerWorker.execute(() -> {
            String outputText = rawText;
            long latencyMs = 0L;
            boolean polished = false;
            try {
                if (isEnabled() && !isVerbatimEnabled() && !rs.isCancelled()) {
                    TaiyiVoiceRewriter.Result res = callRewriteProviderWithWatchdog(rawText);
                    latencyMs = res.latencyMs;
                    if (DEBUG_LOG) {
                        module.info("voice polish[dbg]: polish_resp session=" + rs.id
                                + " status=" + res.status.name() + " reason=" + res.reason
                                + " ms=" + res.latencyMs + " rawOut=\"" + res.text + "\"");
                    }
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

    /** 停麦后、等待润色返回前把最终完整口语原文同步到候选预览，避免末尾几个字没来得及刷新。 */
    private void refreshFinalPreviewDuringWait(RamblerSessionState rs, String rawText) {
        if (rs == null || rs.isCancelled() || rs.isStopDelivered() || !isEnabled()) return;
        if (!rs.editorKey.equals(currentEditorKey())) return;
        if (rawText == null || rawText.isEmpty() || rawText.equals(rs.getLastPreviewText())) return;
        InputConnection ic = currentInputConnection();
        if (ic == null) return;
        if (!rs.hasPreviewShown()) {
            CharSequence sel = readSelectedText(ic);
            if (sel != null && sel.length() > 0) return;
        }
        try {
            if (ic.setComposingText(rawText, 1)) {
                rs.markPreviewShown(rawText);
            }
        } catch (Throwable t) {
            logErrClass("voice polish[rambler] wait preview", t);
        }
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
        // 总开关已关闭时清理临时预览并送一次 stop 收尾
        if (!isEnabled()) {
            clearPreviewOnMainSafe(rs);
            rs.deliverStopOnlyOnce(() -> invokeStopSafe(binding.cbOnStopRecognition, targetCb));
            return;
        }

        // 1. 逐字模式回落原文；切换输入框时跳过提交
        String textToCommit = (wasPolished && isVerbatimEnabled()) ? rawText : outputText;
        String liveEditor = currentEditorKey();
        if (!rs.editorKey.equals(liveEditor)) {
            rs.clearPreviewState();
            module.info("voice polish[rambler]: editor_changed_skip session=" + rs.id);
            rs.deliverStopOnlyOnce(() -> invokeStopSafe(binding.cbOnStopRecognition, targetCb));
            return;
        }

        // 2. 已展示实时候选预览路径（豆包同款体验）：通过两步自证协议原子替换为最终润色文本，
        //    不触发 AgenticDictationTextEditor 的全量 diff，避免与停麦期快照错位或重影。
        if (rs.hasPreviewShown()) {
            final String lastPreview = rs.getLastPreviewText();
            rs.commitAndStopAtomically(
                    () -> {
                        boolean delivered = replaceLivePreviewOnMain(rs, lastPreview, textToCommit);
                        rs.clearPreviewState();
                        if (delivered) {
                            module.info("voice polish[rambler]: committed_preview session=" + rs.id
                                    + " polished=" + wasPolished
                                    + " len=" + rawText.length() + "->" + textToCommit.length()
                                    + " ms=" + latencyMs);
                        }
                    },
                    () -> invokeStopSafe(binding.cbOnStopRecognition, targetCb));
            return;
        }

        // 3. 未展示候选预览路径（如开麦带选区或瞬时语音）：沿用 INTENT_EDIT_HISTORY 全文 diff + 原生撤销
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

    /**
     * 两步自证协议替换实时候选预览：
     * <ol>
     *   <li>{@code INTACT}：先尝试 {@code setComposingText("", 1) + finishComposingText()}，
     *       复核光标前是否已回到基线——若已回到基线直接 {@code commitText(textToCommit)}；
     *       若目标编辑器提前固化了候选则精确 {@code deleteSurroundingText(lastPreview.length(), 0)} + {@code commitText}；</li>
     *   <li>{@code TRAILING_TYPED}（润色等待期用户手快敲逗号/句号）：精确删除 {@code lastPreview + trailing}
     *       并写入 {@code textToCommit + trailing}，失败立即回滚原文与标点；</li>
     *   <li>{@code DRIFTED}（用户已手动编辑或选中文字）：仅 {@code finishComposingText()}，绝不覆盖或双写。</li>
     * </ol>
     */
    private boolean replaceLivePreviewOnMain(
            RamblerSessionState rs, String lastPreview, String textToCommit) {
        InputConnection ic = currentInputConnection();
        if (ic == null) return false;
        try {
            CharSequence sel = readSelectedText(ic);
            if (sel != null && sel.length() > 0) {
                ic.finishComposingText();
                module.info("voice polish[rambler]: preview_selection_keep session=" + rs.id);
                return false;
            }
            String liveBefore = readBeforeCursor(ic);
            String liveAfter = readAfterCursor(ic);
            if (!VoiceUtteranceTracker.isAfterCursorStillIntact(
                    rs.afterCursor, liveAfter, SNAPSHOT_AFTER_CHARS)) {
                ic.finishComposingText();
                module.info("voice polish[rambler]: preview_after_drift_keep session=" + rs.id);
                return false;
            }
            VoiceUtteranceTracker.PreviewMatch match = VoiceUtteranceTracker.matchLivePreviewState(
                    rs.beforeCursor, lastPreview, liveBefore, SNAPSHOT_BEFORE_CHARS);
            if (DEBUG_LOG) {
                module.info("voice polish[dbg]: replace session=" + rs.id
                        + " match=" + match.kind
                        + " base=\"" + rs.beforeCursor + "\""
                        + " liveBefore=\"" + liveBefore + "\""
                        + " lastPreview=\"" + lastPreview + "\""
                        + " commit=\"" + textToCommit + "\"");
            }

            if (match.kind == VoiceUtteranceTracker.PreviewMatch.Kind.INTACT) {
                // 若最终文本与预览完全一致，直接定稿零闪烁
                if (textToCommit.equals(lastPreview)) {
                    ic.finishComposingText();
                    return true;
                }
                ic.beginBatchEdit();
                try {
                    ic.setComposingText("", 1);
                    ic.finishComposingText();
                } finally {
                    ic.endBatchEdit();
                }
                String afterClear = readBeforeCursor(ic);
                if (VoiceUtteranceTracker.isSurroundingStillIntact(
                        rs.beforeCursor, afterClear, SNAPSHOT_BEFORE_CHARS)) {
                    boolean ok = false;
                    try {
                        ok = ic.commitText(textToCommit, 1);
                    } catch (Throwable t) {
                        logErrClass("voice polish[rambler] preview commit", t);
                    }
                    if (!ok) {
                        try { ic.commitText(lastPreview, 1); } catch (Throwable ignored) { }
                    }
                    return ok;
                }
                // 编辑框已提前将 composing 固化为正文：精确删除 lastPreview 后原子写入 textToCommit
                VoiceUtteranceTracker.PreviewMatch afterMatch = VoiceUtteranceTracker.matchLivePreviewState(
                        rs.beforeCursor, lastPreview, afterClear, SNAPSHOT_BEFORE_CHARS);
                if (afterMatch.kind == VoiceUtteranceTracker.PreviewMatch.Kind.INTACT) {
                    return replaceCommittedTailAtomically(ic, lastPreview, textToCommit);
                }
                module.info("voice polish[rambler]: preview_clear_drift_keep session=" + rs.id);
                return false;
            }

            if (match.kind == VoiceUtteranceTracker.PreviewMatch.Kind.TRAILING_TYPED) {
                ic.finishComposingText();
                String curBefore = readBeforeCursor(ic);
                VoiceUtteranceTracker.PreviewMatch recheck = VoiceUtteranceTracker.matchLivePreviewState(
                        rs.beforeCursor, lastPreview, curBefore, SNAPSHOT_BEFORE_CHARS);
                if (recheck.kind == VoiceUtteranceTracker.PreviewMatch.Kind.TRAILING_TYPED) {
                    String oldTail = lastPreview + recheck.trailingTyped;
                    String newTail = textToCommit + recheck.trailingTyped;
                    if (newTail.equals(oldTail)) {
                        return true;
                    }
                    return replaceCommittedTailAtomically(ic, oldTail, newTail);
                }
                return false;
            }

            ic.finishComposingText();
            module.info("voice polish[rambler]: preview_user_edited_keep session=" + rs.id);
            return false;
        } catch (Throwable t) {
            logErrClass("voice polish[rambler] preview replace", t);
            try { ic.finishComposingText(); } catch (Throwable ignored) { }
            return false;
        }
    }

    private boolean replaceCommittedTailAtomically(
            InputConnection ic, String oldTail, String newTail) {
        boolean ok = false;
        ic.beginBatchEdit();
        try {
            ic.finishComposingText();
            if (ic.deleteSurroundingText(oldTail.length(), 0)) {
                try {
                    ok = ic.commitText(newTail, 1);
                } catch (Throwable commitErr) {
                    logErrClass("voice polish[rambler] tail commit", commitErr);
                    ok = false;
                }
                if (!ok) {
                    try { ic.commitText(oldTail, 1); } catch (Throwable ignored) { }
                }
            }
        } finally {
            ic.endBatchEdit();
        }
        return ok;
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
            for (Method stopListenIface : binding.cbOnStopListeningMethods) {
                Method m = findConcreteMethod(cbCls, stopListenIface);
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
            // 伴侣进程未运行导致 Android 11+ 包可见性过滤 ContentProvider 时，
            // 直接在 Gboard 进程内按 LSPosed RemotePreferences 配置原地直连端侧 Taiyi / OpenAI 上游。
            return callRewriteInProcess(ctx, rawText);
        } catch (Throwable t) {
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_UNAVAILABLE, 0L,
                    "provider_" + t.getClass().getSimpleName());
        }
        return callRewriteInProcess(ctx, rawText);
    }

    /**
     * Gboard 进程内直连上游兜底：
     * - 小米系统应用 com.xiaomi.aiservice 在 Android 11+ 对 Gboard 天然可见；
     * - OpenAI 兼容上游复用 Gboard 自身 INTERNET 权限，零伴侣进程冷启动与包可见性问题。
     */
    private TaiyiVoiceRewriter.Result callRewriteInProcess(Context ctx, String rawText) {
        SharedPreferences p = livePrefs();
        String upId = p == null ? VoicePolishConfig.Upstream.TAIYI_LOCAL.id
                : p.getString(Prefs.VP_UPSTREAM, VoicePolishConfig.Upstream.TAIYI_LOCAL.id);
        VoicePolishConfig.Upstream up = VoicePolishConfig.Upstream.fromId(upId);
        if (up == VoicePolishConfig.Upstream.OPENAI_COMPAT) {
            String url = p == null ? OpenAiVoiceRewriter.DEFAULT_BASE_URL
                    : p.getString(Prefs.VP_OPENAI_URL, OpenAiVoiceRewriter.DEFAULT_BASE_URL);
            String key = p == null ? "" : p.getString(Prefs.VP_OPENAI_KEY, "");
            String model = p == null ? OpenAiVoiceRewriter.DEFAULT_MODEL
                    : p.getString(Prefs.VP_OPENAI_MODEL, OpenAiVoiceRewriter.DEFAULT_MODEL);
            return OpenAiVoiceRewriter.rewrite(url, key, model, rawText, OpenAiVoiceRewriter.DEFAULT_TIMEOUT_MS);
        }
        return TaiyiVoiceRewriter.rewrite(
                ctx, rawText, TaiyiVoiceRewriter.DEFAULT_API, TaiyiVoiceRewriter.DEFAULT_TIMEOUT_MS);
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

    // ---------------------------------------------------------------- DexKit + 结构化解析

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
        final List<Method> recogCancelMethods = new ArrayList<>();
        Class<?> callbackInterface;
        Method cbOnError;
        final Set<Method> cbOnStopListeningMethods = new HashSet<>();
        Method cbOnStopRecognition;
        Method cbOnTranscription;
    }

    private static final class DiscoveredNames {
        final String facilitatorClass;
        final String cbStopRecognition;
        final List<String> cbStopListening;
        final String cbTranscription;
        final String cbError;

        DiscoveredNames(
                String facilitatorClass,
                String cbStopRecognition,
                List<String> cbStopListening,
                String cbTranscription,
                String cbError) {
            this.facilitatorClass = facilitatorClass;
            this.cbStopRecognition = cbStopRecognition;
            this.cbStopListening = cbStopListening;
            this.cbTranscription = cbTranscription;
            this.cbError = cbError;
        }
    }

    private VoiceBinding resolveVoiceBinding(ClassLoader loader, ApplicationInfo app) {
        DiscoveredNames names = null;
        String stamp = null;
        File cacheFile = null;

        if (app != null && app.sourceDir != null) {
            stamp = cacheStamp(app);
            String dir = app.deviceProtectedDataDir != null ? app.deviceProtectedDataDir : app.dataDir;
            if (dir != null) {
                cacheFile = new File(dir, "files/xgboard_vp_binding");
                names = readBindingCache(cacheFile, stamp);
            }
            if (names == null) {
                names = discoverViaDexKit(loader, app.sourceDir);
                if (names != null && cacheFile != null) {
                    writeBindingCache(cacheFile, stamp, names);
                }
            }
        }

        if (names != null) {
            VoiceBinding b = buildVoiceBinding(loader, names);
            if (b != null) return b;
        }

        // 无 DexKit 或缓存失效时的结构回退（遍历已知版本候选名并做严格签名校验）
        for (String cand : FACILITATOR_FALLBACKS) {
            VoiceBinding b = buildVoiceBinding(loader, new DiscoveredNames(
                    cand, "", Collections.emptyList(), "", ""));
            if (b != null) return b;
        }
        return null;
    }

    private String cacheStamp(ApplicationInfo app) {
        File apk = new File(app.sourceDir);
        long modStamp = 0L;
        try {
            String modPath = module.getModuleApplicationInfo().sourceDir;
            if (modPath != null) modStamp = new File(modPath).lastModified();
        } catch (Throwable ignored) { }
        return apk.length() + ":" + apk.lastModified() + ":" + BuildConfig.VERSION_CODE + ":" + modStamp + ":vp1";
    }

    private static DiscoveredNames readBindingCache(File cacheFile, String stamp) {
        try {
            if (!cacheFile.isFile()) return null;
            String[] lines = new String(Files.readAllBytes(cacheFile.toPath()), StandardCharsets.UTF_8).split("\n", -1);
            if (lines.length < 6 || !stamp.equals(lines[0]) || lines[1].isEmpty()) {
                return null;
            }
            List<String> stopListen = lines[3].isEmpty()
                    ? Collections.emptyList()
                    : Arrays.asList(lines[3].split(","));
            return new DiscoveredNames(lines[1], lines[2], stopListen, lines[4], lines[5]);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeBindingCache(File cacheFile, String stamp, DiscoveredNames n) {
        try {
            File parent = cacheFile.getParentFile();
            if (parent != null) parent.mkdirs();
            String stopJoin = String.join(",", n.cbStopListening);
            String payload = stamp + "\n"
                    + n.facilitatorClass + "\n"
                    + n.cbStopRecognition + "\n"
                    + stopJoin + "\n"
                    + n.cbTranscription + "\n"
                    + n.cbError;
            File tmp = new File(parent, cacheFile.getName() + "." + android.os.Process.myPid() + ".tmp");
            Files.write(tmp.toPath(), payload.getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(cacheFile)) tmp.delete();
        } catch (Throwable ignored) { }
    }

    private DiscoveredNames discoverViaDexKit(ClassLoader loader, String apkPath) {
        Object bridge = null;
        Class<?> bridgeType = null;
        try {
            System.loadLibrary("dexkit");
            bridgeType = Class.forName("org.luckypray.dexkit.DexKitBridge");
            Object companion = bridgeType.getField("Companion").get(null);
            bridge = companion.getClass().getMethod("create", String.class).invoke(companion, apkPath);
            if (bridge == null) return null;

            List<Class<?>> facList = dexkitFindClasses(loader, bridge, bridgeType, FACILITATOR_TAG);
            Class<?> facCls = null;
            for (Class<?> c : facList) {
                if (findStartInternal(c) != null) {
                    facCls = c;
                    break;
                }
            }
            if (facCls == null) return null;

            Method startInternal = findStartInternal(facCls);
            Class<?> cbIface = startInternal.getParameterTypes()[2];

            List<Class<?>> cbImpls = dexkitFindClasses(loader, bridge, bridgeType, CALLBACK_IMPL_TAG);
            Class<?> cbImplCls = null;
            for (Class<?> c : cbImpls) {
                if (cbIface.isAssignableFrom(c)) {
                    cbImplCls = c;
                    break;
                }
            }

            String stopRecogName = "";
            List<String> stopListenNames = new ArrayList<>();
            String txName = "";
            String errName = "";

            if (cbImplCls != null) {
                for (Method m : dexkitFindMethods(loader, bridge, bridgeType, "onStopRecognition")) {
                    if (m.getDeclaringClass() == cbImplCls && m.getParameterCount() == 0
                            && m.getReturnType() == void.class) {
                        stopRecogName = m.getName();
                        break;
                    }
                }
                for (Method m : dexkitFindMethods(loader, bridge, bridgeType, "onStopListening")) {
                    if (m.getDeclaringClass() == cbImplCls && m.getReturnType() == void.class) {
                        if (!stopListenNames.contains(m.getName())) {
                            stopListenNames.add(m.getName());
                        }
                    }
                }
                for (Method m : dexkitFindMethods(loader, bridge, bridgeType, "onTranscriptionUpdate")) {
                    if (m.getDeclaringClass() == cbImplCls && m.getParameterCount() == 1
                            && m.getReturnType() == void.class) {
                        txName = m.getName();
                        break;
                    }
                }
                for (Method m : dexkitFindMethods(loader, bridge, bridgeType, "onRecognitionError")) {
                    if (m.getDeclaringClass() == cbImplCls && m.getParameterCount() == 1
                            && m.getReturnType() == void.class) {
                        errName = m.getName();
                        break;
                    }
                }
            }
            return new DiscoveredNames(
                    facCls.getName(), stopRecogName, stopListenNames, txName, errName);
        } catch (Throwable t) {
            logErrClass("voice polish dexkit", t);
            return null;
        } finally {
            if (bridge != null && bridgeType != null) {
                try { bridgeType.getMethod("close").invoke(bridge); } catch (Throwable ignored) { }
            }
        }
    }

    private static List<Class<?>> dexkitFindClasses(
            ClassLoader loader, Object bridge, Class<?> bridgeType, String token) throws Exception {
        Class<?> matcherType = Class.forName("org.luckypray.dexkit.query.matchers.ClassMatcher");
        Object matcher = matcherType.getMethod("create").invoke(null);
        matcher = matcherType.getMethod("usingStrings", java.util.Collection.class)
                .invoke(matcher, Collections.singletonList(token));
        Class<?> findType = Class.forName("org.luckypray.dexkit.query.FindClass");
        Object find = findType.getMethod("create").invoke(null);
        find = findType.getMethod("matcher", matcherType).invoke(find, matcher);
        List<?> results = (List<?>) bridgeType.getMethod("findClass", findType).invoke(bridge, find);
        List<Class<?>> out = new ArrayList<>(results.size());
        for (Object data : results) {
            try {
                out.add((Class<?>) data.getClass().getMethod("getInstance", ClassLoader.class)
                        .invoke(data, loader));
            } catch (Throwable ignored) { }
        }
        return out;
    }

    private static List<Method> dexkitFindMethods(
            ClassLoader loader, Object bridge, Class<?> bridgeType, String token) throws Exception {
        Class<?> matcherType = Class.forName("org.luckypray.dexkit.query.matchers.MethodMatcher");
        Object matcher = matcherType.getMethod("create").invoke(null);
        matcher = matcherType.getMethod("usingStrings", java.util.Collection.class)
                .invoke(matcher, Collections.singletonList(token));
        Class<?> findType = Class.forName("org.luckypray.dexkit.query.FindMethod");
        Object find = findType.getMethod("create").invoke(null);
        find = findType.getMethod("matcher", matcherType).invoke(find, matcher);
        List<?> results = (List<?>) bridgeType.getMethod("findMethod", findType).invoke(bridge, find);
        List<Method> out = new ArrayList<>(results.size());
        for (Object data : results) {
            try {
                out.add((Method) data.getClass().getMethod("getMethodInstance", ClassLoader.class)
                        .invoke(data, loader));
            } catch (Throwable ignored) { }
        }
        return out;
    }

    private static Method findStartInternal(Class<?> facCls) {
        for (Method m : facCls.getDeclaredMethods()) {
            Class<?>[] pt = m.getParameterTypes();
            if (!Modifier.isStatic(m.getModifiers())
                    && m.getReturnType() == void.class
                    && pt.length == 3
                    && pt[2].isInterface()) {
                return m;
            }
        }
        return null;
    }

    private static VoiceBinding buildVoiceBinding(ClassLoader loader, DiscoveredNames names) {
        try {
            Class<?> facCls = Class.forName(names.facilitatorClass, false, loader);
            VoiceBinding b = new VoiceBinding();
            b.facilitatorClass = facCls;

            Method startInternal = findStartInternal(facCls);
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

            Class<?> stopListeningReasonType = null;
            for (Method m : b.recognizerInterface.getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 3 && pt[0] == kmyCls && pt[1] == klwCls && pt[2] == kmqCls) {
                    b.recogStartMethod = m;
                } else if (pt.length == 4 && pt[0] == byte[].class
                        && pt[1] == kmyCls && pt[2] == klwCls && pt[3] == kmqCls) {
                    b.recogRetryBatchMethod = m;
                } else if (pt.length == 1 && m.getReturnType() == void.class) {
                    b.recogStopListeningMethod = m;
                    stopListeningReasonType = pt[0];
                } else if (pt.length == 0 && m.getReturnType() == void.class) {
                    // SpeechRecognizer 的全部 0-arg void 方法（shutdown / stopRecognition）均归属显式停止/取消
                    b.recogCancelMethods.add(m);
                }
            }
            if (b.recogStartMethod == null) return null;

            // 回调接口方法绑定：优先采用 DexKit 精确日志字符串映射，再做结构验证回退
            if (!names.cbStopRecognition.isEmpty()) {
                b.cbOnStopRecognition = findNoArg(kmqCls, names.cbStopRecognition);
            }
            if (!names.cbStopListening.isEmpty()) {
                for (Method m : kmqCls.getDeclaredMethods()) {
                    if (m.getReturnType() == void.class && names.cbStopListening.contains(m.getName())) {
                        b.cbOnStopListeningMethods.add(m);
                    }
                }
            }
            if (!names.cbTranscription.isEmpty()) {
                for (Method m : kmqCls.getDeclaredMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && names.cbTranscription.equals(m.getName())) {
                        b.cbOnTranscription = m;
                        b.aaksClass = pt[0];
                        break;
                    }
                }
            }
            if (!names.cbError.isEmpty()) {
                for (Method m : kmqCls.getDeclaredMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && names.cbError.equals(m.getName())) {
                        b.cbOnError = m;
                        break;
                    }
                }
            }

            // 结构化兜底（无 DexKit 环境或部分日志名缺失时）
            if (b.cbOnTranscription == null) {
                for (Method m : kmqCls.getDeclaredMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && m.getReturnType() == void.class && looksLikeTranscriptionProto(pt[0])) {
                        b.cbOnTranscription = m;
                        b.aaksClass = pt[0];
                        break;
                    }
                }
            }
            if (b.cbOnStopListeningMethods.isEmpty()) {
                Method h = findNoArg(kmqCls, "h");
                if (h != null) b.cbOnStopListeningMethods.add(h);
                if (stopListeningReasonType != null) {
                    for (Method m : kmqCls.getDeclaredMethods()) {
                        Class<?>[] pt = m.getParameterTypes();
                        if (pt.length == 1 && pt[0] == stopListeningReasonType && m.getReturnType() == void.class) {
                            b.cbOnStopListeningMethods.add(m);
                        }
                    }
                }
            }
            if (b.cbOnStopRecognition == null) {
                // 若存在 1-arg stopListening(reason)，stopRecognition 后移为 j()，否则为旧版 i()
                boolean hasArgStopListen = false;
                for (Method m : b.cbOnStopListeningMethods) {
                    if (m.getParameterCount() == 1) {
                        hasArgStopListen = true;
                        break;
                    }
                }
                b.cbOnStopRecognition = findNoArg(kmqCls, hasArgStopListen ? "j" : "i");
            }
            if (b.cbOnError == null) {
                for (Method m : kmqCls.getDeclaredMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && m.getReturnType() == void.class
                            && !pt[0].isPrimitive()
                            && m != b.cbOnTranscription
                            && !b.cbOnStopListeningMethods.contains(m)) {
                        b.cbOnError = m;
                        break;
                    }
                }
            }
            return b.cbOnStopRecognition != null ? b : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean looksLikeTranscriptionProto(Class<?> cls) {
        if (cls == null || cls.isPrimitive() || cls.isInterface() || cls.isEnum()) return false;
        try {
            boolean hasStaticSelf = false;
            boolean hasListField = false;
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) && f.getType() == cls) {
                    hasStaticSelf = true;
                } else if (!Modifier.isStatic(f.getModifiers()) && List.class.isAssignableFrom(f.getType())) {
                    hasListField = true;
                }
            }
            return hasStaticSelf && hasListField;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Method findNoArg(Class<?> cls, String name) {
        try { return cls.getDeclaredMethod(name); } catch (Throwable ignored) { return null; }
    }
}

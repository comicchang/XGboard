package io.github.leekin2.xgboard;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dalvik.system.PathClassLoader;

/**
 * 端侧小模型文本整理客户端（调用本机 {@code com.xiaomi.aiservice} 内置 {@code LLMKit}）。
 *
 * <p>设计边界：
 * <ul>
 *   <li>以宿主自身 {@code appContext} 标准调用，不做任何鉴权绕过；</li>
 *   <li>无权限、未安装、接口变更、超时或任何错误一律返回 SKIP_*，上层静默保留原文；</li>
 *   <li>严禁在日志或原因字符串中记录任何用户输入明文或输出明文。</li>
 * </ul>
 */
public final class TaiyiVoiceRewriter {

    public static final String TARGET_PKG = "com.xiaomi.aiservice";
    public static final String DEFAULT_API = "mimo_dev";
    public static final int DEFAULT_TIMEOUT_MS = 15000;

    /** 对齐口语顺滑 + 自我纠正 + 多要点编号 + 单句自然段的默认提示词（适配 2B 端侧小模型）。 */
    public static final String DEFAULT_SYSTEM_PROMPT =
            "你是中文语音输入文字整理助手。请整理用户的口述内容：\n"
            + "1. 去掉口水词（如嗯、那个、就是）和重复停顿，修正明显同音错字，补全标点，中英文与数字之间留空格。\n"
            + "2. 如果说话中途改口（如“不对”“不是”“改为”），删掉说错的内容，只保留改口后的正确结果。\n"
            + "3. 如果包含两个及以上并列事项、要点或步骤，整理为清晰的 1. 2. 3. 编号列表（每条一行）；单句保持自然语句，不要编号。\n"
            + "4. 严格保留原意，不要扩写、不要解释、不要加前缀或引号，直接输出最终文本。";

    private static final String CLS_LLM_KIT = "com.xiaomi.taiyi.sdk.llm.api.LLMKit";
    private static final String CLS_CHAT_REQUEST = "com.xiaomi.taiyi.sdk.llm.data.ChatRequest";
    private static final String CLS_CHAT_MESSAGE = "com.xiaomi.taiyi.sdk.llm.data.ChatRequest$Message";
    private static final String CLS_LLM_SETTINGS = "com.xiaomi.taiyi.sdk.llm.data.LLMSettings";
    private static final String CLS_AI_HOST = "com.xiaomi.taiyi.sdk.base.data.AIHost";
    private static final String CLS_TASK_PROTOCOL = "com.xiaomi.taiyi.sdk.llm.data.TaskProtocol";

    public enum Status {
        OK,
        SKIP_UNAUTHORIZED,
        SKIP_UNAVAILABLE,
        SKIP_TIMEOUT,
        SKIP_ERROR,
        SKIP_UNCHANGED
    }

    public static final class Result {
        public final Status status;
        /** 仅 status == OK 时非空；严禁写入日志。 */
        public final String text;
        public final long latencyMs;
        public final String reason;

        private Result(Status status, String text, long latencyMs, String reason) {
            this.status = status;
            this.text = text;
            this.latencyMs = latencyMs;
            this.reason = reason == null ? "" : reason;
        }

        public boolean isOk() {
            return status == Status.OK && text != null && !text.isEmpty();
        }

        static Result ok(String text, long latencyMs) {
            return new Result(Status.OK, text, latencyMs, "ok");
        }

        static Result skip(Status status, long latencyMs, String reason) {
            return new Result(status, null, latencyMs, reason);
        }
    }

    private static final ExecutorService CALL_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "xgboard-taiyi-call");
        t.setDaemon(true);
        return t;
    });

    private static final Object LOCK = new Object();
    private static volatile TaiyiBridge sCachedBridge;

    private TaiyiVoiceRewriter() { }

    public static Result rewrite(Context ctx, String rawText, String apiName, int timeoutMs) {
        final long t0 = System.nanoTime();
        if (ctx == null || rawText == null || rawText.trim().isEmpty()) {
            return Result.skip(Status.SKIP_UNCHANGED, 0L, "empty_input");
        }
        final Context appCtx = ctx.getApplicationContext();
        final String api = (apiName == null || apiName.trim().isEmpty()) ? DEFAULT_API : apiName.trim();
        final int clampedTimeout = (timeoutMs >= 1500 && timeoutMs <= 45000) ? timeoutMs : DEFAULT_TIMEOUT_MS;

        final TaiyiBridge bridge;
        try {
            bridge = getOrCreateBridge(appCtx);
        } catch (SecurityException se) {
            return Result.skip(Status.SKIP_UNAUTHORIZED, elapsedMs(t0), "pkg_security_err");
        } catch (Throwable t) {
            return Result.skip(Status.SKIP_UNAVAILABLE, elapsedMs(t0),
                    "load_" + t.getClass().getSimpleName());
        }
        if (bridge == null) {
            return Result.skip(Status.SKIP_UNAVAILABLE, elapsedMs(t0), "kit_unavailable");
        }

        Future<Result> fut = CALL_EXEC.submit((Callable<Result>) () ->
                bridge.executeChat(rawText, api, t0));
        try {
            return fut.get(clampedTimeout, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            fut.cancel(true);
            return Result.skip(Status.SKIP_TIMEOUT, elapsedMs(t0), "taiyi_timeout");
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            if (cause instanceof SecurityException) {
                return Result.skip(Status.SKIP_UNAUTHORIZED, elapsedMs(t0), "security_exception");
            }
            return Result.skip(Status.SKIP_ERROR, elapsedMs(t0), cause.getClass().getSimpleName());
        }
    }

    private static TaiyiBridge getOrCreateBridge(Context appCtx) throws Exception {
        TaiyiBridge existing = sCachedBridge;
        if (existing != null) return existing;
        synchronized (LOCK) {
            if (sCachedBridge != null) return sCachedBridge;
            PackageManager pm = appCtx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(TARGET_PKG, 0);
            if (ai == null || ai.sourceDir == null || ai.sourceDir.isEmpty()) {
                return null;
            }
            // 必须以系统 ClassLoader 为父，避免 com.xiaomi.aiservice 内部 R8 裁剪的 kotlin.*
            // 与 XGboard 自身的 kotlin.* 发生父类优先碰撞。
            ClassLoader cl = new PathClassLoader(
                    ai.sourceDir, ai.nativeLibraryDir, ClassLoader.getSystemClassLoader());
            TaiyiBridge created = new TaiyiBridge(appCtx, cl);
            sCachedBridge = created;
            return created;
        }
    }

    private static final class TaiyiBridge {
        final Object llmKit;
        final Constructor<?> msgCtor;
        final Constructor<?> chatReqCtor;
        final Constructor<?> hostCtor;
        final Constructor<?> settingsCtor;
        final Method executeChatMethod;

        TaiyiBridge(Context appCtx, ClassLoader cl) throws Exception {
            Class<?> kitCls = cl.loadClass(CLS_LLM_KIT);
            Class<?> reqCls = cl.loadClass(CLS_CHAT_REQUEST);
            Class<?> msgCls = cl.loadClass(CLS_CHAT_MESSAGE);
            Class<?> settingsCls = cl.loadClass(CLS_LLM_SETTINGS);
            Class<?> hostCls = cl.loadClass(CLS_AI_HOST);
            Class<?> protoCls = cl.loadClass(CLS_TASK_PROTOCOL);

            this.llmKit = kitCls.getConstructor(Context.class).newInstance(appCtx);
            this.msgCtor = msgCls.getConstructor(String.class, String.class);
            this.chatReqCtor = reqCls.getConstructor(
                    String.class, List.class, List.class,
                    double.class, Integer.class, boolean.class, boolean.class);
            this.hostCtor = hostCls.getConstructor(String.class);
            this.settingsCtor = settingsCls.getConstructor(
                    hostCls, protoCls, Integer.class, String.class);
            this.executeChatMethod = kitCls.getMethod("executeChat", reqCls, settingsCls);
        }

        Result executeChat(String rawText, String api, long t0) {
            try {
                List<Object> messages = new ArrayList<>(2);
                messages.add(msgCtor.newInstance("system", DEFAULT_SYSTEM_PROMPT));
                messages.add(msgCtor.newInstance("user", rawText));

                // 按输入规模留足冗余，使用 long 防乘法溢出并设安全上限 8192 避免异常超长文本阻塞端侧 NPU
                long rawTokens = Math.max((long) rawText.length() * 2L + 256L, 512L);
                int maxTokens = (int) Math.min(rawTokens, 8192L);
                Object chatReq = chatReqCtor.newInstance(
                        api, messages, null, 0.1d, Integer.valueOf(maxTokens),
                        Boolean.FALSE, Boolean.FALSE);
                Object host = hostCtor.newInstance(api);
                // isCloud=0 强制本地端侧 NPU 推理
                Object settings = settingsCtor.newInstance(host, null, Integer.valueOf(0), "XGboardPolish");

                Object taskResp = executeChatMethod.invoke(llmKit, chatReq, settings);
                long elapsed = elapsedMs(t0);
                if (taskResp == null) {
                    return Result.skip(Status.SKIP_ERROR, elapsed, "null_task_resp");
                }

                boolean isOk = invokeBool(taskResp, "isOK", false);
                int code = invokeInt(taskResp, "getCode", -1);
                int status = invokeInt(taskResp, "getStatus", -1);
                if (!isOk) {
                    if ((code >= 10300 && code <= 10399) || code == 20001) {
                        return Result.skip(Status.SKIP_UNAUTHORIZED, elapsed, "taiyi_code_" + code);
                    }
                    return Result.skip(Status.SKIP_ERROR, elapsed, "taiyi_c" + code + "_s" + status);
                }

                String rawOut = extractAnswer(taskResp);
                if (rawOut == null || rawOut.trim().isEmpty()) {
                    return Result.skip(Status.SKIP_ERROR, elapsed, "empty_body");
                }
                String cleaned = VoiceUtteranceTracker.cleanModelOutput(rawOut);
                if (cleaned.isEmpty() || cleaned.equals(rawText) || cleaned.trim().equals(rawText.trim())) {
                    return Result.skip(Status.SKIP_UNCHANGED, elapsed, "unchanged");
                }
                return Result.ok(cleaned, elapsed);
            } catch (InvocationTargetException ite) {
                Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
                if (cause instanceof SecurityException) {
                    return Result.skip(Status.SKIP_UNAUTHORIZED, elapsedMs(t0), "security_exception");
                }
                return Result.skip(Status.SKIP_ERROR, elapsedMs(t0),
                        "invoke_" + cause.getClass().getSimpleName());
            } catch (SecurityException se) {
                return Result.skip(Status.SKIP_UNAUTHORIZED, elapsedMs(t0), "security_exception");
            } catch (Throwable t) {
                return Result.skip(Status.SKIP_ERROR, elapsedMs(t0), t.getClass().getSimpleName());
            }
        }
    }

    private static String extractAnswer(Object taskResp) {
        try {
            Object aiResp = taskResp.getClass().getMethod("getResponse").invoke(taskResp);
            if (aiResp == null) return null;
            Object body = aiResp.getClass().getMethod("getBody").invoke(aiResp);
            if (body == null) return null;

            String ans = tryBodyGetString(body, "ans");
            if (ans != null && !ans.trim().isEmpty()) return ans;

            String text = invokeString(body, "getText");
            if (text != null && !text.trim().isEmpty()) return text;

            String json = invokeString(body, "getJsonResult");
            if (json != null && !json.trim().isEmpty()) return json;

            for (String k : new String[]{"result", "content", "text"}) {
                String v = tryBodyGetString(body, k);
                if (v != null && !v.trim().isEmpty()) return v;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static String tryBodyGetString(Object body, String key) {
        try {
            Object v = body.getClass().getMethod("getString", String.class, String.class)
                    .invoke(body, key, "");
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) { }
        try {
            Object v = body.getClass().getMethod("getString", String.class).invoke(body, key);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) { }
        return null;
    }

    private static String invokeString(Object obj, String method) {
        try {
            Object v = obj.getClass().getMethod(method).invoke(obj);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean invokeBool(Object obj, String method, boolean defVal) {
        try {
            Object v = obj.getClass().getMethod(method).invoke(obj);
            return v instanceof Boolean ? (Boolean) v : defVal;
        } catch (Throwable ignored) {
            return defVal;
        }
    }

    private static int invokeInt(Object obj, String method, int defVal) {
        try {
            Object v = obj.getClass().getMethod(method).invoke(obj);
            return v instanceof Integer ? (Integer) v : defVal;
        } catch (Throwable ignored) {
            return defVal;
        }
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }
}

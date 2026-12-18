package io.github.leekin2.xgboard;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * OpenAI 兼容协议语音润色上游客户端（零第三方依赖，仅在用户显式选择该上游时调用）。
 *
 * <p>隐私与安全：仅向用户配置的 Base URL 发送文本；绝不把 API Key 或用户输入/输出明文写入日志。
 */
public final class OpenAiVoiceRewriter {

    public static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    public static final String DEFAULT_MODEL = "gpt-4o-mini";
    public static final int DEFAULT_TIMEOUT_MS = 15000;

    private OpenAiVoiceRewriter() { }

    /**
     * 将用户填写的 Base URL 规范化为完整的 {@code /chat/completions} 端点。
     */
    public static String resolveEndpoint(String rawBaseUrl) {
        String base = rawBaseUrl == null ? "" : rawBaseUrl.trim();
        if (base.isEmpty()) return "";
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.isEmpty()) return "";
        if (base.endsWith("/chat/completions")) {
            return base;
        }
        if (base.endsWith("/v1") || base.matches(".*/v\\d+$")) {
            return base + "/chat/completions";
        }
        return base + "/v1/chat/completions";
    }

    /**
     * 校验端点协议安全性：远端主机强制 HTTPS，避免口述正文与 API Key 明文传输；
     * 仅对本机回环地址（localhost / 127.0.0.1 / [::1]）放行 HTTP（供本地 Ollama/LM Studio 调试）。
     */
    public static boolean isAllowedEndpointUrl(String endpoint) {
        if (endpoint == null || endpoint.isEmpty()) return false;
        String lower = endpoint.toLowerCase(java.util.Locale.US);
        if (lower.startsWith("https://")) return true;
        if (!lower.startsWith("http://")) return false;
        try {
            String host = new URL(endpoint).getHost();
            if (host == null) return false;
            String h = host.toLowerCase(java.util.Locale.US);
            // 与 network_security_config.xml 严格对齐：仅放行 localhost 与 127.0.0.1 的明文 HTTP
            return "localhost".equals(h) || "127.0.0.1".equals(h);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 解析 OpenAI 兼容响应 JSON 中的首条 assistant 文本；若 {@code finish_reason == "length"}
     * 表示输出被截断，返回 {@code null} 交由上层回落原文，避免残缺润色稿覆盖完整语音。
     */
    public static String extractContentFromJson(String responseBody) {
        if (responseBody == null || responseBody.trim().isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(responseBody);
            JSONArray choices = root.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return null;
            JSONObject first = choices.optJSONObject(0);
            if (first == null) return null;
            String finishReason = first.optString("finish_reason", "");
            if ("length".equalsIgnoreCase(finishReason)
                    || "content_filter".equalsIgnoreCase(finishReason)) {
                return null;
            }
            JSONObject msg = first.optJSONObject("message");
            if (msg != null) {
                String content = msg.optString("content", "");
                if (!content.trim().isEmpty()) return content;
            }
            String text = first.optString("text", "");
            return text.trim().isEmpty() ? null : text;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isTruncatedResponse(String responseBody) {
        if (responseBody == null || responseBody.trim().isEmpty()) return false;
        try {
            JSONObject root = new JSONObject(responseBody);
            JSONArray choices = root.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return false;
            JSONObject first = choices.optJSONObject(0);
            return first != null && "length".equalsIgnoreCase(first.optString("finish_reason", ""));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static TaiyiVoiceRewriter.Result rewrite(
            String rawBaseUrl, String apiKey, String model, String rawText, int timeoutMs) {
        final long t0 = System.nanoTime();
        if (rawText == null || rawText.trim().isEmpty()) {
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_UNCHANGED, 0L, "empty_input");
        }
        String endpoint = resolveEndpoint(rawBaseUrl);
        String mdl = model == null ? "" : model.trim();
        String key = apiKey == null ? "" : apiKey.trim();
        if (endpoint.isEmpty() || mdl.isEmpty()) {
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_UNAVAILABLE, elapsedMs(t0), "openai_not_configured");
        }
        if (!isAllowedEndpointUrl(endpoint)) {
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_ERROR, elapsedMs(t0), "insecure_or_invalid_url");
        }
        int clampedTimeout = (timeoutMs >= 2000 && timeoutMs <= 45000) ? timeoutMs : DEFAULT_TIMEOUT_MS;

        HttpURLConnection conn = null;
        try {
            JSONObject payload = new JSONObject();
            payload.put("model", mdl);
            payload.put("temperature", 0.1d);
            JSONArray messages = new JSONArray();
            messages.put(new JSONObject()
                    .put("role", "system")
                    .put("content", TaiyiVoiceRewriter.DEFAULT_SYSTEM_PROMPT));
            messages.put(new JSONObject()
                    .put("role", "user")
                    .put("content", rawText));
            payload.put("messages", messages);
            byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);

            conn = (HttpURLConnection) new URL(endpoint).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("POST");
            // 连接 + 读取总预算 <= clampedTimeout（默认 15s），始终小于调用方 16s 看门狗
            int connectMs = Math.min(clampedTimeout / 3, 5000);
            int readMs = Math.max(clampedTimeout - connectMs, 2000);
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            if (!key.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + key);
            }
            conn.setFixedLengthStreamingMode(bodyBytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
            }

            int code = conn.getResponseCode();
            long elapsed = elapsedMs(t0);
            if (code == 401 || code == 403) {
                return TaiyiVoiceRewriter.Result.skip(
                        TaiyiVoiceRewriter.Status.SKIP_UNAUTHORIZED, elapsed, "http_" + code);
            }
            if (code < 200 || code >= 300) {
                return TaiyiVoiceRewriter.Result.skip(
                        TaiyiVoiceRewriter.Status.SKIP_ERROR, elapsed, "http_" + code);
            }

            long deadlineNs = t0 + clampedTimeout * 1_000_000L;
            String respBody = readAll(conn.getInputStream(), deadlineNs);
            if (isTruncatedResponse(respBody)) {
                return TaiyiVoiceRewriter.Result.skip(
                        TaiyiVoiceRewriter.Status.SKIP_ERROR, elapsedMs(t0), "truncated_length");
            }
            String content = extractContentFromJson(respBody);
            if (content == null || content.trim().isEmpty()) {
                return TaiyiVoiceRewriter.Result.skip(
                        TaiyiVoiceRewriter.Status.SKIP_ERROR, elapsedMs(t0), "empty_openai_body");
            }
            String cleaned = VoiceUtteranceTracker.cleanModelOutput(content);
            if (cleaned.isEmpty() || cleaned.equals(rawText) || cleaned.trim().equals(rawText.trim())) {
                return TaiyiVoiceRewriter.Result.skip(
                        TaiyiVoiceRewriter.Status.SKIP_UNCHANGED, elapsedMs(t0), "unchanged");
            }
            return TaiyiVoiceRewriter.Result.ok(cleaned, elapsedMs(t0));
        } catch (SocketTimeoutException ste) {
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_TIMEOUT, elapsedMs(t0), "openai_timeout");
        } catch (Throwable t) {
            return TaiyiVoiceRewriter.Result.skip(
                    TaiyiVoiceRewriter.Status.SKIP_ERROR, elapsedMs(t0),
                    "openai_" + t.getClass().getSimpleName());
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) { }
            }
        }
    }

    private static String readAll(InputStream is, long deadlineNs) throws Exception {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder(512);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            char[] buf = new char[2048];
            int n;
            while ((n = br.read(buf)) > 0) {
                if (System.nanoTime() > deadlineNs) {
                    throw new SocketTimeoutException("total_read_deadline");
                }
                sb.append(buf, 0, n);
                if (sb.length() > 131072) break;
            }
        }
        return sb.toString();
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }
}

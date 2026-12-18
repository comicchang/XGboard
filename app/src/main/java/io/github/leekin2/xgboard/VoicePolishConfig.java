package io.github.leekin2.xgboard;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 语音润色上游配置与分发器（持久化在 XGboard 进程私有 SharedPreferences 中，
 * 避免 API Key 暴露到全局可读的 XSharedPreferences）。
 */
public final class VoicePolishConfig {

    public static final String PREF_NAME = "xgboard_voice_polish";
    public static final String KEY_UPSTREAM = "upstream";
    public static final String KEY_OPENAI_BASE_URL = "openai_base_url";
    public static final String KEY_OPENAI_API_KEY = "openai_api_key";
    public static final String KEY_OPENAI_MODEL = "openai_model";

    public enum Upstream {
        TAIYI_LOCAL("taiyi_local"),
        OPENAI_COMPAT("openai_compat");

        public final String id;

        Upstream(String id) {
            this.id = id;
        }

        public static Upstream fromId(String id) {
            if (OPENAI_COMPAT.id.equals(id)) return OPENAI_COMPAT;
            return TAIYI_LOCAL;
        }
    }

    public static final class OpenAiSettings {
        public final String baseUrl;
        public final String apiKey;
        public final String model;

        public OpenAiSettings(String baseUrl, String apiKey, String model) {
            this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
            this.apiKey = apiKey == null ? "" : apiKey.trim();
            this.model = model == null ? "" : model.trim();
        }
    }

    private VoicePolishConfig() { }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static Upstream getUpstream(Context ctx) {
        if (ctx == null) return Upstream.TAIYI_LOCAL;
        try {
            return Upstream.fromId(prefs(ctx).getString(KEY_UPSTREAM, Upstream.TAIYI_LOCAL.id));
        } catch (Throwable ignored) {
            return Upstream.TAIYI_LOCAL;
        }
    }

    public static void setUpstream(Context ctx, Upstream upstream) {
        if (ctx == null || upstream == null) return;
        prefs(ctx).edit().putString(KEY_UPSTREAM, upstream.id).apply();
    }

    public static OpenAiSettings getOpenAiSettings(Context ctx) {
        if (ctx == null) {
            return new OpenAiSettings(OpenAiVoiceRewriter.DEFAULT_BASE_URL, "", OpenAiVoiceRewriter.DEFAULT_MODEL);
        }
        SharedPreferences sp = prefs(ctx);
        String url = sp.getString(KEY_OPENAI_BASE_URL, OpenAiVoiceRewriter.DEFAULT_BASE_URL);
        String key = sp.getString(KEY_OPENAI_API_KEY, "");
        String model = sp.getString(KEY_OPENAI_MODEL, OpenAiVoiceRewriter.DEFAULT_MODEL);
        return new OpenAiSettings(url, key, model);
    }

    public static void saveOpenAiSettings(Context ctx, String baseUrl, String apiKey, String model) {
        if (ctx == null) return;
        prefs(ctx).edit()
                .putString(KEY_OPENAI_BASE_URL, baseUrl == null ? "" : baseUrl.trim())
                .putString(KEY_OPENAI_API_KEY, apiKey == null ? "" : apiKey.trim())
                .putString(KEY_OPENAI_MODEL, model == null ? "" : model.trim())
                .apply();
    }

    /** 按当前所选上游执行文本整理（供 VoicePolishProvider 与设置页测试对话框共用）。 */
    public static TaiyiVoiceRewriter.Result dispatchRewrite(
            Context ctx, String rawText, String taiyiApiOverride) {
        Upstream up = getUpstream(ctx);
        if (up == Upstream.OPENAI_COMPAT) {
            OpenAiSettings cfg = getOpenAiSettings(ctx);
            return OpenAiVoiceRewriter.rewrite(
                    cfg.baseUrl, cfg.apiKey, cfg.model, rawText, OpenAiVoiceRewriter.DEFAULT_TIMEOUT_MS);
        }
        String api = (taiyiApiOverride != null && !taiyiApiOverride.trim().isEmpty())
                ? taiyiApiOverride.trim()
                : TaiyiVoiceRewriter.DEFAULT_API;
        return TaiyiVoiceRewriter.rewrite(ctx, rawText, api, TaiyiVoiceRewriter.DEFAULT_TIMEOUT_MS);
    }
}

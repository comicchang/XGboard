package io.github.leekin2.xgboard;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * XGboard 伴侣进程本地 Binder 代理：替 Gboard 进程代调本机 {@code com.xiaomi.aiservice}
 * 端侧整理，避免把端侧 SDK 载入 Gboard 进程或因 Gboard 缺少权限/包可见性失败。
 *
 * <p>隐私边界：仅内存转发，不记录任何用户输入明文，不落盘。
 */
public final class VoicePolishProvider extends ContentProvider {

    public static final String AUTHORITY = "io.github.leekin2.xgboard.voicepolish";
    public static final String METHOD_REWRITE = "rewrite";

    public static Uri contentUri() {
        return Uri.parse("content://" + AUTHORITY);
    }
    public static final String METHOD_SELF_TEST = "self_test";

    public static final String EXTRA_RAW_TEXT = "raw_text";
    public static final String EXTRA_OUT_TEXT = "out_text";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_REASON = "reason";
    public static final String EXTRA_LATENCY_MS = "latency_ms";

    private static final String MODULE_PKG = "io.github.leekin2.xgboard";
    private static final String GBOARD_PKG = "com.google.android.inputmethod.latin";

    @Override
    public boolean onCreate() {
        return true;
    }

    /** 严格校验调用方包名白名单：仅允许 Gboard 与本模块自身调用，杜绝 shell/第三方应用盗用上游 API Key。 */
    static boolean isAllowedCaller(String caller) {
        return GBOARD_PKG.equals(caller) || MODULE_PKG.equals(caller);
    }

    static boolean isAllowedSelfTestCaller(String caller) {
        return MODULE_PKG.equals(caller);
    }

    private static Bundle deniedBundle() {
        Bundle denied = new Bundle();
        denied.putString(EXTRA_STATUS, TaiyiVoiceRewriter.Status.SKIP_UNAUTHORIZED.name());
        denied.putString(EXTRA_REASON, "caller_denied");
        denied.putLong(EXTRA_LATENCY_MS, 0L);
        return denied;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = getContext();
        if (ctx == null) return null;

        if (METHOD_REWRITE.equals(method)) {
            if (!isAllowedCaller(getCallingPackage())) {
                return deniedBundle();
            }
            String rawText = extras != null ? extras.getString(EXTRA_RAW_TEXT, "") : "";
            String api = (arg != null && !arg.trim().isEmpty()) ? arg.trim() : TaiyiVoiceRewriter.DEFAULT_API;
            VoicePolishConfig.Upstream upstream = VoicePolishConfig.getUpstream(ctx);
            TaiyiVoiceRewriter.Result r = VoicePolishConfig.dispatchRewrite(ctx, rawText, api);
            Bundle out = new Bundle();
            out.putString("upstream", upstream.id);
            out.putString(EXTRA_STATUS, r.status.name());
            out.putString(EXTRA_REASON, r.reason);
            out.putLong(EXTRA_LATENCY_MS, r.latencyMs);
            if (r.isOk()) {
                out.putString(EXTRA_OUT_TEXT, r.text);
            }
            return out;
        }

        if (METHOD_SELF_TEST.equals(method)) {
            if (!isAllowedSelfTestCaller(getCallingPackage())) {
                return deniedBundle();
            }
            String api = (arg != null && !arg.trim().isEmpty()) ? arg.trim() : TaiyiVoiceRewriter.DEFAULT_API;
            VoicePolishConfig.Upstream upstream = VoicePolishConfig.getUpstream(ctx);
            TaiyiVoiceRewriter.Result r = VoicePolishConfig.dispatchRewrite(
                    ctx,
                    "嗯那个明天早上九点不对十点开会然后下午两点评审方案最后五点提交报告",
                    api);
            Bundle out = new Bundle();
            out.putString("upstream", upstream.id);
            out.putString("api", api);
            out.putString(EXTRA_STATUS, r.status.name());
            out.putString(EXTRA_REASON, r.reason);
            out.putLong(EXTRA_LATENCY_MS, r.latencyMs);
            out.putInt("out_len", r.text == null ? 0 : r.text.length());
            if (r.isOk()) {
                out.putString("sample_out", r.text);
            }
            return out;
        }
        return null;
    }

    @Override
    public Cursor query(Uri u, String[] p, String s, String[] sa, String so) { return null; }

    @Override
    public String getType(Uri u) { return null; }

    @Override
    public Uri insert(Uri u, ContentValues v) { return null; }

    @Override
    public int delete(Uri u, String s, String[] sa) { return 0; }

    @Override
    public int update(Uri u, ContentValues v, String s, String[] sa) { return 0; }
}

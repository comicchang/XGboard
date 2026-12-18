package io.github.leekin2.xgboard;

/** XGboard's own switches (remote preferences group "xgboard"), shared by the hooks and the UI. */
public final class Prefs {
    public static final String GROUP = "xgboard";
    public static final String GLASS = "pref_frosted_glass_enabled";
    public static final String GLASS_OPACITY = "pref_frosted_glass_custom_opacity";
    public static final String GLASS_BLUR = "pref_frosted_glass_blur_radius_px";
    public static final String GLASS_THEME = "xgboard_glass_theme";
    public static final String COMPACT_BAR = "xgboard_compact_bar";
    /** 消除底部挖孔/安全区导致的不可调底部死区（如折叠屏倒持场景）。 */
    public static final String REMOVE_BOTTOM_CUTOUT = "xgboard_remove_bottom_cutout";
    /** Enhanced HyperOS bar functions (see KashiBridge). */
    public static final String KASHI_BAR = "xgboard_kashi_bar";
    public static final String BAR_GLASS = "xgboard_bar_glass";
    public static final String GRAMMAR = "xgboard_flag_grammar";
    public static final String INLINE = "xgboard_flag_inline";
    public static final String KEY_SHAPE = "xgboard_flag_key_shape";
    public static final String TRACKPAD = "xgboard_flag_trackpad";
    public static final String HAPTICS = "xgboard_flag_haptics";
    public static final String CLOSE_SUGGESTIONS = "xgboard_flag_close_suggestions";
    public static final String BT_MIC = "xgboard_flag_bt_mic";
    public static final String AI_WRITING = "xgboard_flag_ai_writing";
    public static final String ADV_VOICE = "xgboard_flag_adv_voice";
    public static final String RAMBLER = "xgboard_flag_rambler";
    public static final String RAMBLER_VERBATIM = "xgboard_flag_rambler_verbatim";
    public static final String EMOJI_KITCHEN = "xgboard_flag_emoji_kitchen";
    public static final String EMOJI_EXTRAS = "xgboard_flag_emoji_extras";
    public static final String TRANSLATE_UNLIMIT = "xgboard_flag_translate_unlimit";
    public static final String PIXEL_EXTRAS = "xgboard_flag_pixel_extras";
    public static final String FOLDABLE_SPLIT = "xgboard_flag_foldable_split";
    public static final String SWIPE_DISMISS = "xgboard_swipe_dismiss";
    public static final String SHIFT_DELETE = "xgboard_shift_delete";
    /** Bumped by the "apply glass theme" button. */
    public static final String THEME_REQUEST = "xgboard_theme_request";
    /** Extra space under the keyboard, in dp. */
    public static final String BOTTOM_PADDING = "xgboard_bottom_padding";
    /** 中文拼音按数字键或切数字面板（?123）时原样上屏原始字母，不按首候选汉字上屏。 */
    public static final String PINYIN_DIGIT_RAW = "xgboard_pinyin_digit_raw";
    /** 中文拼音点地球键切换语言/输入法时原样上屏原始字母，不按首候选汉字上屏。 */
    public static final String PINYIN_GLOBE_RAW = "xgboard_pinyin_globe_raw";
    /** Gboard 原生语音停麦后自动调用本机端侧小模型整理口语（无权限或不可用时静默跳过）。 */
    public static final String VOICE_POLISH = "xgboard_voice_polish";
    /** 语音润色上游配置镜像（存于 LSPosed API 100 RemotePreferences，供 Gboard 在伴侣进程未运行时直连调用）。 */
    public static final String VP_UPSTREAM = "xgboard_vp_upstream";
    public static final String VP_OPENAI_URL = "xgboard_vp_openai_url";
    public static final String VP_OPENAI_KEY = "xgboard_vp_openai_key";
    public static final String VP_OPENAI_MODEL = "xgboard_vp_openai_model";
    /** Maximum clipboard history items (0 = unlimited). */
    public static final String CLIPBOARD_LIMIT = "pref_clipboard_limit";
    public static final int DEFAULT_CLIPBOARD_LIMIT = 30;

    private Prefs() { }
}

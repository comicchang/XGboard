package io.github.leekin2.xgboard;

/**
 * 拼音点地球键切语言/输入法原样上屏的纯 Java 判定辅助（零 Android 依赖，可直接在 JVM 回归测试）。
 */
public final class PinyinGlobeRewrite {

    static final int KEYCODE_SWITCH_LANGUAGE = -10000;
    static final int KEYCODE_SWITCH_TO_NEXT_LANGUAGE = -10011;
    static final int KEYCODE_SHOW_SYSTEM_IME_PICKER = -10022;
    static final int KEYCODE_SWITCH_TO_NEXT_LANG_OR_IME = -10197;
    static final int KEYCODE_IME_COMMIT_TEXT = -10216;
    /** 对应 android.view.KeyEvent.KEYCODE_LANGUAGE_SWITCH。 */
    static final int KEYCODE_LANGUAGE_SWITCH = 204;

    static final long DEDUP_WINDOW_MS = 500L;

    private PinyinGlobeRewrite() {
    }

    /** 忽略重复上报的提交事件（IME_COMMIT_TEXT）与仅弹选择框的输入法列表键（SHOW_SYSTEM_IME_PICKER）。 */
    static boolean isIgnoredKeycode(int code) {
        return code == KEYCODE_IME_COMMIT_TEXT || code == KEYCODE_SHOW_SYSTEM_IME_PICKER;
    }

    /** 仅识别真正触发切换语言/输入法的地球键码。 */
    static boolean isLanguageSwitch(int code) {
        return code == KEYCODE_SWITCH_LANGUAGE
                || code == KEYCODE_SWITCH_TO_NEXT_LANGUAGE
                || code == KEYCODE_SWITCH_TO_NEXT_LANG_OR_IME
                || code == KEYCODE_LANGUAGE_SWITCH;
    }

    /** 组字文本为纯 ASCII 字母且包含至少一个拼音音节分隔符时返回 true。 */
    static boolean isPinyinWithSeparator(String s) {
        if (s == null || s.isEmpty()) return false;
        boolean hasLetter = false;
        boolean hasSep = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                hasLetter = true;
            } else if (c == '\'' || c == 'ʼ' || c == '’') {
                hasSep = true;
            } else {
                return false;
            }
        }
        return hasLetter && hasSep;
    }

    /** 剥离拼音音节分隔符，仅由字母与分隔符组成时返回纯字母串，否则返回 null。 */
    static String stripPinyinSeparators(String s) {
        if (s == null || s.isEmpty()) return null;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                sb.append(c);
            } else if (c != '\'' && c != 'ʼ' && c != '’') {
                return null;
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 判断 Android InputMethodSubtype 的语言标签/locale 是否为中文（zh*）。 */
    static boolean isChineseLanguageTag(String tag) {
        if (tag == null || tag.length() < 2) return false;
        char c0 = tag.charAt(0);
        char c1 = tag.charAt(1);
        if ((c0 != 'z' && c0 != 'Z') || (c1 != 'h' && c1 != 'H')) return false;
        return tag.length() == 2 || tag.charAt(2) == '-' || tag.charAt(2) == '_';
    }

    /** 仅在活跃拼音组字态下放行地球键原样上屏，防止误伤英文、土耳其语等拉丁键盘。 */
    static boolean isActivePinyinComposition(
            boolean cjkComposing,
            boolean pinyinSepComposing,
            boolean nonPinyinComposing,
            boolean chineseSubtype,
            String raw) {
        if (raw == null || raw.isEmpty()) return false;
        if (cjkComposing || pinyinSepComposing) return true;
        return chineseSubtype && !nonPinyinComposing;
    }

    static boolean isCommitFresh(long committedAtMs, long nowMs) {
        return committedAtMs != 0L && nowMs >= committedAtMs && nowMs - committedAtMs <= DEDUP_WINDOW_MS;
    }

    /** 地球键原样上屏后的 500ms 去重窗口内，屏蔽 Gboard 紧随其后的首候选汉字提交。 */
    static boolean shouldSuppressTrailingCjk(String commitText, long committedAtMs, long nowMs) {
        return isCommitFresh(committedAtMs, nowMs)
                && commitText != null && !commitText.isEmpty()
                && PinyinDigitRewrite.isCjkIdeographs(commitText);
    }
}

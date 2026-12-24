package io.github.leekin2.xgboard;

/**
 * PinyinGlobeRewrite 回归测试：语言切换键码、忽略键码（-10216 / -10022）、活跃拼音组字守卫与 500ms 去重窗口。
 */
public final class PinyinGlobeRewriteTest {

    private static int failures;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            failures++;
            System.out.println("FAIL: " + msg);
        }
    }

    private static void eqStr(String expected, String actual, String msg) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    public static void main(String[] args) {
        // 语言/输入法切换键码与忽略键码
        check(PinyinGlobeRewrite.isLanguageSwitch(-10000), "SWITCH_LANGUAGE");
        check(PinyinGlobeRewrite.isLanguageSwitch(-10011), "SWITCH_TO_NEXT_LANGUAGE");
        check(!PinyinGlobeRewrite.isLanguageSwitch(-10022), "SHOW_SYSTEM_IME_PICKER must not trigger commit");
        check(PinyinGlobeRewrite.isLanguageSwitch(-10197), "SWITCH_TO_NEXT_LANG_OR_IME");
        check(PinyinGlobeRewrite.isLanguageSwitch(PinyinGlobeRewrite.KEYCODE_LANGUAGE_SWITCH), "KEYCODE_LANGUAGE_SWITCH");
        check(PinyinGlobeRewrite.isIgnoredKeycode(-10216), "IME_COMMIT_TEXT ignored");
        check(PinyinGlobeRewrite.isIgnoredKeycode(-10022), "SHOW_SYSTEM_IME_PICKER ignored");
        check(!PinyinGlobeRewrite.isIgnoredKeycode(-10000), "SWITCH_LANGUAGE not ignored");

        // 活跃拼音组字态守卫
        check(PinyinGlobeRewrite.isPinyinWithSeparator("ce'shi"), "pinyin with apostrophe");
        eqStr("ceshi", PinyinGlobeRewrite.stripPinyinSeparators("ce'shi"), "strip separators");
        check(PinyinGlobeRewrite.isChineseLanguageTag("zh-CN"), "zh-CN tag");
        check(!PinyinGlobeRewrite.isChineseLanguageTag("en-US"), "en-US not Chinese");
        check(!PinyinGlobeRewrite.isChineseLanguageTag("tr"), "tr not Chinese");

        check(PinyinGlobeRewrite.isActivePinyinComposition(true, false, false, false, "ceshi"), "CJK composing active");
        check(PinyinGlobeRewrite.isActivePinyinComposition(false, true, false, false, "ceshi"), "Pinyin sep composing active");
        check(PinyinGlobeRewrite.isActivePinyinComposition(false, false, false, true, "ceshi"), "zh subtype without inline composing active");
        check(!PinyinGlobeRewrite.isActivePinyinComposition(false, false, true, false, "Hello"), "English composing skipped");
        check(!PinyinGlobeRewrite.isActivePinyinComposition(false, false, true, false, "aa"), "Turkish composing skipped");
        check(!PinyinGlobeRewrite.isActivePinyinComposition(false, false, true, true, "Hello"), "English mode under zh skipped");
        check(!PinyinGlobeRewrite.isActivePinyinComposition(false, false, false, false, "o"), "non-Chinese trailing letter skipped");

        // 500ms CJK 去重窗口
        check(PinyinGlobeRewrite.shouldSuppressTrailingCjk("测试", 1000L, 1500L), "at 500ms boundary suppressed");
        check(!PinyinGlobeRewrite.shouldSuppressTrailingCjk("测试", 1000L, 1501L), "past 500ms allowed");
        check(!PinyinGlobeRewrite.shouldSuppressTrailingCjk("ceshi", 1000L, 1100L), "ASCII never suppressed");

        if (failures > 0) {
            System.out.println("PinyinGlobeRewriteTest: " + failures + " FAILURES");
            System.exit(1);
        }
        System.out.println("PinyinGlobeRewriteTest: ALL PASSED");
    }
}

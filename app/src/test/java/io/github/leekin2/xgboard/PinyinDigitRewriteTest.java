package io.github.leekin2.xgboard;

/**
 * PinyinDigitRewrite decision regression tests: the "pinyin + digit -> raw letters + digits"
 * rewrite and every anti-collateral guard. Plain main() runner (the project ships no test
 * framework): run with
 *   javac -d /tmp/xg-test app/src/main/java/io/github/leekin2/xgboard/PinyinDigitRewrite.java \
 *         app/src/test/java/io/github/leekin2/xgboard/PinyinDigitRewriteTest.java
 *   java -cp /tmp/xg-test io.github.leekin2.xgboard.PinyinDigitRewriteTest
 */
public final class PinyinDigitRewriteTest {

    private static int failures;

    private static void eq(String expected, String actual, String msg) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            failures++;
            System.out.println("FAIL: " + msg);
        }
    }

    public static void main(String[] args) {
        // ===== Main request: pinyin composing + digit -> raw letters + digits =====
        eq("x2", PinyinDigitRewrite.rewrite("汉2", "x"), "single letter + single digit");
        eq("x256", PinyinDigitRewrite.rewrite("汉256", "x"), "single letter + multi-digit merge");
        eq("nihao2", PinyinDigitRewrite.rewrite("你好2", "nihao"), "whole word + digit");
        eq("xian2", PinyinDigitRewrite.rewrite("西安2", "xian"), "separators already stripped");
        eq("X2", PinyinDigitRewrite.rewrite("汉2", "X"), "uppercase raw preserved");
        eq("x２", PinyinDigitRewrite.rewrite("汉２", "x"), "full-width digit tail");

        // ===== Split-commit path (engines committing candidate then digits separately) =====
        eq("x", PinyinDigitRewrite.rewrite("汉", "x"), "tail-less candidate commit (digit-trigger gated)");
        eq("nihao", PinyinDigitRewrite.rewrite("你好", "nihao"), "tail-less whole word commit");

        // ===== Guard: empty/pure-digit commits never rewrite (digit run must not swallow all) =====
        eq(null, PinyinDigitRewrite.rewrite("", "x"), "empty commit");
        eq(null, PinyinDigitRewrite.rewrite("2", "x"), "pure digit commit");
        eq(null, PinyinDigitRewrite.rewrite("256", "x"), "pure multi-digit commit");

        // ===== Guard: no composing / raw must be pure letters =====
        eq(null, PinyinDigitRewrite.rewrite("汉2", null), "no composing");
        eq(null, PinyinDigitRewrite.rewrite("汉2", ""), "empty composing");
        eq(null, PinyinDigitRewrite.rewrite("汉2", "你hao"), "composing with CJK");
        eq(null, PinyinDigitRewrite.rewrite("汉2", "x2"), "composing with digits");

        // ===== Guard: raw passthrough (English paths) never rewrites =====
        eq(null, PinyinDigitRewrite.rewrite("x2", "x"), "raw + digits (English) untouched");
        eq(null, PinyinDigitRewrite.rewrite("X2", "x"), "case-variant raw untouched");
        eq(null, PinyinDigitRewrite.rewrite("x", "x"), "raw commit untouched");

        // ===== Guard: candidate face must be pure CJK =====
        eq(null, PinyinDigitRewrite.rewrite("iphone2", "iph"), "English candidate untouched");
        eq(null, PinyinDigitRewrite.rewrite("小米SU72", "xiaomi"), "mixed letter/digit face untouched");
        eq(null, PinyinDigitRewrite.rewrite("汉。2", "x"), "punctuation face untouched");
        eq(null, PinyinDigitRewrite.rewrite("。", "x"), "pure punctuation face untouched");

        // ===== Character helpers =====
        check(PinyinDigitRewrite.isDigit('0') && PinyinDigitRewrite.isDigit('9'), "half-width digits");
        check(PinyinDigitRewrite.isDigit('０') && PinyinDigitRewrite.isDigit('９'), "full-width digits");
        check(!PinyinDigitRewrite.isDigit('a') && !PinyinDigitRewrite.isDigit('。'), "non-digits");
        check(PinyinDigitRewrite.isLatinLetters("xian"), "lowercase letters");
        check(PinyinDigitRewrite.isLatinLetters("Xian"), "mixed-case letters");
        check(!PinyinDigitRewrite.isLatinLetters("xi'an"), "separator is not a letter");
        check(!PinyinDigitRewrite.isLatinLetters("x2"), "digit is not a letter");
        check(PinyinDigitRewrite.isCjkIdeographs("你好"), "CJK ideographs");
        check(!PinyinDigitRewrite.isCjkIdeographs("你好。"), "punctuation is not ideographs");
        check(!PinyinDigitRewrite.isCjkIdeographs("汉a"), "letter is not ideographs");

        if (failures > 0) {
            System.out.println("PinyinDigitRewriteTest: " + failures + " FAILURES");
            System.exit(1);
        }
        System.out.println("PinyinDigitRewriteTest: ALL PASSED");
    }
}

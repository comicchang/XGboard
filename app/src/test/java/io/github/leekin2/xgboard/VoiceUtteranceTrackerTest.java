package io.github.leekin2.xgboard;

/**
 * 语音停麦段落提取、输出清洗与替换安全门禁单测（零外部测试框架依赖，与 PinyinDigitRewriteTest 保持一致）。
 */
public final class VoiceUtteranceTrackerTest {

    private static int passed;
    private static int failures;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            failures++;
            System.out.println("FAIL: " + msg);
        } else {
            passed++;
        }
    }

    private static void eq(String expected, String actual, String msg) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        } else {
            passed++;
        }
    }

    public static void main(String[] args) {
        VoiceUtteranceTracker.UtteranceSnapshot s1 = VoiceUtteranceTracker.extractUtterance(
                "会议纪要：", "会议纪要：第一确认接口第二跑通单测第三装机验证", 8, 2000);
        check(s1 != null, "前文追加应提取新增部分");
        if (s1 != null) {
            eq("第一确认接口第二跑通单测第三装机验证", s1.utterance, "新增文本匹配");
            check(s1.utterance.length() == s1.deleteCount, "deleteCount 等于新增文本长度");
        }

        VoiceUtteranceTracker.UtteranceSnapshot s2 = VoiceUtteranceTracker.extractUtterance(
                "备注 ", "备注第一检查日志第二提交代码", 8, 2000);
        check(s2 != null, "允许前文尾部 <=3 字符微调");
        if (s2 != null) {
            eq("第一检查日志第二提交代码", s2.utterance, "微调后新增文本匹配");
        }

        check(VoiceUtteranceTracker.extractUtterance("你好，", "你好，好的", 8, 2000) == null,
                "短于 minChars 应静默跳过");
        check(VoiceUtteranceTracker.extractUtterance("完全不同的前文", "新输入框超过八个字测试", 8, 2000) == null,
                "基线不匹配必须放弃提取");

        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 400; i++) big.append("零一二三四五六七八九");
        String base4000 = big.toString();
        String tail = "第一整理需求第二联调接口第三验证回归";
        String shifted = base4000.substring(tail.length()) + tail;
        VoiceUtteranceTracker.UtteranceSnapshot sWin = VoiceUtteranceTracker.extractUtterance(
                base4000, shifted, 8, 2000);
        check(sWin != null, "4000 字符窗口滑动应命中尾部重叠");
        if (sWin != null) {
            eq(tail, sWin.utterance, "窗口滑动新增文本匹配");
        }

        eq("1. 买菜\n2. 开会",
                VoiceUtteranceTracker.cleanModelOutput("<think>推理</think>\n1. 买菜\n2. 开会\n"),
                "剥离 think 标签");
        eq("", VoiceUtteranceTracker.cleanModelOutput("<think>未闭合思考"), "未闭合 think 清空");
        eq("1. 第一步\n2. 第二步",
                VoiceUtteranceTracker.cleanModelOutput("```text\n1. 第一步\n2. 第二步\n```"),
                "剥离三反引号围栏");

        VoiceUtteranceTracker.UtteranceSnapshot snap = VoiceUtteranceTracker.extractUtterance(
                "待办：", "待办：第一检查驱动第二验证发现第三提交代码", 8, 2000);
        check(snap != null, "替换快照构造成功");
        if (snap != null) {
            String organized = "1. 检查驱动\n2. 验证发现\n3. 提交代码";
            check(VoiceUtteranceTracker.canSafelyReplace(snap.expectedBeforeCursor, snap, organized),
                    "光标未动且整理有效应允许替换");
            check(!VoiceUtteranceTracker.canSafelyReplace(snap.expectedBeforeCursor + "手打", snap, organized),
                    "用户手打后必须拒绝替换");
            check(!VoiceUtteranceTracker.canSafelyReplace(snap.expectedBeforeCursor, snap, snap.utterance),
                    "无变化输出不应替换");
            StringBuilder huge = new StringBuilder();
            for (int i = 0; i < 5000; i++) huge.append('字');
            check(!VoiceUtteranceTracker.canSafelyReplace(snap.expectedBeforeCursor, snap, huge.toString()),
                    "异常超长输出必须拦截");
        }

        if (failures > 0) {
            System.out.println("FAILED: " + failures + " / " + (passed + failures));
            System.exit(1);
        }
        System.out.println("ALL " + passed + " VOICE UTTERANCE ASSERTIONS PASSED");
    }
}

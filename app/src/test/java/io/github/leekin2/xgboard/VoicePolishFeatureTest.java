package io.github.leekin2.xgboard;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 语音润色全链路核心状态机与安全契约单测（覆盖红队 Round 1 全部回归项）。
 */
public final class VoicePolishFeatureTest {

    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERT FAILED: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        // 1. 历史栈：预置 -> 润色 -> 撤销 -> 重做 -> 手动编辑 -> 重置
        VoicePolishHistory h = new VoicePolishHistory("预置原文");
        check("预置原文".equals(h.getText()), "initial text");
        check(!h.canUndo() && !h.canRedo(), "initial stacks empty");

        h.applyPolish("1. 润色结果");
        check("1. 润色结果".equals(h.getText()), "polished text replaced in-place");
        check(h.canUndo() && !h.canRedo(), "can undo after polish");

        check(h.undo(), "undo returns true");
        check("预置原文".equals(h.getText()), "undo restores original");
        check(!h.canUndo() && h.canRedo(), "can redo after undo");

        check(h.redo(), "redo returns true");
        check("1. 润色结果".equals(h.getText()), "redo restores polished");
        check(h.canUndo() && !h.canRedo(), "redo clears redoStack");

        check(h.undo(), "undo before manual edit");
        check(h.canRedo(), "redo available before manual edit");
        h.onUserEdit("预置原文A");
        h.onUserEdit("预置原文AB");
        h.onUserEdit("预置原文ABC");
        check("预置原文ABC".equals(h.getText()), "manual edits applied");
        check(!h.canRedo(), "manual edit clears redo stack");
        check(h.canUndo(), "manual edit pushable for undo");

        h.applyPolish("整理后的ABC");
        check("整理后的ABC".equals(h.getText()), "second polish");
        check(h.undo() && "预置原文ABC".equals(h.getText()), "undo back to edited input");
        check(h.undo() && "预置原文".equals(h.getText()), "second undo back to preset");

        h.onUserEdit("临时内容");
        h.resetToPreset("预置原文");
        check("预置原文".equals(h.getText()), "reset restores preset");
        check(h.undo() && "临时内容".equals(h.getText()), "reset can be undone");

        // 2. OpenAI Base URL 规范化 + HTTPS 强制 + 仅回环允许 HTTP
        check("https://api.openai.com/v1/chat/completions".equals(
                OpenAiVoiceRewriter.resolveEndpoint("https://api.openai.com/v1")), "v1 base");
        check("https://api.openai.com/v1/chat/completions".equals(
                OpenAiVoiceRewriter.resolveEndpoint("https://api.openai.com/v1/")), "v1 trailing slash");
        check("https://api.deepseek.com/v1/chat/completions".equals(
                OpenAiVoiceRewriter.resolveEndpoint("https://api.deepseek.com")), "bare host");
        check("https://open.bigmodel.cn/api/paas/v4/chat/completions".equals(
                OpenAiVoiceRewriter.resolveEndpoint("https://open.bigmodel.cn/api/paas/v4")), "v4 base");
        check("https://example.com/custom/chat/completions".equals(
                OpenAiVoiceRewriter.resolveEndpoint("https://example.com/custom/chat/completions")), "full endpoint");
        check("".equals(OpenAiVoiceRewriter.resolveEndpoint("   ")), "blank url");

        check(OpenAiVoiceRewriter.isAllowedEndpointUrl("https://api.deepseek.com/v1/chat/completions"),
                "remote https allowed");
        check(!OpenAiVoiceRewriter.isAllowedEndpointUrl("http://api.deepseek.com/v1/chat/completions"),
                "remote http rejected");
        check(OpenAiVoiceRewriter.isAllowedEndpointUrl("http://127.0.0.1:11434/v1/chat/completions"),
                "loopback 127.0.0.1 http allowed");
        check(OpenAiVoiceRewriter.isAllowedEndpointUrl("http://localhost:8080/v1/chat/completions"),
                "loopback localhost http allowed");
        check(!OpenAiVoiceRewriter.isAllowedEndpointUrl("ftp://example.com/v1/chat/completions"),
                "non-http scheme rejected");

        // 3. OpenAI 截断保护（桌面 android.jar 的 org.json 为 Stub/returnDefaultValues 时跳过，真实 JSON 实现时全量校验）
        boolean hasRealOrgJson = false;
        try {
            hasRealOrgJson = "1".equals(new org.json.JSONObject("{\"a\":\"1\"}").optString("a", ""));
        } catch (Throwable ignored) { }
        if (hasRealOrgJson) {
            String truncatedJson = "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"半截文\"}}]}";
            check(OpenAiVoiceRewriter.isTruncatedResponse(truncatedJson), "detects length truncation");
            check(OpenAiVoiceRewriter.extractContentFromJson(truncatedJson) == null,
                    "rejects truncated content");
            String okJson = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"完整结果\"}}]}";
            check(!OpenAiVoiceRewriter.isTruncatedResponse(okJson), "stop not truncated");
            check("完整结果".equals(OpenAiVoiceRewriter.extractContentFromJson(okJson)), "extracts normal content");
        }

        // 4. Provider 调用方白名单（严格仅允许 Gboard 与本模块，拒绝 shell/root/第三方）
        check(VoicePolishProvider.isAllowedCaller("com.google.android.inputmethod.latin"), "allow gboard");
        check(VoicePolishProvider.isAllowedCaller("io.github.leekin2.xgboard"), "allow self");
        check(!VoicePolishProvider.isAllowedCaller("com.android.shell"), "deny shell");
        check(!VoicePolishProvider.isAllowedCaller("root"), "deny root");
        check(!VoicePolishProvider.isAllowedCaller("com.thirdparty.evil"), "deny 3p app");
        check(!VoicePolishProvider.isAllowedCaller(null), "deny null caller");
        check(VoicePolishProvider.isAllowedSelfTestCaller("io.github.leekin2.xgboard"), "allow self_test from self");
        check(!VoicePolishProvider.isAllowedSelfTestCaller("com.google.android.inputmethod.latin"), "deny self_test from gboard");

        // 5. 流式 ASR 合并（含纠错改写/局部重叠）与上下文拼接（含中英标点）
        check("今天开会明天评审".equals(
                VoiceUtteranceTracker.mergeAsrTranscript("今天开会", "明天评审")), "cjk merge");
        check("今天开会明天评审".equals(
                VoiceUtteranceTracker.mergeAsrTranscript("今天开会", "今天开会明天评审")), "prefix interim");
        check("今天开会".equals(
                VoiceUtteranceTracker.mergeAsrTranscript("今天开会", "开会")), "suffix interim");
        check("今天在开会".equals(
                VoiceUtteranceTracker.mergeAsrTranscript("今天开会", "今天在开会")), "asr revision no dup");
        check("明天下午两点".equals(
                VoiceUtteranceTracker.mergeAsrTranscript("明天下午", "下午两点")), "partial overlap");
        check("hello world".equals(
                VoiceUtteranceTracker.mergeAsrTranscript("hello", "world")), "latin space");

        check("1. 早上开会".equals(
                VoiceUtteranceTracker.stitchSurroundingText("", "", "1. 早上开会")), "empty surrounding");
        check("前置内容：1. 早上开会".equals(
                VoiceUtteranceTracker.stitchSurroundingText("前置内容：", "", "1. 早上开会")), "cjk punct");
        check("你好世界再见".equals(
                VoiceUtteranceTracker.stitchSurroundingText("你好", "再见", "世界")), "cjk surrounding");
        check("hello world again".equals(
                VoiceUtteranceTracker.stitchSurroundingText("hello", "again", "world")), "latin surrounding");
        check("hello world,".equals(
                VoiceUtteranceTracker.stitchSurroundingText("hello", ",", "world")), "ascii comma no leading space");
        check("(ok)".equals(
                VoiceUtteranceTracker.stitchSurroundingText("(", ")", "ok")), "ascii parens no inner spaces");

        // 6. 停麦后快打逗号 / 编辑检测（防过期 INTENT_EDIT_HISTORY 覆盖）
        check(VoiceUtteranceTracker.isSurroundingStillIntact("已有内容", "已有内容", 4000), "intact exact");
        check(!VoiceUtteranceTracker.isSurroundingStillIntact("已有内容", "已有内容，", 4000), "fast comma detected");
        check(!VoiceUtteranceTracker.isSurroundingStillIntact("已有内容", "新内容", 4000), "cursor edit detected");
        check(!VoiceUtteranceTracker.isSurroundingStillIntact("已有内容", null, 4000), "null ic fails closed");
        // R3 P0-3 回归：Backspace 删回同后缀绝不能误判 intact；精确 windowSize 截断才允许后缀对齐
        check(!VoiceUtteranceTracker.isSurroundingStillIntact("abcabc", "abc", 4000),
                "backspace to repeated suffix rejected");
        check(!VoiceUtteranceTracker.isSurroundingStillIntact("abc", "abcabc", 4000),
                "typed repeated prefix rejected");
        check(VoiceUtteranceTracker.isSurroundingStillIntact("XXabcdef", "abcdef", 6),
                "exact windowSize truncation allowed");
        check(!VoiceUtteranceTracker.isSurroundingStillIntact("XXabcdef", "cdef", 6),
                "shorter than windowSize suffix rejected");

        // R3 P0-4 回归：baseline == null 时必须 fail-closed 放弃提取，绝不误删已有全文
        check(VoiceUtteranceTracker.extractUtterance(null, "已有正文超过十个字绝不能被当作本次语音", 1, 2000) == null,
                "null baseline fails closed");

        // 7. RamblerSessionState 状态机：正常单包共存 final+interim -> 恰好一次 j + 一次 i
        RamblerSessionState s1 = new RamblerSessionState(1, "pkg#1", "cb1", "前文", "");
        s1.onAsrSegments("第一句", "第二句", "rawObj");
        check("第一句第二句".equals(s1.buildRawTranscript()), "same-packet final+interim preserved");
        check("rawObj".equals(s1.getLastRawAaks()), "raw fallback saved");
        check(s1.tryClaimFinish(), "first claim succeeds");
        check(!s1.tryClaimFinish(), "second claim rejected");
        AtomicInteger jCnt = new AtomicInteger();
        AtomicInteger iCnt = new AtomicInteger();
        check(s1.commitAndStopAtomically(jCnt::incrementAndGet, iCnt::incrementAndGet), "atomic commit succeeds");
        check(jCnt.get() == 1 && iCnt.get() == 1, "exactly one j and one i");
        check(!s1.cancelAndClaimStop(), "cancel after commit does not double-stop");

        // 8. 取消竞态：取消后绝不再调用 j（杜绝 i -> j）
        RamblerSessionState s2 = new RamblerSessionState(2, "pkg#1", "cb2", "", "");
        s2.onAsrSegments("说了一半", "", "raw2");
        check(s2.tryClaimFinish(), "finish claimed");
        AtomicInteger j2 = new AtomicInteger();
        AtomicInteger i2 = new AtomicInteger();
        check(s2.cancelAndClaimStop(), "cancel claims stop first");
        i2.incrementAndGet();
        check(!s2.commitAndStopAtomically(j2::incrementAndGet, i2::incrementAndGet),
                "commit blocked after cancel");
        check(j2.get() == 0 && i2.get() == 1, "zero j and exactly one i after cancel");

        // 9. 重试附着：保留已累积定稿，跨输入框或前后文变化拒绝附着
        RamblerSessionState s3 = new RamblerSessionState(3, "pkg#1", "cb3a", "前文", "后文", false);
        s3.onAsrSegments("已说前半句", "", "raw3");
        check(s3.tryAttachRetry("cb3b", "pkg#1", "前文", "后文", false), "retry attaches on same editor and context");
        check("cb3b".equals(s3.getRealCb()), "retry updates callback");
        s3.onAsrSegments("后半句", "", "raw3b");
        check("已说前半句后半句".equals(s3.buildRawTranscript()), "retry preserves prior finals");
        check(!s3.tryAttachRetry("cb3c", "pkg#2", "前文", "后文", false), "retry rejects different editor");
        check(!s3.tryAttachRetry("cb3d", "pkg#1", "改过的前文", "后文", false), "retry rejects changed beforeCursor");
        check(!s3.tryAttachRetry("cb3e", "pkg#1", "前文", "后文", true), "retry rejects changed directCommitOnly");

        // 10. 无转写错误路径：stop 仍能精确送达一次
        RamblerSessionState s4 = new RamblerSessionState(4, "pkg#1", "cb4", "", "");
        AtomicInteger i4 = new AtomicInteger();
        check(s4.deliverStopOnlyOnce(i4::incrementAndGet), "first stop delivered");
        check(!s4.deliverStopOnlyOnce(i4::incrementAndGet), "duplicate stop suppressed");
        check(i4.get() == 1, "exactly one stop on error");

        // 11. Round 2 回归：重复 finish（如 salvage 后再收到 stop）不得早送 stop 阻断正常提交
        RamblerSessionState s5 = new RamblerSessionState(5, "pkg#1", "cb5", "前文", "");
        s5.onAsrSegments("重要内容", "", "raw5");
        check(s5.tryClaimFinish(), "first finish claims worker");
        check(s5.isFinishDispatched(), "finishDispatched flag set");
        check(!s5.tryClaimFinish(), "second finish rejected");
        check(!s5.isStopDelivered(), "second finish did NOT prematurely set stopDelivered");
        AtomicInteger j5 = new AtomicInteger();
        AtomicInteger i5 = new AtomicInteger();
        check(s5.commitAndStopAtomically(j5::incrementAndGet, i5::incrementAndGet),
                "worker commit still succeeds after duplicate finish");
        check(j5.get() == 1 && i5.get() == 1, "exactly one j and one i after dup finish");

        // 12. Round 2 回归：directCommitOnly 标记（选区/不可读上下文）不丢失会话
        RamblerSessionState s6 = new RamblerSessionState(6, "pkg#1", "cb6", "", "", true);
        check(s6.directCommitOnly, "directCommitOnly preserved");
        s6.onAsrSegments("选区替换语音", "", "raw6");
        check("选区替换语音".equals(s6.buildRawTranscript()), "directCommitOnly retains transcript");

        // 13. Round 3 P1-1 回归：nativeFallback 标记后禁止二次提交或附着重试
        RamblerSessionState s7 = new RamblerSessionState(7, "pkg#1", "cb7", "", "", false);
        s7.onAsrSegments("已放行原生包", "", "raw7");
        s7.markNativeFallback();
        check(s7.isNativeFallback(), "nativeFallback flag set");
        check(!s7.tryClaimFinish(), "nativeFallback blocks finish claim");
        check(!s7.tryAttachRetry("cb7b", "pkg#1", "", "", false), "nativeFallback blocks retry");

        // 14. Round 3 P1-2 回归：无转写错误标记后禁止后续重试附着或重复 finish
        RamblerSessionState s8 = new RamblerSessionState(8, "pkg#1", "cb8", "", "", false);
        s8.markErroredNoTranscript();
        check(s8.isErroredNoTranscript(), "erroredNoTranscript flag set");
        check(!s8.tryClaimFinish(), "erroredNoTranscript blocks finish claim");
        check(!s8.tryAttachRetry("cb8b", "pkg#1", "", "", false), "erroredNoTranscript blocks retry");

        // 15. Round 4 P0-1 回归：已派发润色 worker 期间用户取消，必须立刻取消且绝不发生幽灵提交
        RamblerSessionState s9 = new RamblerSessionState(9, "pkg#1", "cb9", "前文", "后文", false);
        Object recogA = new Object();
        Object recogB = new Object();
        s9.bindRecognizer(recogA);
        check(s9.matchesRecognizer(recogA), "matches bound recognizer");
        check(!s9.matchesRecognizer(recogB), "rejects different recognizer");
        check(!s9.matchesRecognizer(null), "rejects null recognizer");
        s9.onAsrSegments("待润色文本", "", "raw9");
        check(s9.tryClaimFinish(), "finish dispatched to worker");
        check(s9.isFinishDispatched() && !s9.isStopDelivered(), "in-flight worker state");
        // 用户在 worker 等待期间取消（recog.h / recog.e）
        check(s9.cancelAndClaimStop(), "cancel during in-flight worker claims sole stop");
        check(s9.isCancelled() && s9.isStopDelivered(), "cancelled and stop delivered");
        AtomicInteger j9 = new AtomicInteger();
        AtomicInteger i9 = new AtomicInteger();
        check(!s9.commitAndStopAtomically(j9::incrementAndGet, i9::incrementAndGet),
                "worker completion blocked after in-flight cancel");
        check(j9.get() == 0 && i9.get() == 0, "zero ghost commit and zero duplicate stop");

        // 16. Round 4 P1-2 回归：afterCursor 一致性校验（防止覆盖光标后新内容）
        check(VoiceUtteranceTracker.isAfterCursorStillIntact("后文", "后文", 4000), "after exact");
        check(!VoiceUtteranceTracker.isAfterCursorStillIntact("后文", "新后文", 4000), "after edited rejected");
        check(!VoiceUtteranceTracker.isAfterCursorStillIntact("后文", null, 4000), "after null fails closed");
        check(VoiceUtteranceTracker.isAfterCursorStillIntact("abcdefXX", "abcdef", 6),
                "after exact windowSize truncation allowed");
        check(!VoiceUtteranceTracker.isAfterCursorStillIntact("abcdefXX", "abcd", 6),
                "after shorter prefix rejected");

        // 17. Round 4 P1-3 回归：长文档含重复模板段落时，锚点必须足够长且唯一，拒绝误删正文
        StringBuilder dupBase = new StringBuilder();
        for (int k = 0; k < 200; k++) dupBase.append("重复段落模板内容二十字符一二三四");
        String dupStr = dupBase.toString();
        String unrelated = "重复段落模板内容二十字符一二三四后面是完全不同的新正文";
        check(VoiceUtteranceTracker.extractUtterance(dupStr, unrelated, 1, 2000) == null,
                "duplicate template short anchor rejected");

        // 18. Round 5 P0-3 回归：漂移直插仅允许无选区末尾纯追加（快打逗号），严禁覆盖新选区或错位插入
        check(VoiceUtteranceTracker.canSafelyDirectCommitAfterDrift(
                "已有", "后文", "已有，", "后文", "", 4000, 4000),
                "fast comma append without selection allowed");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitAfterDrift(
                "", "后文", "新输入一整句", "后文", "", 4000, 4000),
                "empty baseline drift rejected");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitAfterDrift(
                "已有", "后文", "已有用户又继续打了一大段话超过八字", "后文", "", 4000, 4000),
                "long user continuation after stop rejected");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitAfterDrift(
                "已有", "后文", "已有，", "后文", "被选中正文", 4000, 4000),
                "drift direct commit blocked when selection active");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitAfterDrift(
                "已有", "后文", "已", "有后文", "", 4000, 4000),
                "drift direct commit blocked when cursor moved");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitAfterDrift(
                "已有", "后文", "已改", "后文", "", 4000, 4000),
                "drift direct commit blocked when before edited");
        check(VoiceUtteranceTracker.canSafelyDirectCommitWhenDirectOnly(
                true, "前文", "后文", "前文", "后文", 4000, 4000, true, "旧词", "旧词"),
                "directOnly allows same initial selection at same position");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitWhenDirectOnly(
                true, "前文", "后文", "另一处", "后文", 4000, 4000, true, "旧词", "旧词"),
                "directOnly blocks same text selected at different position");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitWhenDirectOnly(
                true, "前文", "后文", "前文", "后文", 4000, 4000, true, "旧词", "别处新选区"),
                "directOnly blocks changed selection");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitWhenDirectOnly(
                true, "前文", "后文", "前文", "后文", 4000, 4000, true, "旧词", ""),
                "directOnly blocks cleared selection after cursor move");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitWhenDirectOnly(
                false, "", "", "前文", "后文", 4000, 4000, false, "", ""),
                "directOnly blocks unverifiable context");
        check(!VoiceUtteranceTracker.canSafelyDirectCommitWhenDirectOnly(
                true, "前文", "后文", "前文", "后文", 4000, 4000, false, "", "新选区"),
                "directOnly without initial selection blocks active selection");
        check(VoiceUtteranceTracker.canSafelyDirectCommitWhenDirectOnly(
                true, "前文", "后文", "前文", "后文", 4000, 4000, false, "", ""),
                "directOnly without selection allows verified commit");
        check("".equals(VoiceUtteranceTracker.cleanModelOutput("残缺前缀<think>未闭合推理")),
                "unclosed think discards truncated prefix");
        check("今天开会".equals(VoiceUtteranceTracker.mergeAsrTranscript("今天开会", "今天")),
                "prefix interim rollback does not duplicate");

        // 19. Round 5 P1-3 回归：重试附着递增 attemptSeq，彻底隔离旧代理迟到回调
        RamblerSessionState s10 = new RamblerSessionState(10, "pkg#1", "cb10a", "前", "后", false);
        int att1 = s10.getAttemptSeq();
        check(att1 == 1 && s10.isCurrentAttempt(1), "initial attempt is 1");
        check(s10.tryAttachRetry("cb10b", "pkg#1", "前", "后", false), "retry attaches");
        int att2 = s10.getAttemptSeq();
        check(att2 == 2 && !s10.isCurrentAttempt(att1) && s10.isCurrentAttempt(att2),
                "old attempt invalidated after retry");

        // 20. Round 5 P2-1 回归：准备期静默取消不触发 realCb stop，也阻止后续任何提交
        RamblerSessionState s11 = new RamblerSessionState(11, "pkg#1", "cb11", "前", "后", false);
        s11.cancelSilently();
        check(s11.isCancelled() && s11.isStopDelivered(), "silent cancel seals state");
        AtomicInteger j11 = new AtomicInteger();
        AtomicInteger i11 = new AtomicInteger();
        check(!s11.commitAndStopAtomically(j11::incrementAndGet, i11::incrementAndGet),
                "silent cancel blocks commit");
        check(!s11.deliverStopOnlyOnce(i11::incrementAndGet), "silent cancel blocks extra stop");
        check(j11.get() == 0 && i11.get() == 0, "zero callbacks after silent cancel");

        System.out.println("VoicePolishFeatureTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}

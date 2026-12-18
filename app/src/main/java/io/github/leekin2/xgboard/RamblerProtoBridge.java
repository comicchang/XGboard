package io.github.leekin2.xgboard;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;

/**
 * Gboard Rambler（AgenticDictation / Jetson）原生协议桥接器（版本无关结构化反射）。
 *
 * <p>兼容 Gboard 18.8.x 及后续版本混淆改名（如 {@code Lkmy -> Lktv}、{@code Loxs -> Lpgr}、
 * {@code Laaks -> Labhz}、{@code Laaee -> Laaxb}），不依赖任何单字母混淆方法名：
 * <ul>
 *   <li>克隆 {@code VoiceInputParams}（包含构造器外字段 {@code a:InputStream}）并将 {@code jetsonVoiceInput}
 *       置 {@code false}，让 Gboard 原生 {@code NewS3Recognizer} 走纯流式 ASR；</li>
 *   <li>直接读取 {@code SurroundingText} 的底层字段（{@code CharSequence} 全文 + 前两个 {@code int} 选区起止），
 *       免疫 {@code l/m/n/o/p} 访问器改名；</li>
 *   <li>按结构与探针动态定位 protobuf {@code newBuilder} / {@code build} / {@code copyOnWrite} / {@code addHyp}，
 *       并在初始化期做连续两次无用户数据往返自检。</li>
 * </ul>
 */
final class RamblerProtoBridge {

    /** 对应 Gboard {@code INTENT_EDIT_HISTORY = 2}，驱动 AgenticDictationTextEditor 原生 diff 上屏与撤销。 */
    private static final int INTENT_EDIT_HISTORY = 2;

    static final class SurroundingSnapshot {
        final String beforeCursor;
        final String afterCursor;
        final boolean hasSelection;
        final String selectedText;

        SurroundingSnapshot(String beforeCursor, String afterCursor, boolean hasSelection, String selectedText) {
            this.beforeCursor = beforeCursor;
            this.afterCursor = afterCursor;
            this.hasSelection = hasSelection;
            this.selectedText = selectedText == null ? "" : selectedText;
        }
    }

    static final class AsrExtraction {
        final boolean ok;
        final String finalText;
        final String interimText;

        private AsrExtraction(boolean ok, String finalText, String interimText) {
            this.ok = ok;
            this.finalText = finalText == null ? "" : finalText;
            this.interimText = interimText == null ? "" : interimText;
        }

        static AsrExtraction ok(String finalText, String interimText) {
            return new AsrExtraction(true, finalText, interimText);
        }

        static AsrExtraction error() {
            return new AsrExtraction(false, "", "");
        }
    }

    // VoiceInputParams（Lkmy / Lktv）相关
    private final Class<?> kmyCls;
    private final Constructor<?> kmyCtor;
    private final Field[] kmyCtorFields;
    private final Field kmyStreamField; // a:InputStream（构造器外字段）
    private final Field kmyIsJetsonField;
    private final Field kmySurroundingField;

    // SurroundingText（Loxs / Lpgr）底层字段：b:CharSequence, c:selStart, d:selEnd
    private final Field surTextField;
    private final Field surSelStartField;
    private final Field surSelEndField;

    // Protobuf 转写协议（Laaks/Labhz -> Laakw/Labid -> Laakv/Labic）相关
    private final Object aaksDefault;
    private final Method aaksNewBuilder;
    private final Field aaksListField;
    private final Method aaksBuilderAddHyp;
    private final Method aaksEnsureMutable;
    private final Method builderBuildMethod;
    private final Method builderCopyOnWriteMethod;
    private final Field builderInstanceField;

    private final Object aakwDefault;
    private final Method aakwNewBuilder;
    private final Field aakwBitField;
    private final Field aakwTextField;
    private final Field aakwFinalField;
    private final Field aakwConfField;
    private final Field aakwJetsonField;

    private final Object aakvDefault;
    private final Method aakvNewBuilder;
    private final Field aakvBitField;
    private final Field aakvIntentField;
    private final Field aakvTextField;

    private RamblerProtoBridge(
            Class<?> kmyCls,
            Constructor<?> kmyCtor,
            Field[] kmyCtorFields,
            Field kmyStreamField,
            Field kmyIsJetsonField,
            Field kmySurroundingField,
            Field surTextField,
            Field surSelStartField,
            Field surSelEndField,
            Object aaksDefault,
            Method aaksNewBuilder,
            Field aaksListField,
            Method aaksBuilderAddHyp,
            Method aaksEnsureMutable,
            Method builderBuildMethod,
            Method builderCopyOnWriteMethod,
            Field builderInstanceField,
            Object aakwDefault,
            Method aakwNewBuilder,
            Field aakwBitField,
            Field aakwTextField,
            Field aakwFinalField,
            Field aakwConfField,
            Field aakwJetsonField,
            Object aakvDefault,
            Method aakvNewBuilder,
            Field aakvBitField,
            Field aakvIntentField,
            Field aakvTextField) {
        this.kmyCls = kmyCls;
        this.kmyCtor = kmyCtor;
        this.kmyCtorFields = kmyCtorFields;
        this.kmyStreamField = kmyStreamField;
        this.kmyIsJetsonField = kmyIsJetsonField;
        this.kmySurroundingField = kmySurroundingField;
        this.surTextField = surTextField;
        this.surSelStartField = surSelStartField;
        this.surSelEndField = surSelEndField;
        this.aaksDefault = aaksDefault;
        this.aaksNewBuilder = aaksNewBuilder;
        this.aaksListField = aaksListField;
        this.aaksBuilderAddHyp = aaksBuilderAddHyp;
        this.aaksEnsureMutable = aaksEnsureMutable;
        this.builderBuildMethod = builderBuildMethod;
        this.builderCopyOnWriteMethod = builderCopyOnWriteMethod;
        this.builderInstanceField = builderInstanceField;
        this.aakwDefault = aakwDefault;
        this.aakwNewBuilder = aakwNewBuilder;
        this.aakwBitField = aakwBitField;
        this.aakwTextField = aakwTextField;
        this.aakwFinalField = aakwFinalField;
        this.aakwConfField = aakwConfField;
        this.aakwJetsonField = aakwJetsonField;
        this.aakvDefault = aakvDefault;
        this.aakvNewBuilder = aakvNewBuilder;
        this.aakvBitField = aakvBitField;
        this.aakvIntentField = aakvIntentField;
        this.aakvTextField = aakvTextField;
    }

    /** 最近一次解析失败阶段标记（仅含结构阶段名或异常类名，绝不含用户数据）。 */
    private static volatile String lastResolveError = "";

    static String getLastResolveError() {
        return lastResolveError;
    }

    static RamblerProtoBridge resolve(Class<?> kmyCls, Class<?> aaksCls) {
        lastResolveError = "";
        if (kmyCls == null || aaksCls == null) {
            lastResolveError = "null_input";
            return null;
        }
        try {
            // 1. 解析 VoiceInputParams 14 参数主构造器（对应 b..o）及构造器外字段 a:InputStream
            Constructor<?> kmyCtor = null;
            for (Constructor<?> c : kmyCls.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length == 14
                        && pt[5] == boolean.class
                        && pt[6] == boolean.class
                        && pt[7] == boolean.class
                        && pt[8] == boolean.class
                        && pt[10] == boolean.class
                        && pt[11] == boolean.class
                        && pt[12] == boolean.class) {
                    kmyCtor = c;
                    break;
                }
            }
            if (kmyCtor == null) return null;
            kmyCtor.setAccessible(true);

            Field kmyStreamField = findInputStreamField(kmyCls);
            if (kmyStreamField == null) return null;

            String[] ctorFieldNames = {"b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m", "n", "o"};
            Field[] kmyFields = new Field[14];
            Class<?>[] pt = kmyCtor.getParameterTypes();
            for (int i = 0; i < 14; i++) {
                Field f = kmyCls.getDeclaredField(ctorFieldNames[i]);
                if (f.getType() != pt[i]) return null;
                f.setAccessible(true);
                kmyFields[i] = f;
            }
            Field kmyIsJetsonField = kmyFields[12]; // n:Z (jetsonVoiceInput)
            Field kmySurroundingField = kmyFields[4]; // f:SurroundingText (Loxs/Lpgr)

            // 2. 直接解析 SurroundingText 底层字段（b:CharSequence, c:selStart, d:selEnd），彻底免疫方法改名
            Class<?> surCls = kmySurroundingField.getType();
            Field surTextField = findDeclaredFieldOfType(surCls, "b", CharSequence.class);
            Field surSelStartField = findDeclaredFieldOfType(surCls, "c", int.class);
            Field surSelEndField = findDeclaredFieldOfType(surCls, "d", int.class);
            if (surTextField == null || surSelStartField == null || surSelEndField == null) {
                return null;
            }

            // 3. 解析 Protobuf 转写容器（Laaks/Labhz）及 GeneratedMessageLite / Builder 基类方法
            Field aaksDefField = findStaticSelfField(aaksCls);
            if (aaksDefField == null) return null;
            Object aaksDefault = aaksDefField.get(null);
            if (aaksDefault == null) return null;

            Field aaksListField = null;
            Class<?> aakwCls = null;
            for (Field f : aaksCls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (List.class.isAssignableFrom(f.getType())) {
                    aaksListField = f;
                    aaksListField.setAccessible(true);
                    Type gt = f.getGenericType();
                    if (gt instanceof ParameterizedType pType) {
                        Type[] args = pType.getActualTypeArguments();
                        if (args.length == 1 && args[0] instanceof Class<?> elemCls) {
                            aakwCls = elemCls;
                        }
                    }
                    break;
                }
            }
            if (aaksListField == null) return null;

            Class<?> msgBaseCls = aaksCls.getSuperclass();
            if (msgBaseCls == null || msgBaseCls == Object.class) return null;

            Method newBuilderMethod = findNewBuilderMethod(aaksCls, msgBaseCls, aaksDefault);
            if (newBuilderMethod == null) return null;
            Class<?> builderCls = newBuilderMethod.getReturnType();

            Field builderInstance = findMutableInstanceField(builderCls, msgBaseCls);
            if (builderInstance == null) return null;

            Method builderBuild = findBuildMethod(builderCls, msgBaseCls, newBuilderMethod, aaksDefault, aaksCls);
            if (builderBuild == null) return null;

            // 优先从 RawMessageInfo / 泛型直接定位单条假设类（Labid/Laakw），避免 R8 合并 Builder 后误中他类方法
            if (aakwCls == null) {
                aakwCls = discoverHypothesisFromMessageInfo(aaksCls, aaksDefault);
            }
            if (aakwCls == null) {
                for (Method m : builderCls.getMethods()) {
                    Class<?>[] mpt = m.getParameterTypes();
                    if (mpt.length == 1 && m.getReturnType() == void.class && isHypothesisClass(mpt[0])) {
                        aakwCls = mpt[0];
                        break;
                    }
                }
            }
            if (aakwCls == null) {
                lastResolveError = "aakw_missing";
                return null;
            }

            Method aaksEnsureMutable = findEnsureMutableMethod(aaksCls);
            Method aaksBuilderAddHyp = null;
            if (aaksEnsureMutable == null) {
                // 仅当 proto 未暴露 ensureMutable() 时才从 Builder 候选方法里探针挑选真正归属 aaksCls 的 addHyp
                aaksBuilderAddHyp = findVerifiedAddHypMethod(
                        builderCls, newBuilderMethod, aaksDefault, aaksListField, aakwCls);
            }
            if (aaksEnsureMutable == null && aaksBuilderAddHyp == null) {
                lastResolveError = "addHyp_missing";
                return null;
            }

            // 4. 解析单条转写假设（Laakw/Labid）字段（b:I, c:String, d:Z, g:D, j:JetsonInfo）
            Field aakwDefField = findStaticSelfField(aakwCls);
            if (aakwDefField == null) return null;
            Object aakwDefault = aakwDefField.get(null);
            if (aakwDefault == null) return null;
            Method aakwNewBuilder = newBuilderMethod;

            Field aakwBit = aakwCls.getDeclaredField("b");
            Field aakwText = aakwCls.getDeclaredField("c");
            Field aakwFinal = aakwCls.getDeclaredField("d");
            Field aakwConf = aakwCls.getDeclaredField("g");
            Field aakwJetson = aakwCls.getDeclaredField("j");
            if (aakwBit.getType() != int.class
                    || aakwText.getType() != String.class
                    || aakwFinal.getType() != boolean.class
                    || aakwConf.getType() != double.class) {
                return null;
            }
            aakwBit.setAccessible(true);
            aakwText.setAccessible(true);
            aakwFinal.setAccessible(true);
            aakwConf.setAccessible(true);
            aakwJetson.setAccessible(true);

            // 5. 解析 Jetson 负载（Laakv/Labic）字段（b:I, c:I, d:String）
            Class<?> aakvCls = aakwJetson.getType();
            Field aakvDefField = findStaticSelfField(aakvCls);
            if (aakvDefField == null) return null;
            Object aakvDefault = aakvDefField.get(null);
            if (aakvDefault == null) return null;
            Method aakvNewBuilder = newBuilderMethod;

            Field aakvBit = aakvCls.getDeclaredField("b");
            Field aakvIntent = aakvCls.getDeclaredField("c");
            Field aakvText = aakvCls.getDeclaredField("d");
            if (aakvBit.getType() != int.class
                    || aakvIntent.getType() != int.class
                    || aakvText.getType() != String.class) {
                return null;
            }
            aakvBit.setAccessible(true);
            aakvIntent.setAccessible(true);
            aakvText.setAccessible(true);

            // 6. 探针精准定位 builder.copyOnWrite()（区分 copyOnWrite 与 clear）
            Method builderCopyOnWrite = findCopyOnWriteMethod(
                    builderCls, builderBuild, builderInstance,
                    aakvNewBuilder, aakvDefault, aakvBit, aakvIntent);
            if (builderCopyOnWrite == null) {
                lastResolveError = "copyOnWrite_missing";
                return null;
            }

            RamblerProtoBridge bridge = new RamblerProtoBridge(
                    kmyCls, kmyCtor, kmyFields, kmyStreamField, kmyIsJetsonField, kmySurroundingField,
                    surTextField, surSelStartField, surSelEndField,
                    aaksDefault, newBuilderMethod, aaksListField, aaksBuilderAddHyp, aaksEnsureMutable,
                    builderBuild, builderCopyOnWrite, builderInstance,
                    aakwDefault, aakwNewBuilder, aakwBit, aakwText, aakwFinal, aakwConf, aakwJetson,
                    aakvDefault, aakvNewBuilder, aakvBit, aakvIntent, aakvText);

            // 安装期无用户数据连续两次往返自检：校验构造/提取精确匹配且不会污染默认单例累积旧文本
            Object probe1 = bridge.buildJetsonFinalTranscription("probe1");
            AsrExtraction check1 = bridge.extractAsr(probe1);
            Object probe2 = bridge.buildJetsonFinalTranscription("probe2");
            AsrExtraction check2 = bridge.extractAsr(probe2);
            if (!check1.ok || !"probe1".equals(check1.finalText)
                    || !check2.ok || !"probe2".equals(check2.finalText)) {
                lastResolveError = "roundtrip_probe_failed";
                return null;
            }
            return bridge;
        } catch (Throwable t) {
            lastResolveError = "exc_" + t.getClass().getSimpleName();
            return null;
        }
    }

    boolean isJetsonRequest(Object kmy) {
        if (kmy == null || !kmyCls.isInstance(kmy)) return false;
        try {
            return kmyIsJetsonField.getBoolean(kmy);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 克隆 {@code VoiceInputParams}（含构造器外字段 {@code a:InputStream}）并将 {@code isJetson (n)} 置 {@code false}。 */
    Object cloneAsPlainAsr(Object kmy) throws Exception {
        Object[] args = new Object[kmyCtorFields.length];
        for (int i = 0; i < kmyCtorFields.length; i++) {
            args[i] = kmyCtorFields[i].get(kmy);
        }
        args[12] = Boolean.FALSE; // n = false
        Object cloned = kmyCtor.newInstance(args);
        if (kmyIsJetsonField.getBoolean(cloned)) {
            throw new IllegalStateException("plain_clone_still_jetson");
        }
        if (kmyStreamField != null) {
            Object stream = kmyStreamField.get(kmy);
            if (stream != null) {
                kmyStreamField.set(cloned, stream);
            }
        }
        return cloned;
    }

    /**
     * 直接从 {@code SurroundingText} 底层字段读取光标前后文与选区快照；
     * 若对象为空或索引越界则返回 {@code null}，杜绝 fail-open 误删已有正文。
     */
    SurroundingSnapshot readSurroundingSnapshot(Object kmy) {
        if (kmy == null) return null;
        try {
            Object sur = kmySurroundingField.get(kmy);
            if (sur == null) {
                return null;
            }
            Object rawText = surTextField.get(sur);
            if (!(rawText instanceof CharSequence cs)) {
                return null;
            }
            int len = cs.length();
            int selStart = surSelStartField.getInt(sur);
            int selEnd = surSelEndField.getInt(sur);
            if (selStart < 0 || selEnd < selStart || selEnd > len) {
                return null;
            }
            String full = cs.toString();
            String before = full.substring(0, selStart);
            String selected = full.substring(selStart, selEnd);
            String after = full.substring(selEnd);
            return new SurroundingSnapshot(before, after, selStart < selEnd, selected);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 与 Gboard {@code HmmVoiceInputProcessor} 对齐：从转写列表同时提取本包内的 {@code final}
     * 片段与尾部 {@code interim} 片段，不丢弃同包共存的 interim。
     */
    AsrExtraction extractAsr(Object aaks) {
        if (aaks == null) return AsrExtraction.error();
        try {
            Object listObj = aaksListField.get(aaks);
            if (!(listObj instanceof List<?> list)) return AsrExtraction.error();
            StringBuilder finalSb = new StringBuilder();
            StringBuilder interimSb = new StringBuilder();
            for (Object item : list) {
                if (item == null) continue;
                String txt = (String) aakwTextField.get(item);
                if (txt == null || txt.isEmpty()) continue;
                if (aakwFinalField.getBoolean(item)) {
                    finalSb.append(txt);
                } else {
                    interimSb.append(txt);
                }
            }
            return AsrExtraction.ok(finalSb.toString(), interimSb.toString());
        } catch (Throwable ignored) {
            return AsrExtraction.error();
        }
    }

    /** 仅调试期使用：展开单包内每条转写假设的 isFinal/text，便于核对多段停顿时的流式协议形态。 */
    String debugDescribeAaks(Object aaks) {
        if (aaks == null) return "null";
        try {
            Object listObj = aaksListField.get(aaks);
            if (!(listObj instanceof List<?> list)) return "non_list";
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                Object item = list.get(i);
                if (i > 0) sb.append(", ");
                if (item == null) {
                    sb.append("null");
                    continue;
                }
                boolean fin = aakwFinalField.getBoolean(item);
                String txt = (String) aakwTextField.get(item);
                sb.append(fin ? "F:" : "I:").append('"').append(txt).append('"');
            }
            sb.append(']');
            return sb.toString();
        } catch (Throwable t) {
            return "err:" + t.getClass().getSimpleName();
        }
    }

    /**
     * 按原生 {@code JetsonLiteRecognizer} 字节码结构构造终态转写 proto：
     * {@code JetsonInfo(intent=INTENT_EDIT_HISTORY, text=fullDraft)} +
     * {@code Hypothesis(text=fullDraft, isFinal=true, conf=1.0, jetson=info)}。
     */
    @SuppressWarnings("unchecked")
    Object buildJetsonFinalTranscription(String fullDraftText) throws Exception {
        if (fullDraftText == null) fullDraftText = "";

        // 1. JetsonInfo (Laakv/Labic)
        Object vBuilder = aakvNewBuilder.invoke(aakvDefault);
        builderCopyOnWriteMethod.invoke(vBuilder);
        Object vInst = builderInstanceField.get(vBuilder);
        aakvIntentField.setInt(vInst, INTENT_EDIT_HISTORY);
        aakvTextField.set(vInst, fullDraftText);
        int vBits = aakvBitField.getInt(vInst) | 1 | 8;
        aakvBitField.setInt(vInst, vBits);
        Object aakv = builderBuildMethod.invoke(vBuilder);

        // 2. Hypothesis (Laakw/Labid)
        Object wBuilder = aakwNewBuilder.invoke(aakwDefault);
        builderCopyOnWriteMethod.invoke(wBuilder);
        Object wInst = builderInstanceField.get(wBuilder);
        aakwTextField.set(wInst, fullDraftText);
        aakwFinalField.setBoolean(wInst, true);
        aakwConfField.setDouble(wInst, 1.0d);
        aakwJetsonField.set(wInst, aakv);
        int wBits = aakwBitField.getInt(wInst) | 1 | 2 | 16 | 64;
        aakwBitField.setInt(wInst, wBits);
        Object aakw = builderBuildMethod.invoke(wBuilder);

        // 3. Transcription container (Laaks/Labhz)：优先直调 ensureMutable() + List.add，彻底规避 R8 合并 Builder 同签名方法碰撞
        Object sBuilder = aaksNewBuilder.invoke(aaksDefault);
        if (aaksEnsureMutable != null) {
            builderCopyOnWriteMethod.invoke(sBuilder);
            Object sInst = builderInstanceField.get(sBuilder);
            aaksEnsureMutable.invoke(sInst);
            List<Object> list = (List<Object>) aaksListField.get(sInst);
            list.add(aakw);
        } else {
            aaksBuilderAddHyp.invoke(sBuilder, aakw);
        }
        return builderBuildMethod.invoke(sBuilder);
    }

    private static Field findInputStreamField(Class<?> cls) {
        try {
            Field fa = cls.getDeclaredField("a");
            if (!Modifier.isStatic(fa.getModifiers())
                    && java.io.InputStream.class.isAssignableFrom(fa.getType())) {
                fa.setAccessible(true);
                return fa;
            }
        } catch (NoSuchFieldException ignored) { }
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())
                    && java.io.InputStream.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Field findDeclaredFieldOfType(Class<?> cls, String preferredName, Class<?> expectedType) {
        try {
            Field f = cls.getDeclaredField(preferredName);
            if (!Modifier.isStatic(f.getModifiers()) && expectedType.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        } catch (NoSuchFieldException ignored) { }
        return null;
    }

    private static Method findNewBuilderMethod(Class<?> protoCls, Class<?> msgBaseCls, Object defaultInst) {
        // 优先验证常用名 "n"，再全表扫描 GeneratedMessageLite 的 0-arg public final 方法
        try {
            Method cand = protoCls.getMethod("n");
            if (isValidNewBuilder(cand, protoCls, msgBaseCls, defaultInst)) {
                return cand;
            }
        } catch (Throwable ignored) { }
        for (Method m : msgBaseCls.getDeclaredMethods()) {
            if (isValidNewBuilder(m, protoCls, msgBaseCls, defaultInst)) {
                return m;
            }
        }
        return null;
    }

    private static boolean isValidNewBuilder(
            Method m, Class<?> protoCls, Class<?> msgBaseCls, Object defaultInst) {
        int mod = m.getModifiers();
        if (!Modifier.isPublic(mod) || Modifier.isStatic(mod) || m.isBridge() || m.isSynthetic()) {
            return false;
        }
        if (m.getParameterCount() != 0) return false;
        Class<?> ret = m.getReturnType();
        if (ret == void.class || ret.isPrimitive() || ret == Object.class || ret == msgBaseCls
                || ret.isInterface() || ret == String.class) {
            return false;
        }
        if (findMutableInstanceField(ret, msgBaseCls) == null) return false;
        try {
            Object b = m.invoke(defaultInst);
            if (b == null || !ret.isInstance(b)) return false;
            Field instField = findMutableInstanceField(ret, msgBaseCls);
            Object inst = instField.get(b);
            return inst != null && inst != defaultInst && protoCls.isInstance(inst);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Field findMutableInstanceField(Class<?> builderCls, Class<?> msgBaseCls) {
        for (Class<?> c = builderCls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField("b");
                int mod = f.getModifiers();
                if (!Modifier.isStatic(mod) && !Modifier.isFinal(mod) && f.getType() == msgBaseCls) {
                    f.setAccessible(true);
                    return f;
                }
            } catch (NoSuchFieldException ignored) { }
            for (Field f : c.getDeclaredFields()) {
                int mod = f.getModifiers();
                if (!Modifier.isStatic(mod) && !Modifier.isFinal(mod) && f.getType() == msgBaseCls) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        return null;
    }

    private static Method findBuildMethod(
            Class<?> builderCls,
            Class<?> msgBaseCls,
            Method newBuilder,
            Object defaultInst,
            Class<?> protoCls) {
        for (Method m : builderCls.getMethods()) {
            int mod = m.getModifiers();
            if (!Modifier.isPublic(mod) || !Modifier.isFinal(mod) || Modifier.isStatic(mod)
                    || m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if (m.getParameterCount() == 0 && m.getReturnType() == msgBaseCls) {
                try {
                    Object b = newBuilder.invoke(defaultInst);
                    Object built = m.invoke(b);
                    if (built != null && protoCls.isInstance(built)) {
                        return m;
                    }
                } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    /**
     * 通过无副作用探针精确区分 {@code copyOnWrite()} 与 {@code clear()}：
     * 写入标记值及对应 bitField 存在位 -> {@code build()} 冻结 -> 调用候选 0-arg void 方法 ->
     * 仅 {@code copyOnWrite()} 会克隆出新实例并经 Schema.mergeFrom 保留标记值，{@code clear()} 会归零。
     */
    private static Method findCopyOnWriteMethod(
            Class<?> builderCls,
            Method builderBuild,
            Field builderInstance,
            Method aakvNewBuilder,
            Object aakvDefault,
            Field aakvBitField,
            Field aakvIntentField) {
        for (Method m : builderCls.getMethods()) {
            int mod = m.getModifiers();
            if (!Modifier.isPublic(mod) || !Modifier.isFinal(mod) || Modifier.isStatic(mod)
                    || m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if (m.getParameterCount() != 0 || m.getReturnType() != void.class) {
                continue;
            }
            try {
                Object b = aakvNewBuilder.invoke(aakvDefault);
                Object inst1 = builderInstance.get(b);
                aakvBitField.setInt(inst1, aakvBitField.getInt(inst1) | 1);
                aakvIntentField.setInt(inst1, INTENT_EDIT_HISTORY);
                builderBuild.invoke(b);
                m.invoke(b);
                Object inst2 = builderInstance.get(b);
                if (inst2 != null && inst2 != inst1 && aakvIntentField.getInt(inst2) == INTENT_EDIT_HISTORY) {
                    return m;
                }
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static Class<?> discoverHypothesisFromMessageInfo(Class<?> aaksCls, Object aaksDefault) {
        try {
            Method dyn = null;
            for (Method m : aaksCls.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (!Modifier.isStatic(m.getModifiers())
                        && pt.length == 2
                        && pt[0] == int.class
                        && pt[1] == Object.class
                        && m.getReturnType() == Object.class) {
                    dyn = m;
                    break;
                }
            }
            if (dyn == null) return null;
            dyn.setAccessible(true);
            for (int op = 1; op <= 4; op++) {
                Object info;
                try {
                    info = dyn.invoke(aaksDefault, op, null);
                } catch (Throwable ignored) {
                    continue;
                }
                if (info == null) continue;
                for (Field f : info.getClass().getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.getType() != Object[].class) continue;
                    f.setAccessible(true);
                    Object[] arr = (Object[]) f.get(info);
                    if (arr == null) continue;
                    for (Object elem : arr) {
                        if (elem instanceof Class<?> c && isHypothesisClass(c)) {
                            return c;
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static Method findEnsureMutableMethod(Class<?> aaksCls) {
        for (Method m : aaksCls.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (Modifier.isPublic(mod) && Modifier.isFinal(mod) && !Modifier.isStatic(mod)
                    && m.getParameterCount() == 0 && m.getReturnType() == void.class) {
                return m;
            }
        }
        return null;
    }

    private static Field findStaticSelfField(Class<?> cls) {
        try {
            Field f = cls.getDeclaredField("a");
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == cls) {
                f.setAccessible(true);
                return f;
            }
        } catch (Throwable ignored) { }
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == cls) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Method findVerifiedAddHypMethod(
            Class<?> builderCls,
            Method aaksNewBuilder,
            Object aaksDefault,
            Field aaksListField,
            Class<?> aakwCls) {
        try {
            Field defField = findStaticSelfField(aakwCls);
            if (defField == null) return null;
            Object aakwDefault = defField.get(null);
            if (aakwDefault == null) return null;
            Field instField = findMutableInstanceField(builderCls, aaksDefault.getClass().getSuperclass());
            for (Method m : builderCls.getMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 1 && pt[0] == aakwCls && m.getReturnType() == void.class) {
                    try {
                        Object b = aaksNewBuilder.invoke(aaksDefault);
                        m.invoke(b, aakwDefault);
                        Object inst = instField != null ? instField.get(b) : null;
                        Object listObj = inst != null ? aaksListField.get(inst) : null;
                        if (listObj instanceof List<?> list && list.size() == 1) {
                            return m;
                        }
                    } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean isHypothesisClass(Class<?> cls) {
        try {
            return cls.getDeclaredField("b").getType() == int.class
                    && cls.getDeclaredField("c").getType() == String.class
                    && cls.getDeclaredField("d").getType() == boolean.class
                    && cls.getDeclaredField("g").getType() == double.class
                    && cls.getDeclaredField("j") != null;
        } catch (Throwable ignored) {
            return false;
        }
    }
}

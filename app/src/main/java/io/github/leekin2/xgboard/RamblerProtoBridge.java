package io.github.leekin2.xgboard;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;

/**
 * Gboard Rambler（AgenticDictation / Jetson）原生协议桥接器。
 *
 * <p>基于 Gboard 18.8.x 字节码（{@code JetsonLiteRecognizer.m}、{@code HmmVoiceInputProcessor.j}、
 * {@code S3RequestMutator}、{@code Laaee;}）结构解析并在初始化期做无用户数据往返自检：
 * <ul>
 *   <li>克隆 {@code Lkmy;}（包含构造器外字段 {@code a:InputStream}）并将 {@code isJetson (n)} 置
 *       {@code false}，让 Gboard 原生 {@code NewS3Recognizer} 走纯流式 ASR；</li>
 *   <li>与 {@code HmmVoiceInputProcessor.j} 对齐，从单包 {@code Laaks;.b} 同时提取 {@code final}
 *       与 {@code interim} 片段，并明确区分“解析失败”与“空结果”；</li>
 *   <li>严格读取 {@code Loxs;} 光标前后文与选区状态，读取失败或存在选区时返回不可安全替换，
 *       杜绝 {@code INTENT_EDIT_HISTORY} 误删已有正文。</li>
 * </ul>
 */
final class RamblerProtoBridge {

    /** 对应 Gboard {@code Laamp;.c}（INTENT_EDIT_HISTORY = 2），驱动 AgenticDictationTextEditor 原生 diff 上屏与撤销。 */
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

    // Lkmy; 相关
    private final Class<?> kmyCls;
    private final Constructor<?> kmyCtor;
    private final Field[] kmyCtorFields;
    private final Field kmyStreamField; // a:InputStream（构造器外字段）
    private final Field kmyIsJetsonField;
    private final Field kmySurroundingField;
    private final Method oxsBeforeMethod;
    private final Method oxsAfterMethod;
    private final Method oxsSelectedMethod;
    private final Method oxsHasSelectionMethod;

    // Laaks; / Laakw; / Laakv; 相关
    private final Object aaksDefault;
    private final Method aaksNewBuilder;
    private final Field aaksListField;
    private final Method aaksBuilderAddHyp;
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
            Method oxsBeforeMethod,
            Method oxsAfterMethod,
            Method oxsSelectedMethod,
            Method oxsHasSelectionMethod,
            Object aaksDefault,
            Method aaksNewBuilder,
            Field aaksListField,
            Method aaksBuilderAddHyp,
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
        this.oxsBeforeMethod = oxsBeforeMethod;
        this.oxsAfterMethod = oxsAfterMethod;
        this.oxsSelectedMethod = oxsSelectedMethod;
        this.oxsHasSelectionMethod = oxsHasSelectionMethod;
        this.aaksDefault = aaksDefault;
        this.aaksNewBuilder = aaksNewBuilder;
        this.aaksListField = aaksListField;
        this.aaksBuilderAddHyp = aaksBuilderAddHyp;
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

    static RamblerProtoBridge resolve(Class<?> kmyCls, Class<?> aaksCls) {
        if (kmyCls == null || aaksCls == null) return null;
        try {
            // 1. 解析 Lkmy; 14 参数主构造器（对应 b..o）及构造器外字段 a:InputStream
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

            Field kmyStreamField;
            try {
                Field fa = kmyCls.getDeclaredField("a");
                if (Modifier.isStatic(fa.getModifiers())
                        || !java.io.InputStream.class.isAssignableFrom(fa.getType())) {
                    return null;
                }
                fa.setAccessible(true);
                kmyStreamField = fa;
            } catch (NoSuchFieldException ignored) {
                return null;
            }

            String[] ctorFieldNames = {"b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m", "n", "o"};
            Field[] kmyFields = new Field[14];
            Class<?>[] pt = kmyCtor.getParameterTypes();
            for (int i = 0; i < 14; i++) {
                Field f = kmyCls.getDeclaredField(ctorFieldNames[i]);
                if (f.getType() != pt[i]) return null;
                f.setAccessible(true);
                kmyFields[i] = f;
            }
            Field kmyIsJetsonField = kmyFields[12]; // n:Z
            Field kmySurroundingField = kmyFields[4]; // f:Loxs;

            // 必须同时解析出光标前/后文访问器，缺失则直接拒绝启用桥接（禁止 fail-open 返回空串）
            Class<?> oxsCls = kmySurroundingField.getType();
            Method oxsBefore = oxsCls.getMethod("n");
            Method oxsAfter = oxsCls.getMethod("m");
            Method oxsSelected = oxsCls.getMethod("l");
            if (!CharSequence.class.isAssignableFrom(oxsBefore.getReturnType())
                    || !CharSequence.class.isAssignableFrom(oxsAfter.getReturnType())
                    || !CharSequence.class.isAssignableFrom(oxsSelected.getReturnType())) {
                return null;
            }
            Method oxsHasSelection = oxsCls.getMethod("o");
            if (oxsHasSelection.getReturnType() != boolean.class) {
                return null;
            }

            // 2. 解析 Laaks; -> Laakw; -> Laakv; 与 protobuf GeneratedMessageLite builder (Laaee;)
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

            Method aaksNewBuilder = aaksCls.getMethod("n");
            Class<?> builderCls = aaksNewBuilder.getReturnType();
            Method builderBuild = builderCls.getMethod("o");
            Method builderCopyOnWrite = builderCls.getMethod("t");
            Field builderInstance = findFieldInHierarchy(builderCls, "b");
            if (builderInstance == null) return null;
            builderInstance.setAccessible(true);

            Method aaksBuilderAddHyp = null;
            if (aakwCls != null) {
                aaksBuilderAddHyp = findSingleArgVoidMethod(builderCls, aakwCls);
            }
            if (aaksBuilderAddHyp == null) {
                for (Method m : builderCls.getMethods()) {
                    Class<?>[] mpt = m.getParameterTypes();
                    if (mpt.length == 1 && m.getReturnType() == void.class && isHypothesisClass(mpt[0])) {
                        aakwCls = mpt[0];
                        aaksBuilderAddHyp = m;
                        break;
                    }
                }
            }
            if (aakwCls == null || aaksBuilderAddHyp == null) return null;

            // 3. 解析 Laakw; 字段（b:I, c:String, d:Z, g:D, j:Laakv;）
            Field aakwDefField = findStaticSelfField(aakwCls);
            if (aakwDefField == null) return null;
            Object aakwDefault = aakwDefField.get(null);
            if (aakwDefault == null) return null;
            Method aakwNewBuilder = aakwCls.getMethod("n");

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

            // 4. 解析 Laakv; 字段（b:I, c:I, d:String）
            Class<?> aakvCls = aakwJetson.getType();
            Field aakvDefField = findStaticSelfField(aakvCls);
            if (aakvDefField == null) return null;
            Object aakvDefault = aakvDefField.get(null);
            if (aakvDefault == null) return null;
            Method aakvNewBuilder = aakvCls.getMethod("n");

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

            RamblerProtoBridge bridge = new RamblerProtoBridge(
                    kmyCls, kmyCtor, kmyFields, kmyStreamField, kmyIsJetsonField, kmySurroundingField,
                    oxsBefore, oxsAfter, oxsSelected, oxsHasSelection,
                    aaksDefault, aaksNewBuilder, aaksListField, aaksBuilderAddHyp,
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
                return null;
            }
            return bridge;
        } catch (Throwable ignored) {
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

    /** 克隆 {@code Lkmy;}（含构造器外字段 {@code a:InputStream}）并将 {@code isJetson (n)} 置 {@code false}。 */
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
     * 严格读取光标前后文快照；若 {@code kmy.f (Loxs)} 为 null 或读取抛异常返回 {@code null}，
     * 避免 fail-open 误把已有正文当作空串导致 {@code INTENT_EDIT_HISTORY} 删除已有内容。
     */
    SurroundingSnapshot readSurroundingSnapshot(Object kmy) {
        if (kmy == null) return null;
        try {
            Object oxs = kmySurroundingField.get(kmy);
            if (oxs == null) {
                return null;
            }
            Object beforeCs = oxsBeforeMethod.invoke(oxs);
            Object afterCs = oxsAfterMethod.invoke(oxs);
            if (beforeCs == null || afterCs == null) {
                return null;
            }
            Object selObj = oxsHasSelectionMethod.invoke(oxs);
            boolean hasSel = Boolean.TRUE.equals(selObj);
            Object selCs = oxsSelectedMethod.invoke(oxs);
            return new SurroundingSnapshot(
                    beforeCs.toString(),
                    afterCs.toString(),
                    hasSel,
                    selCs == null ? "" : selCs.toString());
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 与 Gboard {@code HmmVoiceInputProcessor.j} 对齐：从 {@code Laaks;.b} 顺序片段列表中
     * 同时提取本包内的 {@code final} 片段与尾部 {@code interim} 片段，不丢弃同包共存的 interim。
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

    /**
     * 按 {@code JetsonLiteRecognizer.m(Ladlv;)} 完全一致的字段结构构造 {@code Laaks;}：
     * {@code Laakv(intent=INTENT_EDIT_HISTORY, text=fullDraft)} +
     * {@code Laakw(text=fullDraft, isFinal=true, conf=1.0, jetson=aakv)}。
     */
    Object buildJetsonFinalTranscription(String fullDraftText) throws Exception {
        if (fullDraftText == null) fullDraftText = "";

        // 1. Laakv
        Object vBuilder = aakvNewBuilder.invoke(aakvDefault);
        builderCopyOnWriteMethod.invoke(vBuilder);
        Object vInst = builderInstanceField.get(vBuilder);
        aakvIntentField.setInt(vInst, INTENT_EDIT_HISTORY);
        aakvTextField.set(vInst, fullDraftText);
        int vBits = aakvBitField.getInt(vInst) | 1 | 8;
        aakvBitField.setInt(vInst, vBits);
        Object aakv = builderBuildMethod.invoke(vBuilder);

        // 2. Laakw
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

        // 3. Laaks
        Object sBuilder = aaksNewBuilder.invoke(aaksDefault);
        aaksBuilderAddHyp.invoke(sBuilder, aakw);
        return builderBuildMethod.invoke(sBuilder);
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

    private static Field findFieldInHierarchy(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) { }
        }
        return null;
    }

    private static Method findSingleArgVoidMethod(Class<?> cls, Class<?> argType) {
        for (Method m : cls.getMethods()) {
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 1 && pt[0] == argType && m.getReturnType() == void.class) {
                return m;
            }
        }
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

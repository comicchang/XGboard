package io.github.leekin2.xgboard;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import android.inputmethodservice.InputMethodService;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.EditorInfo;
import android.widget.TextView;
import dev.jason.gboardpatches.extension.flagsettings.GboardFlagRuntimeContext;
import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Gboard extras ported from jasonwu1994/Gboard-patches (GPL-3.0) to runtime hooks:
 * hidden feature flags, swipe down to dismiss, Shift + Backspace forward delete.
 * Every lookup is done by shape or by stable strings, never by obfuscated names, and every
 * failure leaves Gboard stock.
 */
final class GboardExtras {
    private final XGboardModule module;
    private final SharedPreferences prefs;
    private volatile WeakReference<InputMethodService> activeIme = new WeakReference<>(null);
    private volatile ApplicationInfo installedApp;
    private volatile Map<String, Object> activeFlags = Collections.emptyMap();
    private volatile boolean flagPrefsListening;
    private final SharedPreferences.OnSharedPreferenceChangeListener flagPrefsListener =
            (sp, key) -> refreshFlags();

    GboardExtras(XGboardModule module, SharedPreferences prefs) {
        this.module = module;
        this.prefs = prefs;
    }

    private SharedPreferences livePrefs() {
        return prefs != null ? prefs : GlassPrefs.remote;
    }

    void attachIme(InputMethodService ime) {
        if (ime != null) activeIme = new WeakReference<>(ime);
    }

    void onWindowShown(InputMethodService ime) {
        attachIme(ime);
        ensureFlagPrefsListener();
        refreshFlags();
        refreshPadding();
    }

    void onWindowHidden() {
        shiftHeld = false;
        consumeTriggers();
        globeCommittedAt = 0L;
        clearTypedLetters();
        clearGlobeComposingState();
        synchronized (icComposing) {
            icComposing.clear();
        }
    }

    private boolean on(String key) {
        return on(key, false);
    }

    private boolean on(String key, boolean fallback) {
        SharedPreferences p = livePrefs();
        try { return p == null ? fallback : p.getBoolean(key, fallback); } catch (Throwable t) { return fallback; }
    }

    private static boolean hasSplit(ApplicationInfo app, String split) {
        if (app == null || app.splitNames == null) return false;
        for (String s : app.splitNames) {
            if (split.equals(s)) return true;
        }
        return false;
    }

    private void ensureFlagPrefsListener() {
        if (flagPrefsListening) return;
        SharedPreferences p = livePrefs();
        if (p == null) return;
        synchronized (this) {
            if (flagPrefsListening) return;
            try {
                p.registerOnSharedPreferenceChangeListener(flagPrefsListener);
                flagPrefsListening = true;
            } catch (Throwable ignored) { }
        }
    }

    private void refreshFlags() {
        ApplicationInfo app = installedApp;
        if (app != null) {
            activeFlags = buildFlagOverrides(app);
        }
    }

    private Map<String, Object> buildFlagOverrides(ApplicationInfo app) {
        Map<String, Object> flags = new HashMap<>();
        if (on(Prefs.GRAMMAR)) flags.put("enable_grammar_checker", Boolean.TRUE);
        if (on(Prefs.INLINE)) {
            // Smart Compose needs the decoder half too, and the remote next-word threshold: with
            // the APK default every multiword completion is dropped before it reaches the keyboard.
            flags.put("enable_inline_suggestions_on_client_side", Boolean.TRUE);
            flags.put("enable_inline_suggestions_on_decoder_side", Boolean.TRUE);
            flags.put("enable_multiword_predictions_as_inline_from_crank_cifg", Boolean.TRUE);
            flags.put("enable_multiword_suggestions_as_inline_from_crank_cifg", Boolean.TRUE);
            flags.put("enable_inline_suggestions_with_ac_from_crank_cifg", Boolean.TRUE);
            flags.put("nwp_local_one_step_threshold", -1.25d);
        }
        if (on(Prefs.KEY_SHAPE)) flags.put("more_pill_keys", Boolean.TRUE);
        if (on(Prefs.TRACKPAD)) {
            flags.put("free_cursor", Boolean.TRUE);
            flags.put("free_cursor_lock_mode", Boolean.TRUE);
        }
        if (on(Prefs.CLOSE_SUGGESTIONS)) flags.put("enable_close_proactive_suggestions_access_point", Boolean.TRUE);
        if (on(Prefs.BT_MIC)) flags.put("enable_use_bluetooth_setting", Boolean.TRUE);
        if (on(Prefs.HAPTICS)) flags.put("vibration_effect_min_sdk", 30L);
        if (on(Prefs.FOLDABLE_SPLIT)) {
            // Gboard's DeviceModeModule rejects foldables whose unfolded aspect ratio exceeds 1.34
            // (e.g. wide/tall foldables at ~1.41-1.60), falling back to phone mode without split layout.
            flags.put("foldable_aspect_ratio_max", 1.65d);
            // Lower the default 600dp split input area minimum so 540-610dp inner screens do not trip
            // split_keyboard_not_enough_space once side padding is accounted for.
            flags.put("split_keyboard_default_input_area_width_dp", 540L);
        }
        if (on(Prefs.REMOVE_BOTTOM_CUTOUT, true)) {
            // 通过 Gboard 自身配置标志覆盖 OEM 底部预留（ro.com.google.ime.kb_pad_*_b / kbp_f*_b），
            // 不再直接 hook SystemProperties.get。
            for (String f : new String[] {
                    "config_keyboard_bottom_padding_portrait",
                    "config_keyboard_bottom_padding_landscape",
                    "config_keyboard_bottom_padding_foldable_portrait",
                    "config_keyboard_bottom_padding_foldable_landscape" }) {
                flags.put(f, "0");
            }
        }
        // Gboard reserves its own hidden bottom gap on tall screens ("keyboard_bottom_to_screen_inch"
        // on 18.8.x, "normal_keyboard_bottom_gap_from_screen_inch" before): KeyboardModeUtils offsets
        // the keyboard by inches × ydpi minus the nav-bar inset. Where that inset is thin (foldable
        // inner screens) the whole reserve shows as a dead band under the keys that no setting can
        // remove. Pin every generation's reserve to zero so the module's own bottom-space slider is
        // the single, adjustable source of keyboard bottom spacing (0d rides forcedValue's clamp).
        for (String f : new String[] {"keyboard_bottom_to_screen_inch",
                "normal_keyboard_bottom_gap_from_screen_inch", "normal_keyboard_bottom_inch",
                "normal_keyboard_deadzone_bottom_inch"}) {
            flags.put(f, 0d);
        }
        if (on(Prefs.AI_WRITING, true)) {
            // Pixel's AI writing tools (proofread, rephrase, tones) through Gboard's own server,
            // which works without on-device Gemini Nano, for every keyboard language.
            for (String f : new String[] {"config_proofread", "writing_tools", "enable_writing_tools_cooperative_mode",
                    "writing_helper_on_selected_text", "writing_helper_enable_text_stylization_internal",
                    "writing_helper", "enable_writing_tools_for_minors", "enable_nga_lab_modeless_smartedit",
                    "enable_writing_tools_voice_commands", "enable_device_intelligence"}) {
                flags.put(f, Boolean.TRUE);
            }
            flags.put("writing_tools_enable_hybrid", Boolean.FALSE);
            flags.put("enable_on_device_proofread", Boolean.FALSE);
            flags.put("writing_tools_v2_backend_type", 1L);
            flags.put("writing_tools_language_similarity_threshold", 0d);
            flags.put("writing_helper_model_version", "202408051448_prod_sd_config");
            flags.put("writing_helper_voice_input_model_version", "202408051448_prod_sd_config");
            flags.put("writing_helper_text_stylization_model_version", "composer_stylization_base");
            flags.put("nga_lab_modeless_smartedit_regex_version", "v3");
            flags.put("writing_helper_supported_language_tags", "*");
            flags.put("llm_pc_supported_language_tags", "*");
        } else {
            // 关闭 AI 写作时显式压掉服务端灰度入口（与开启分支全部 boolean flag 一一对称），防止关开关后仍显示云端润色工具。
            for (String f : new String[] {"config_proofread", "writing_tools", "enable_writing_tools_cooperative_mode",
                    "writing_helper_on_selected_text", "writing_helper_enable_text_stylization_internal",
                    "writing_helper", "enable_writing_tools_for_minors", "enable_nga_lab_modeless_smartedit",
                    "enable_writing_tools_voice_commands", "enable_device_intelligence"}) {
                flags.put(f, Boolean.FALSE);
            }
        }
        if (on(Prefs.ADV_VOICE, true)) {
            // Pixel's advanced voice typing: automatic punctuation, voice editing, long dictation.
            for (String f : new String[] {"enable_nga", "enable_advanced_features_in_consolidated_sd_stack",
                    "enable_dictation_feature_split_install",
                    "enable_sticky_mic_background", "enable_soda_longform_experiment",
                    "enable_s3_as_fallback_in_smart_dictation", "cache_and_coalesce_sbg_availability_checks"}) {
                flags.put(f, Boolean.TRUE);
            }
            // Only disable SD-stack fallback when dictation_feature_split is actually installed;
            // otherwise English voice typing breaks on devices/versions where the split hasn't downloaded.
            if (hasSplit(app, "dictation_feature_split")) {
                flags.put("handle_fallback_inside_sd_stack", Boolean.FALSE);
            }
        }
        if (on(Prefs.RAMBLER, true)) {
            // Natural voice dictation (Rambler): keep only safe flags; omit
            // enable_hide_rambler_al_idling_state and filter_rambler_contributed_input_view_session
            // which leave keyboard root invisible with only the bottom bar stuck on screen.
            for (String f : new String[] {"show_rambler_dict_settings", "enable_agentic_dictation",
                    "config_agentic_dictation", "enable_jetson_in_toolbar",
                    "rambler_motion_with_gradient_color", "agentic_dictation_spot_light2",
                    "agentic_dictation_new_gi_motion", "enable_jetson_s3_quota_experiment_override",
                    "agentic_dictation_disable_pre_session_quota_check",
                    "enable_pcm_audio_caching_for_offline_fallback"}) {
                flags.put(f, Boolean.TRUE);
            }
            flags.put("ad_activation_type", 2L);
            // Keep Rambler's own toolbar enabled so accessory/listening mode renders visibly on 18.8.4+.
            flags.put("enable_rambler_al_toolbar", Boolean.TRUE);
            flags.put("agentic_dictation_enable_proactive_parallel_asr", Boolean.FALSE);
            if (on(Prefs.RAMBLER_VERBATIM)) {
                flags.put("jetson_lite_skip_cleanup_byte_threshold", Long.MAX_VALUE);
            }
        } else {
            // 关闭 Rambler 时显式压掉服务端灰度下来的全部 Agentic Dictation / Jetson / 渐变条标志，
            // 避免关开关后 Gboard 仍走整段云端缓冲润色。
            for (String f : new String[] {"show_rambler_dict_settings", "enable_agentic_dictation",
                    "config_agentic_dictation", "enable_jetson_in_toolbar",
                    "rambler_motion_with_gradient_color", "agentic_dictation_spot_light2",
                    "agentic_dictation_new_gi_motion", "enable_rambler_al_toolbar"}) {
                flags.put(f, Boolean.FALSE);
            }
        }
        if (on(Prefs.EMOJI_KITCHEN, true)) {
            flags.put("enable_transition_between_emoji_and_emoji_kitchen_browse", Boolean.TRUE);
            flags.put("enable_play_emoji_kitchen_mix_animation", Boolean.TRUE);
            flags.put("emoji_kitchen_sticker_share_confirmation_app_restriction", "*");
            flags.put("supported_languages_for_emoji_kitchen_search_in_browse", "*");
        }
        if (on(Prefs.EMOJI_EXTRAS)) {
            for (String f : new String[] {"enable_semantic_emoji", "enable_emoji_group_candidate_ui",
                    "enable_handle_emoji_for_expression_candidates", "enable_emoji_mistap",
                    "concept_prediction_sample_emoji_by_popularity", "emotion_model_enabled",
                    "emotion_model_enabled_in_gif_tab", "enable_fallback_for_emoji_search_server_error",
                    "enable_emoji_variant_mapping_for_emoji_candidates"}) {
                flags.put(f, Boolean.TRUE);
            }
            flags.put("fast_access_bar_enabled_keyboard_types",
                    "prime,digit,symbol,alphabet,tri_state_digit,clipboard,text_editing");
        }
        if (on(Prefs.PIXEL_EXTRAS)) {
            for (String f : new String[] {"allow_mixed_language_and_digits",
                    "enable_punctuation_spacing_normalization", "enable_personalize_top_bar",
                    "enable_language_order_menu", "enable_adaptive_language_switching_cost",
                    "enable_one_handed_dialog", "enable_contextual_gif_search_query_suggestion",
                    "enable_proactive_gif_categories_with_icon", "enable_text_conversion",
                    "enable_neural_otf_rescoring"}) {
                flags.put(f, Boolean.TRUE);
            }
        }
        return flags;
    }

    void install(ClassLoader loader, ApplicationInfo app) {
        if (loader == null || app == null || app.sourceDir == null) return;
        this.installedApp = app;
        Map<String, Object> flags = buildFlagOverrides(app);
        this.activeFlags = flags;
        ensureFlagPrefsListener();
        boolean aiWriting = on(Prefs.AI_WRITING, true);
        String stamp = cacheStamp(app);
        try (DexKitHolder dexkit = new DexKitHolder(app.sourceDir)) {
            // 始终安装 flag getter hook，确保启动时全关、运行中再打开开关时 activeFlags 仍可生效
            try {
                hookFlags(loader, app, stamp, dexkit);
            } catch (Throwable failure) {
                module.error("hidden flags unavailable", failure);
            }
            if (aiWriting) {
                try {
                    hookWritingToolsEntrance(loader, app, stamp, dexkit);
                } catch (Throwable failure) {
                    module.error("writing tools entrance unavailable", failure);
                }
            }
            if (on(Prefs.ADV_VOICE, true)) {
                if (!hasSplit(app, "dictation_feature_split")) {
                    try {
                        hookDictationSplitNow(loader, app, stamp, dexkit);
                    } catch (Throwable failure) {
                        module.error("dictation module install hook unavailable", failure);
                    }
                }
                try {
                    hookTurkishDictation(loader, app, stamp, dexkit);
                } catch (Throwable failure) {
                    module.error("turkish dictation unavailable", failure);
                }
            }
        }
        if (on(Prefs.TRACKPAD)) {
            try {
                hookScrubPreference();
            } catch (Throwable failure) {
                module.error("trackpad preference unavailable", failure);
            }
        }
        try {
            hookBottomPadding(loader);
        } catch (Throwable failure) {
            module.error("bottom padding unavailable", failure);
        }
        if (on(Prefs.SWIPE_DISMISS)) {
            try {
                hookSwipeDismiss(loader);
                module.info("swipe dismiss ready");
            } catch (Throwable failure) {
                module.error("swipe dismiss unavailable", failure);
            }
        }
        if (on(Prefs.TRANSLATE_UNLIMIT)) {
            try {
                hookTranslateLimit();
                module.info("translate limit removed");
            } catch (Throwable failure) {
                module.error("translate limit hook unavailable", failure);
            }
        }
        if (on(Prefs.SHIFT_DELETE) || pinyinRawEnabled()) {
            try {
                hookInputEvents(loader);
                if (on(Prefs.SHIFT_DELETE)) module.info("shift delete ready");
                if (pinyinRawEnabled()) module.info("pinyin raw commit ready");
            } catch (Throwable failure) {
                module.error("input events unavailable", failure);
            }
        }
        if (pinyinRawEnabled()) {
            try {
                hookPinyinDigitRaw(loader);
            } catch (Throwable failure) {
                module.error("pinyin raw commit unavailable", failure);
            }
        }
    }

    private String cacheStamp(ApplicationInfo app) {
        File apk = new File(app.sourceDir);
        long modStamp = 0L;
        try {
            String modPath = module.getModuleApplicationInfo().sourceDir;
            if (modPath != null) modStamp = new File(modPath).lastModified();
        } catch (Throwable ignored) { }
        return apk.length() + ":" + apk.lastModified() + ":" + BuildConfig.VERSION_CODE + ":" + modStamp + ":v2";
    }

    // ---------------------------------------------------------------- hidden flags

    private void hookFlags(ClassLoader loader, ApplicationInfo app, String stamp,
            DexKitHolder dexkit) throws Exception {
        Method getter = flagGetter(loader, app, stamp, dexkit);
        Field name = null;
        for (Field f : getter.getDeclaringClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.getType() != String.class) continue;
            if (name != null) throw new IllegalStateException("flag name field is ambiguous");
            name = f;
        }
        if (name == null) throw new IllegalStateException("flag name field missing");
        name.setAccessible(true);
        Field nameField = name;
        module.hook(getter, chain -> {
            Object result = chain.proceed();
            Object key = nameField.get(chain.getThisObject());
            Map<String, Object> overrides = activeFlags;
            Object forced = key == null || overrides == null ? null : overrides.get(key);
            if (forced == null) return result;
            if (result == null) return forced instanceof Boolean ? forced : null;
            return forcedValue((String) key, result, forced);
        });
        module.info("hidden flags ready: " + activeFlags.keySet() + " via "
                + getter.getDeclaringClass().getName() + "." + getter.getName());
    }

    /** The value a hidden flag reads as: only a value of the same type is ever replaced. */
    private static Object forcedValue(String key, Object result, Object forced) {
        if (forced instanceof Boolean) return result instanceof Boolean ? forced : result;
        if (forced instanceof Long) {
            if (!(result instanceof Long)) return result;
            // Haptics: Gboard keeps intensity control off by asking for an impossible SDK (1024).
            if ("vibration_effect_min_sdk".equals(key)) return Long.valueOf(1024L).equals(result) ? forced : result;
            if ("split_keyboard_default_input_area_width_dp".equals(key)) {
                return ((Long) result) > ((Long) forced) ? forced : result;
            }
            return forced;
        }
        if (forced instanceof Double) {
            // Writing tools: the output-language filter drops Turkish results; turn it off.
            if ("writing_tools_language_similarity_threshold".equals(key)) return result instanceof Double ? forced : result;
            // Foldable split: raise a stricter aspect-ratio ceiling so wide/tall inner screens
            // still qualify for foldable mode; a looser remote value is kept.
            if ("foldable_aspect_ratio_max".equals(key)) return result instanceof Double d && d < (Double) forced ? forced : result;
            // Next-word threshold: only relax a stricter threshold, keeping any looser remote value.
            return result instanceof Double d && d > (Double) forced ? forced : result;
        }
        if (forced instanceof String) {
            if (!(result instanceof String text)) return result;
            if ("nga_lab_modeless_smartedit_regex_version".equals(key)
                    || "writing_helper_model_version".equals(key)
                    || "writing_helper_voice_input_model_version".equals(key)
                    || "writing_helper_text_stylization_model_version".equals(key)) {
                return text.isEmpty() ? forced : result;
            }
            return forced;
        }
        return result;
    }

    /**
     * The writing tools toolbar entrance needs a started GenAI handler. The server backend never
     * starts one, so the handler-type reader keeps answering "none" (1) and the entrance never
     * shows. That one answer is mapped to the proofread handler (2), as on Gboard's own fallback.
     * Resolved dynamically via DexKit (and cached per Gboard APK) so it survives Gboard updates.
     */
    private void hookWritingToolsEntrance(ClassLoader loader, ApplicationInfo app, String stamp,
            DexKitHolder dexkit) throws Exception {
        Method reader = writingToolsReader(loader, app, stamp, dexkit);
        if (reader == null) throw new IllegalStateException("writing tools handler reader not found");
        module.hook(reader, chain -> {
            Object result = chain.proceed();
            if (!on(Prefs.AI_WRITING, true)) return result;
            return Integer.valueOf(1).equals(result) ? Integer.valueOf(2) : result;
        });
        module.info("writing tools entrance ready via "
                + reader.getDeclaringClass().getName() + "." + reader.getName());
    }

    private static Method writingToolsReader(ClassLoader loader, ApplicationInfo app, String stamp,
            DexKitHolder dexkit) throws Exception {
        String dir = app.deviceProtectedDataDir != null ? app.deviceProtectedDataDir : app.dataDir;
        File cache = new File(dir, "files/xgboard_wt_reader");
        try {
            String[] saved = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8).split("\n");
            if (saved.length >= 2 && saved[0].equals(stamp) && saved[1].equals("FAIL")) {
                throw new IllegalStateException("writing tools reader search failed earlier for this Gboard version");
            }
            if (saved.length == 3 && saved[0].equals(stamp)) {
                Method m = loader.loadClass(saved[1]).getDeclaredMethod(saved[2]);
                if (m.getReturnType() == int.class && Modifier.isStatic(m.getModifiers())) return m;
            }
        } catch (IllegalStateException known) {
            throw known;
        } catch (Throwable ignored) { }
        String process = android.app.Application.getProcessName();
        if (process != null && !process.equals(app.processName != null ? app.processName : app.packageName)) {
            return null;
        }
        Method found;
        try {
            found = searchWritingToolsReader(loader, dexkit);
        } catch (Throwable failure) {
            String message = String.valueOf(failure.getMessage());
            if (failure instanceof IllegalStateException && message.startsWith("writing tools reader ")) {
                save(cache, stamp + "\nFAIL\n" + failure);
            }
            throw failure instanceof Exception e ? e : new IllegalStateException(failure);
        }
        save(cache, stamp + "\n" + found.getDeclaringClass().getName() + "\n" + found.getName());
        return found;
    }

    private static List<Class<?>> findClassesUsingStrings(ClassLoader loader, DexKitHolder dexkit,
            List<String> strings) throws Exception {
        Object bridge = dexkit.open();
        Class<?> bridgeType = dexkit.bridgeType();
        Class<?> matcherType = Class.forName("org.luckypray.dexkit.query.matchers.ClassMatcher");
        Object matcher = matcherType.getMethod("create").invoke(null);
        matcher = matcherType.getMethod("usingStrings", java.util.Collection.class).invoke(matcher, strings);
        Class<?> findType = Class.forName("org.luckypray.dexkit.query.FindClass");
        Object find = findType.getMethod("create").invoke(null);
        find = findType.getMethod("matcher", matcherType).invoke(find, matcher);
        List<?> results = (List<?>) bridgeType.getMethod("findClass", findType).invoke(bridge, find);
        List<Class<?>> out = new java.util.ArrayList<>(results.size());
        for (Object data : results) {
            out.add((Class<?>) data.getClass().getMethod("getInstance", ClassLoader.class).invoke(data, loader));
        }
        return out;
    }

    private static Method searchWritingToolsReader(ClassLoader loader, DexKitHolder dexkit) throws Exception {
        List<Class<?>> classes = findClassesUsingStrings(loader, dexkit, java.util.Arrays.asList(
                "ProofreadModelProvisionedTag",
                "CurrentHandlerModelProvisionedTag",
                "HandlerEverProvisionedTag"));
        Method found = null;
        for (Class<?> cls : classes) {
            for (Method m : cls.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 0
                        && m.getReturnType() == int.class) {
                    if (found != null) {
                        throw new IllegalStateException("writing tools reader is ambiguous: " + found + ", " + m);
                    }
                    found = m;
                }
            }
        }
        if (found == null) throw new IllegalStateException("writing tools reader not found");
        return found;
    }

    private static final class TurkishDictationTarget {
        final Class<?> checker;
        final Field locales;
        final Method engine;
        final Method availability;
        final Object sbgAvailable;

        TurkishDictationTarget(Class<?> checker, Field locales, Method engine, Method availability, Object sbgAvailable) {
            this.checker = checker;
            this.locales = locales;
            this.engine = engine;
            this.availability = availability;
            this.sbgAvailable = sbgAvailable;
        }
    }

    /**
     * Smart dictation is limited to a locale list (EligibilityChecker's supportedLocales Set) and
     * the on-device engine to English only (LimitedFeaturesEligibilityChecker), while SbgChecker
     * maps locale availability to SBG_AVAILABLE. All targets are resolved dynamically via DexKit
     * and cached per Gboard APK so they survive Gboard updates.
     */
    private void hookTurkishDictation(ClassLoader loader, ApplicationInfo app, String stamp,
            DexKitHolder dexkit) throws Exception {
        TurkishDictationTarget target = turkishDictationTarget(loader, app, stamp, dexkit);
        if (target == null) return;
        final java.util.Locale tr = java.util.Locale.forLanguageTag("tr-TR");
        final boolean hasDictationSplit = hasSplit(app, "dictation_feature_split");
        target.locales.setAccessible(true);
        for (Constructor<?> c : target.checker.getDeclaredConstructors()) {
            module.hook(c, chain -> {
                Object result = chain.proceed();
                if (!on(Prefs.ADV_VOICE, true)) return result;
                Object self = chain.getThisObject();
                Object current = target.locales.get(self);
                if (current instanceof Set<?> currentSet) {
                    Object toAdd = resolveTurkishSetElement(currentSet, tr);
                    if (toAdd != null && !currentSet.contains(toAdd)) {
                        Set<Object> wider = new HashSet<>(currentSet);
                        wider.add(toAdd);
                        Object wrapped = adaptSetFieldType(target.locales.getType(), wider);
                        if (wrapped != null) {
                            target.locales.set(self, wrapped);
                        }
                    }
                }
                return result;
            });
        }
        module.hook(target.engine, chain -> {
            if (!on(Prefs.ADV_VOICE, true)) return chain.proceed();
            Object arg = chain.getArg(0);
            if (arg instanceof java.util.Locale && "tr".equals(((java.util.Locale) arg).getLanguage())) {
                return Boolean.TRUE;
            }
            return chain.proceed();
        });
        if (hasDictationSplit) {
            module.hook(target.availability, chain -> {
                Object result = chain.proceed();
                if (!on(Prefs.ADV_VOICE, true)) return result;
                Object lang = chain.getArg(1);
                return isTurkishTag(lang) ? target.sbgAvailable : result;
            });
        }
        module.info("turkish dictation ready via "
                + target.checker.getName() + "." + target.locales.getName() + ", "
                + target.engine.getDeclaringClass().getName() + "." + target.engine.getName()
                + (hasDictationSplit
                        ? ", " + target.availability.getDeclaringClass().getName() + "." + target.availability.getName()
                        : " (sbg skipped: split missing)"));
    }

    private static boolean isTurkishTag(Object value) {
        if (!(value instanceof String s)) return false;
        String lower = s.toLowerCase(java.util.Locale.ROOT);
        return "tr".equals(lower) || lower.startsWith("tr-") || lower.startsWith("tr_");
    }

    private static Object resolveTurkishSetElement(Set<?> current, java.util.Locale trLocale) {
        for (Object item : current) {
            if (item == null) continue;
            if (item instanceof java.util.Locale) return trLocale;
            if (item instanceof String) return "tr-TR";
            return null;
        }
        return trLocale;
    }

    private static Object adaptSetFieldType(Class<?> fieldType, Set<Object> set) {
        if (fieldType.isInstance(set)) return set;
        try {
            Method copyOf = fieldType.getMethod("copyOf", java.util.Collection.class);
            Object copied = copyOf.invoke(null, set);
            if (fieldType.isInstance(copied)) return copied;
        } catch (Throwable ignored) { }
        return null;
    }

    private static TurkishDictationTarget turkishDictationTarget(ClassLoader loader, ApplicationInfo app,
            String stamp, DexKitHolder dexkit) throws Exception {
        String dir = app.deviceProtectedDataDir != null ? app.deviceProtectedDataDir : app.dataDir;
        File cache = new File(dir, "files/xgboard_tr_dictation");
        try {
            String[] saved = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8).split("\n");
            if (saved.length >= 2 && saved[0].equals(stamp) && saved[1].equals("FAIL")) {
                throw new IllegalStateException("turkish dictation search failed earlier for this Gboard version");
            }
            if (saved.length == 7 && saved[0].equals(stamp)) {
                Class<?> checker = loader.loadClass(saved[1]);
                Field locales = checker.getDeclaredField(saved[2]);
                Class<?> limited = loader.loadClass(saved[3]);
                Method engine = limited.getDeclaredMethod(saved[4], java.util.Locale.class);
                Class<?> sbg = loader.loadClass(saved[5]);
                Method avail = findSbgAvailabilityMethod(sbg, saved[6]);
                if (Set.class.isAssignableFrom(locales.getType()) && engine.getReturnType() == boolean.class && avail != null) {
                    Object sbgAvailable = sbgAvailableEnum(avail.getReturnType());
                    if (sbgAvailable != null) {
                        return new TurkishDictationTarget(checker, locales, engine, avail, sbgAvailable);
                    }
                }
            }
        } catch (IllegalStateException known) {
            throw known;
        } catch (Throwable ignored) { }
        String process = android.app.Application.getProcessName();
        if (process != null && !process.equals(app.processName != null ? app.processName : app.packageName)) {
            return null;
        }
        TurkishDictationTarget found;
        try {
            found = searchTurkishDictation(loader, dexkit);
        } catch (Throwable failure) {
            String message = String.valueOf(failure.getMessage());
            if (failure instanceof IllegalStateException && message.startsWith("turkish dictation ")) {
                save(cache, stamp + "\nFAIL\n" + failure);
            }
            throw failure instanceof Exception e ? e : new IllegalStateException(failure);
        }
        save(cache, stamp + "\n"
                + found.checker.getName() + "\n" + found.locales.getName() + "\n"
                + found.engine.getDeclaringClass().getName() + "\n" + found.engine.getName() + "\n"
                + found.availability.getDeclaringClass().getName() + "\n" + found.availability.getName());
        return found;
    }

    private static TurkishDictationTarget searchTurkishDictation(ClassLoader loader, DexKitHolder dexkit) throws Exception {
        // 1. EligibilityChecker: holds the unique non-static Set field (supportedLocales).
        Class<?> checker = null;
        Field locales = null;
        for (Class<?> cls : findClassesUsingStrings(loader, dexkit, java.util.Arrays.asList(
                "com/google/android/libraries/inputmethod/voice/smartdictation/service/keyboardstate/EligibilityChecker",
                "supportedLocales"))) {
            Field setField = null;
            int setCount = 0;
            for (Field f : cls.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && Set.class.isAssignableFrom(f.getType())) {
                    setField = f;
                    setCount++;
                }
            }
            if (setCount == 1) {
                if (checker != null) throw new IllegalStateException("turkish dictation checker is ambiguous");
                checker = cls;
                locales = setField;
            }
        }
        if (checker == null || locales == null) {
            throw new IllegalStateException("turkish dictation checker not found");
        }
        // 2. LimitedFeaturesEligibilityChecker: unique boolean(Locale) method checking en-US..en-GB.
        Method engine = null;
        for (Class<?> cls : findClassesUsingStrings(loader, dexkit, java.util.Arrays.asList(
                "com/google/android/libraries/inputmethod/voice/smartdictation/service/keyboardstate/LimitedFeaturesEligibilityChecker",
                "en-US"))) {
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == java.util.Locale.class
                        && m.getReturnType() == boolean.class) {
                    if (engine != null) throw new IllegalStateException("turkish dictation engine check is ambiguous");
                    engine = m;
                }
            }
        }
        if (engine == null) {
            throw new IllegalStateException("turkish dictation engine check not found");
        }
        // 3. SbgChecker: static method (?, String) returning enum with constant SBG_AVAILABLE.
        Method avail = null;
        Object sbgAvailable = null;
        for (Class<?> cls : findClassesUsingStrings(loader, dexkit, java.util.Arrays.asList(
                "com/google/android/libraries/inputmethod/voice/smartdictation/service/sbg/SbgChecker",
                "updateLanguagePackVersion"))) {
            Method m = findSbgAvailabilityMethod(cls, null);
            if (m != null) {
                if (avail != null) throw new IllegalStateException("turkish dictation availability is ambiguous");
                avail = m;
                sbgAvailable = sbgAvailableEnum(m.getReturnType());
            }
        }
        if (avail == null || sbgAvailable == null) {
            throw new IllegalStateException("turkish dictation availability not found");
        }
        return new TurkishDictationTarget(checker, locales, engine, avail, sbgAvailable);
    }

    private static Method findSbgAvailabilityMethod(Class<?> sbg, String expectedName) {
        Method found = null;
        for (Method m : sbg.getDeclaredMethods()) {
            if (expectedName != null && !m.getName().equals(expectedName)) continue;
            Class<?>[] p = m.getParameterTypes();
            if (Modifier.isStatic(m.getModifiers()) && p.length == 2 && p[1] == String.class
                    && sbgAvailableEnum(m.getReturnType()) != null) {
                if (found != null) return null;
                found = m;
            }
        }
        return found;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object sbgAvailableEnum(Class<?> type) {
        if (type == null || !type.isEnum()) return null;
        try {
            return Enum.valueOf((Class) type, "SBG_AVAILABLE");
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static final class DictationSplitTarget {
        final Class<?> request;
        final Class<?> builder;
        final Constructor<?> makeRequest;
        final Constructor<?> makeBuilder;
        final Method addModule;
        final Method deferredInstall;
        final Method startInstall;

        DictationSplitTarget(Class<?> request, Class<?> builder, Constructor<?> makeRequest,
                Constructor<?> makeBuilder, Method addModule, Method deferredInstall, Method startInstall) {
            this.request = request;
            this.builder = builder;
            this.makeRequest = makeRequest;
            this.makeBuilder = makeBuilder;
            this.addModule = addModule;
            this.deferredInstall = deferredInstall;
            this.startInstall = startInstall;
        }
    }

    /**
     * Gboard asks Play for its dictation module (libdictation_jni, needed for on-device voice with
     * automatic punctuation) as a deferred install, which Play may postpone for days. Turn that one
     * request into an immediate install. Play Core classes are resolved dynamically via DexKit and
     * cached per Gboard APK so they survive Gboard updates.
     */
    private void hookDictationSplitNow(ClassLoader loader, ApplicationInfo app, String stamp,
            DexKitHolder dexkit) throws Exception {
        DictationSplitTarget target = dictationSplitTarget(loader, app, stamp, dexkit);
        if (target == null) return;
        target.makeRequest.setAccessible(true);
        target.makeBuilder.setAccessible(true);
        target.addModule.setAccessible(true);
        target.startInstall.setAccessible(true);
        module.hook(target.deferredInstall, chain -> {
            Object arg = chain.getArg(0);
            if (arg instanceof List<?> requested && requested.contains("dictation_feature_split")) {
                try {
                    Object b = target.makeBuilder.newInstance();
                    target.addModule.invoke(b, "dictation_feature_split");
                    Object result = target.startInstall.invoke(chain.getThisObject(), target.makeRequest.newInstance(b));
                    module.info("dictation module install started now");
                    List<Object> others = new java.util.ArrayList<>();
                    for (Object item : requested) {
                        if (!"dictation_feature_split".equals(item)) others.add(item);
                    }
                    if (!others.isEmpty()) {
                        try {
                            Object[] args = chain.getArgs().toArray();
                            args[0] = others;
                            chain.proceed(args);
                        } catch (Throwable forwardFailure) {
                            module.error("deferred split forward failed", forwardFailure);
                        }
                    }
                    return result;
                } catch (Throwable failure) {
                    module.error("immediate dictation install failed", failure);
                }
            }
            return chain.proceed();
        });
        module.info("dictation module install hook ready via "
                + target.deferredInstall.getDeclaringClass().getName() + "." + target.deferredInstall.getName());
    }

    private static DictationSplitTarget dictationSplitTarget(ClassLoader loader, ApplicationInfo app,
            String stamp, DexKitHolder dexkit) throws Exception {
        String dir = app.deviceProtectedDataDir != null ? app.deviceProtectedDataDir : app.dataDir;
        File cache = new File(dir, "files/xgboard_dictation_split");
        try {
            String[] saved = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8).split("\n");
            if (saved.length >= 2 && saved[0].equals(stamp) && saved[1].equals("FAIL")) {
                throw new IllegalStateException("dictation split search failed earlier for this Gboard version");
            }
            if (saved.length == 7 && saved[0].equals(stamp)) {
                Class<?> request = loader.loadClass(saved[1]);
                Class<?> builder = loader.loadClass(saved[2]);
                Constructor<?> makeRequest = request.getDeclaredConstructor(builder);
                Constructor<?> makeBuilder = builder.getDeclaredConstructor();
                Method addModule = builder.getDeclaredMethod(saved[3], String.class);
                Class<?> impl = loader.loadClass(saved[4]);
                Method deferred = impl.getDeclaredMethod(saved[5], List.class);
                Method start = impl.getDeclaredMethod(saved[6], request);
                if (deferred.getReturnType() == start.getReturnType()) {
                    return new DictationSplitTarget(request, builder, makeRequest, makeBuilder, addModule, deferred, start);
                }
            }
        } catch (IllegalStateException known) {
            throw known;
        } catch (Throwable ignored) { }
        String process = android.app.Application.getProcessName();
        if (process != null && !process.equals(app.processName != null ? app.processName : app.packageName)) {
            return null;
        }
        DictationSplitTarget found;
        try {
            found = searchDictationSplit(loader, dexkit);
        } catch (Throwable failure) {
            String message = String.valueOf(failure.getMessage());
            if (failure instanceof IllegalStateException && message.startsWith("dictation split ")) {
                save(cache, stamp + "\nFAIL\n" + failure);
            }
            throw failure instanceof Exception e ? e : new IllegalStateException(failure);
        }
        save(cache, stamp + "\n"
                + found.request.getName() + "\n" + found.builder.getName() + "\n" + found.addModule.getName() + "\n"
                + found.deferredInstall.getDeclaringClass().getName() + "\n"
                + found.deferredInstall.getName() + "\n" + found.startInstall.getName());
        return found;
    }

    private static DictationSplitTarget searchDictationSplit(ClassLoader loader, DexKitHolder dexkit) throws Exception {
        // 1. SplitInstallRequest: toString() formats "SplitInstallRequest{modulesNames=%s,languages=%s}".
        Class<?> request = null;
        Class<?> builder = null;
        Constructor<?> makeRequest = null;
        Constructor<?> makeBuilder = null;
        Method addModule = null;
        for (Class<?> cls : findClassesUsingStrings(loader, dexkit,
                Collections.singletonList("SplitInstallRequest{modulesNames=%s,languages=%s}"))) {
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                if (c.getParameterCount() != 1) continue;
                Class<?> bType = c.getParameterTypes()[0];
                Constructor<?> bCtor;
                try { bCtor = bType.getDeclaredConstructor(); } catch (NoSuchMethodException ignored) { continue; }
                Method add = null;
                int addCount = 0;
                for (Method m : bType.getDeclaredMethods()) {
                    if (!Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 1
                            && m.getParameterTypes()[0] == String.class) {
                        add = m;
                        addCount++;
                    }
                }
                if (addCount == 1) {
                    if (request != null) throw new IllegalStateException("dictation split request is ambiguous");
                    request = cls;
                    builder = bType;
                    makeRequest = c;
                    makeBuilder = bCtor;
                    addModule = add;
                }
            }
        }
        if (request == null) {
            throw new IllegalStateException("dictation split request not found");
        }
        // 2. SplitInstallManager impl: logs both "deferredInstall(%s)" and "startInstall(%s,%s)".
        //    Match deferredInstall directly via MethodMatcher usingStrings("deferredInstall(%s)") so
        //    other Task(List) methods (deferredUninstall / deferredLanguageInstall) never cause ambiguity.
        Method deferred = null;
        Method start = null;
        List<Method> deferredByString = findMethodsUsingStrings(
                loader, dexkit, Collections.singletonList("deferredInstall(%s)"));
        for (Class<?> impl : findClassesUsingStrings(loader, dexkit,
                java.util.Arrays.asList("deferredInstall(%s)", "startInstall(%s,%s)"))) {
            Method s = null;
            for (Method m : impl.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) && !m.isSynthetic() && !m.isBridge()
                        && m.getParameterCount() == 1 && m.getParameterTypes()[0] == request) {
                    if (s != null) { s = null; break; }
                    s = m;
                }
            }
            if (s == null) continue;
            Method d = null;
            for (Method m : deferredByString) {
                if (m.getDeclaringClass() == impl && !Modifier.isStatic(m.getModifiers())
                        && !m.isSynthetic() && !m.isBridge()
                        && m.getParameterCount() == 1 && m.getParameterTypes()[0] == List.class
                        && m.getReturnType() == s.getReturnType()) {
                    if (d != null && !d.equals(m)) { d = null; break; }
                    d = m;
                }
            }
            if (d == null) {
                for (Method m : impl.getDeclaredMethods()) {
                    if (!Modifier.isStatic(m.getModifiers()) && !m.isSynthetic() && !m.isBridge()
                            && m.getParameterCount() == 1 && m.getParameterTypes()[0] == List.class
                            && m.getReturnType() == s.getReturnType()) {
                        if (d != null) { d = null; break; }
                        d = m;
                    }
                }
            }
            if (d != null) {
                if (deferred != null) throw new IllegalStateException("dictation split manager is ambiguous");
                deferred = d;
                start = s;
            }
        }
        if (deferred == null || start == null) {
            throw new IllegalStateException("dictation split manager not found");
        }
        return new DictationSplitTarget(request, builder, makeRequest, makeBuilder, addModule, deferred, start);
    }

    private static List<Method> findMethodsUsingStrings(ClassLoader loader, DexKitHolder dexkit,
            List<String> strings) throws Exception {
        Object bridge = dexkit.open();
        Class<?> bridgeType = dexkit.bridgeType();
        Class<?> matcherType = Class.forName("org.luckypray.dexkit.query.matchers.MethodMatcher");
        Object matcher = matcherType.getMethod("create").invoke(null);
        matcher = matcherType.getMethod("usingStrings", java.util.Collection.class).invoke(matcher, strings);
        Class<?> findType = Class.forName("org.luckypray.dexkit.query.FindMethod");
        Object find = findType.getMethod("create").invoke(null);
        find = findType.getMethod("matcher", matcherType).invoke(find, matcher);
        List<?> results = (List<?>) bridgeType.getMethod("findMethod", findType).invoke(bridge, find);
        List<Method> out = new java.util.ArrayList<>(results.size());
        for (Object data : results) {
            try {
                out.add((Method) data.getClass().getMethod("getMethodInstance", ClassLoader.class)
                        .invoke(data, loader));
            } catch (Throwable ignored) { }
        }
        return out;
    }

    /**
     * The flag value getter: no arguments, returns Object, throws "Invalid flag: ". Cached per APK in
     * device-protected storage (Gboard can start before unlock); a failed search is cached too, so a
     * Gboard update that breaks it does not rescan the whole APK on every start. Only the main
     * process searches; other processes use the cache.
     */
    private Method flagGetter(ClassLoader loader, ApplicationInfo app, String stamp, DexKitHolder dexkit) throws Exception {
        String dir = app.deviceProtectedDataDir != null ? app.deviceProtectedDataDir : app.dataDir;
        File cache = new File(dir, "files/xgboard_flag_getter");
        try {
            String[] saved = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8).split("\n");
            if (saved.length >= 2 && saved[0].equals(stamp) && saved[1].equals("FAIL")) {
                throw new IllegalStateException("flag getter search failed earlier for this Gboard version");
            }
            if (saved.length == 3 && saved[0].equals(stamp)) {
                Method m = loader.loadClass(saved[1]).getDeclaredMethod(saved[2]);
                if (m.getReturnType() == Object.class) return m;
            }
        } catch (IllegalStateException known) {
            throw known;
        } catch (Throwable ignored) {
            // Search again below.
        }
        String process = android.app.Application.getProcessName();
        if (process != null && !process.equals(app.processName != null ? app.processName : app.packageName)) {
            throw new IllegalStateException("no cached flag getter in " + process);
        }
        Method found;
        try {
            found = searchFlagGetter(loader, dexkit);
        } catch (Throwable failure) {
            // Only a real "not found / ambiguous" answer is cached; a passing error is retried next start.
            String message = String.valueOf(failure.getMessage());
            if (failure instanceof IllegalStateException && message.startsWith("flag ")) {
                save(cache, stamp + "\nFAIL\n" + failure);
            }
            throw failure instanceof Exception e ? e : new IllegalStateException(failure);
        }
        save(cache, stamp + "\n" + found.getDeclaringClass().getName() + "\n" + found.getName());
        return found;
    }

    /** Lazy single-session holder so cold-start searches share one DexKitBridge instance. */
    private static final class DexKitHolder implements AutoCloseable {
        private final String apk;
        private Class<?> bridgeType;
        private Object bridge;
        private boolean openFailed;

        DexKitHolder(String apk) { this.apk = apk; }

        Object open() throws Exception {
            if (bridge == null) {
                if (openFailed) throw new IllegalStateException("DexKit unavailable");
                try {
                    System.loadLibrary("dexkit");
                    bridgeType = Class.forName("org.luckypray.dexkit.DexKitBridge");
                    Object companion = bridgeType.getField("Companion").get(null);
                    bridge = companion.getClass().getMethod("create", String.class).invoke(companion, apk);
                    if (bridge == null) throw new IllegalStateException("DexKit unavailable");
                } catch (Throwable t) {
                    openFailed = true;
                    throw t instanceof Exception e ? e : new IllegalStateException(t);
                }
            }
            return bridge;
        }

        Class<?> bridgeType() { return bridgeType; }

        @Override
        public void close() {
            if (bridge != null && bridgeType != null) {
                try { bridgeType.getMethod("close").invoke(bridge); } catch (Throwable ignored) { }
                bridge = null;
            }
        }
    }

    /** Writes through a temporary file and a rename, so a reader never sees half a cache. */
    private static void save(File cache, String text) {
        try {
            File parent = cache.getParentFile();
            if (parent != null) parent.mkdirs();
            File temp = new File(parent, cache.getName() + "." + android.os.Process.myPid() + ".tmp");
            Files.write(temp.toPath(), text.getBytes(StandardCharsets.UTF_8));
            if (!temp.renameTo(cache)) temp.delete();
        } catch (Throwable ignored) {
            // Cache is optional.
        }
    }

    private static Method searchFlagGetter(ClassLoader loader, DexKitHolder dexkit) throws Exception {
        Object bridge = dexkit.open();
        Class<?> bridgeType = dexkit.bridgeType();
        Class<?> matcherType = Class.forName("org.luckypray.dexkit.query.matchers.MethodMatcher");
        Object matcher = matcherType.getMethod("create").invoke(null);
        matcher = matcherType.getMethod("usingStrings", java.util.Collection.class)
                .invoke(matcher, Collections.singletonList("Invalid flag: "));
        matcher = matcherType.getMethod("returnType", String.class).invoke(matcher, "java.lang.Object");
        Class<?> findType = Class.forName("org.luckypray.dexkit.query.FindMethod");
        Object find = findType.getMethod("create").invoke(null);
        find = findType.getMethod("matcher", matcherType).invoke(find, matcher);
        List<?> results = (List<?>) bridgeType.getMethod("findMethod", findType).invoke(bridge, find);
        Method found = null;
        for (Object data : results) {
            Method m = (Method) data.getClass().getMethod("getMethodInstance", ClassLoader.class)
                    .invoke(data, loader);
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers())
                    || m.isSynthetic() || m.isBridge()) continue;
            if (m.equals(found)) continue;
            if (found != null && !found.getDeclaringClass().equals(m.getDeclaringClass())) {
                throw new IllegalStateException("flag getter is ambiguous: " + found + ", " + m);
            }
            found = m;
        }
        if (found == null) throw new IllegalStateException("flag getter not found");
        return found;
    }

    /** Removes the character length filter on Gboard's inline Translate input box. */
    private void hookTranslateLimit() throws Exception {
        Method setFilters = android.widget.TextView.class.getDeclaredMethod(
                "setFilters", android.text.InputFilter[].class);
        module.hook(setFilters, chain -> {
            if (!on(Prefs.TRANSLATE_UNLIMIT)) return chain.proceed();
            Object self = chain.getThisObject();
            if (self instanceof TextView tv && isTranslateEditText(tv)) {
                Object arg = chain.getArg(0);
                if (arg instanceof android.text.InputFilter[] filters && filters.length > 0) {
                    java.util.List<android.text.InputFilter> kept = new java.util.ArrayList<>();
                    for (android.text.InputFilter f : filters) {
                        if (!(f instanceof android.text.InputFilter.LengthFilter)) kept.add(f);
                    }
                    if (kept.size() != filters.length) {
                        Object[] args = chain.getArgs().toArray();
                        args[0] = kept.toArray(new android.text.InputFilter[0]);
                        return chain.proceed(args);
                    }
                }
            }
            return chain.proceed();
        });
    }

    private static boolean isTranslateEditText(TextView tv) {
        if (!tv.getClass().getName().endsWith("EditTextOnKeyboard")) return false;
        int imeAction = tv.getImeOptions() & EditorInfo.IME_MASK_ACTION;
        if (imeAction == EditorInfo.IME_ACTION_SEARCH) return false;
        View cur = tv;
        for (int depth = 0; depth < 5 && cur != null; depth++) {
            int id = cur.getId();
            if (id != View.NO_ID) {
                try {
                    String name = cur.getResources().getResourceEntryName(id);
                    if (name != null && !"0_resource_name_obfuscated".equals(name)) {
                        String lower = name.toLowerCase(java.util.Locale.ROOT);
                        if (lower.contains("translate")) return true;
                        if (lower.contains("search") || lower.contains("emoji")
                                || lower.contains("gif") || lower.contains("sticker")) {
                            return false;
                        }
                    }
                } catch (Throwable ignored) { }
            }
            cur = cur.getParent() instanceof View parent ? parent : null;
        }
        return true;
    }

    /** Cursor trackpad also needs Gboard's "enable_scrub_move" preference. */
    private void hookScrubPreference() throws Exception {
        Class<?> impl = Class.forName("android.app.SharedPreferencesImpl");
        Method get = impl.getDeclaredMethod("getBoolean", String.class, boolean.class);
        module.hook(get, chain -> {
            Object result = chain.proceed();
            if (!on(Prefs.TRACKPAD)) return result;
            return "enable_scrub_move".equals(chain.getArg(0)) && Boolean.FALSE.equals(result) ? Boolean.TRUE : result;
        });
    }

    // ---------------------------------------------------------------- bottom padding

    // Use a non-app package byte (0x6e) so tag keys never collide with Gboard's 0x7f R.id table.
    private static final int BASE_PADDING = 0x6e0b5a01, LAST_PADDING = 0x6e0b5a02, WATCHED = 0x6e0b5a03;

    /** Raises the whole keyboard by the "bottom space" setting (dp), read again on every attach. */
    private void hookBottomPadding(ClassLoader loader) throws Exception {
        Class<?> view = loader.loadClass(INPUT_VIEW);
        for (java.lang.reflect.Constructor<?> c : view.getDeclaredConstructors()) {
            module.hook(c, chain -> {
                Object result = chain.proceed();
                // Chained constructors run this more than once for the same view.
                if (chain.getThisObject() instanceof View v && v.getTag(WATCHED) == null) {
                    v.setTag(WATCHED, Boolean.TRUE);
                    synchronized (inputViews) { inputViews.put(v, Boolean.TRUE); }
                    v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                        @Override public void onViewAttachedToWindow(View view) { pad(view); }
                        @Override public void onViewDetachedFromWindow(View view) { }
                    });
                }
                return result;
            });
        }
    }

    private final Map<View, Boolean> inputViews = new WeakHashMap<>();

    /** Called by XGboardModule on each keyboard show so a changed setting applies without restarting Gboard. */
    void refreshPadding() {
        java.util.List<View> views;
        synchronized (inputViews) { views = new java.util.ArrayList<>(inputViews.keySet()); }
        for (View v : views) if (v.isAttachedToWindow()) pad(v);
    }

    private void pad(View v) {
        int dp;
        SharedPreferences p = livePrefs();
        try { dp = p == null ? 0 : p.getInt(Prefs.BOTTOM_PADDING, 0); } catch (Throwable t) { dp = 0; }
        Object last = v.getTag(LAST_PADDING);
        // Never used: leave Gboard's own padding alone.
        if (dp <= 0 && last == null) return;
        int current = v.getPaddingBottom();
        int px = Math.round(Math.max(0, Math.min(64, dp)) * v.getResources().getDisplayMetrics().density);
        int base;
        if (CompactBar.isBottomBarActive()) {
            // CompactBar strips the navigation-bar inset under the HyperOS bar, so base is always 0.
            base = 0;
        } else {
            Object saved = v.getTag(BASE_PADDING);
            // If Gboard changed the padding since we last wrote it (rotation, insets, one-handed mode),
            // its new value is the base.
            base = last instanceof Integer l && current == l && saved instanceof Integer i ? i : current;
        }
        int target = base + px;
        v.setTag(BASE_PADDING, base);
        v.setTag(LAST_PADDING, dp > 0 ? target : null);
        if (current != target) {
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), target);
        }
    }

    // ---------------------------------------------------------------- swipe down to dismiss

    private static final String HOLDER =
            "com.google.android.libraries.inputmethod.keyboard.impl.KeyboardViewHolder";
    private final Map<View, Swipe> swipes = new WeakHashMap<>();
    private final ThreadLocal<Boolean> cancelling = ThreadLocal.withInitial(() -> false);
    private int headerId;

    private void hookSwipeDismiss(ClassLoader loader) throws Exception {
        Method dispatch = ownDispatch(loader.loadClass(HOLDER));
        module.hook(dispatch, chain -> {
            if (!on(Prefs.SWIPE_DISMISS)) return chain.proceed();
            View holder = (View) chain.getThisObject();
            MotionEvent event = (MotionEvent) chain.getArg(0);
            if (onHeaderTouch(holder, event)) return true;
            return chain.proceed();
        });
    }

    private boolean onHeaderTouch(View holder, MotionEvent event) {
        if (holder == null || event == null || !isHeader(holder) || cancelling.get()) return false;
        Swipe swipe = swipes.get(holder);
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (swipe == null) swipes.put(holder, swipe = new Swipe());
            swipe.begin(holder.isShown() && inside(holder, event), event.getPointerId(0),
                    event.getRawX(), event.getRawY(), event.getDownTime());
            return false;
        }
        if (swipe == null) return false;
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (swipe.consumed) return true;
            swipe.reset();
            return false;
        }
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
            boolean consumed = swipe.consumed;
            swipe.reset();
            return consumed;
        }
        if (action != MotionEvent.ACTION_MOVE || swipe.pointer < 0) return swipe.consumed;
        if (!holder.isShown()) {
            swipe.reset();
            return false;
        }
        if (swipe.consumed) return true;
        if (event.getPointerCount() != 1) {
            swipe.reset();
            return false;
        }
        int index = event.findPointerIndex(swipe.pointer);
        if (index < 0) {
            swipe.reset();
            return false;
        }
        float density = holder.getResources().getDisplayMetrics().density;
        float slop = ViewConfiguration.get(holder.getContext()).getScaledTouchSlop();
        if (!swipe.move(event.getPointerId(index), event.getRawX(), event.getRawY(), density, slop,
                event.getEventTime(), ViewConfiguration.getLongPressTimeout())) {
            return false;
        }
        InputMethodService ime = resolveIme(holder.getContext());
        if (ime == null) {
            swipe.reset();
            return false;
        }
        MotionEvent cancel = MotionEvent.obtain(event);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        cancelling.set(true);
        try {
            holder.dispatchTouchEvent(cancel);
        } finally {
            cancelling.remove();
            cancel.recycle();
        }
        ime.requestHideSelf(0);
        return true;
    }

    private InputMethodService resolveIme(Context context) {
        InputMethodService direct = service(context);
        if (direct != null) return direct;
        InputMethodService cached = activeIme.get();
        if (cached != null) return cached;
        Context runtimeCtx = GboardFlagRuntimeContext.resolveContext();
        return runtimeCtx instanceof InputMethodService ims ? ims : null;
    }

    /** Holder ids already known not to be the header, so touches skip the resource name lookup. */
    private final java.util.Set<Integer> notHeader = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private boolean isHeader(View holder) {
        if (headerId != 0) return holder.getId() == headerId;
        int id = holder.getId();
        if (id == View.NO_ID || notHeader.contains(id)) return false;
        try {
            if ("keyboard_header_view_holder".equals(holder.getResources().getResourceEntryName(id))) {
                headerId = id;
                return true;
            }
        } catch (Resources.NotFoundException ignored) {
            // Not the header.
        }
        notHeader.add(id);
        return false;
    }

    private static boolean inside(View v, MotionEvent e) {
        int[] at = new int[2];
        v.getLocationOnScreen(at);
        float x = e.getRawX(), y = e.getRawY();
        return v.getWidth() > 0 && v.getHeight() > 0 && x >= at[0] && x < at[0] + v.getWidth()
                && y >= at[1] && y < at[1] + v.getHeight();
    }

    private static InputMethodService service(Context context) {
        Context current = context;
        while (current instanceof ContextWrapper wrapper) {
            if (current instanceof InputMethodService ims) return ims;
            Context base = wrapper.getBaseContext();
            if (base == null || base == current) break;
            current = base;
        }
        return null;
    }

    /** Downward swipe on the toolbar: 48dp, mostly vertical, started within 300ms, done in 500ms. */
    private static final class Swipe {
        int pointer = -1;
        float downX, downY;
        long downTime;
        boolean leftSlop, consumed;

        void begin(boolean admitted, int id, float x, float y, long time) {
            reset();
            if (admitted && id >= 0) {
                pointer = id;
                downX = x;
                downY = y;
                downTime = time;
            }
        }

        boolean move(int id, float x, float y, float density, float slop, long time, long longPress) {
            if (id != pointer || consumed) return false;
            float dx = Math.abs(x - downX), dy = y - downY;
            slop = Math.max(slop, 0f);
            if (dy < -slop || (dx > slop && dx > dy)) {
                reset();
                return false;
            }
            if (time > 0 && downTime > 0 && time >= downTime) {
                long elapsed = time - downTime;
                long timeout = longPress > 0 ? Math.min(longPress, 300L) : 300L;
                if (elapsed > 500L) {
                    reset();
                    return false;
                }
                boolean still = dx <= slop && Math.abs(dy) <= slop;
                if (still || !leftSlop) {
                    if (elapsed >= timeout) {
                        reset();
                        return false;
                    }
                    if (!still) leftSlop = true;
                }
            }
            if (dy >= 48f * (density > 0 ? density : 1f) && dy >= dx * 1.2f) {
                consumed = true;
                return true;
            }
            return false;
        }

        void reset() {
            pointer = -1;
            downTime = 0;
            leftSlop = false;
            consumed = false;
        }
    }

    // ---------------------------------------------------------------- Shift + Backspace

    private static final String SOFT_KEY_DEF = "com.google.android.libraries.inputmethod.metadata.SoftKeyDef";
    private static final String INPUT_VIEW = "com.google.android.libraries.inputmethod.inputview.InputView";
    private static final int SHIFT_DOWN = -0x2730, SHIFT_UP = -0x2731;
    private volatile boolean shiftHeld;
    private volatile long digitTriggerAt;
    private volatile long globeTriggerAt;
    private volatile long globeCommittedAt;
    private EventShape shape;

    private boolean pinyinRawEnabled() {
        return on(Prefs.PINYIN_DIGIT_RAW, true) || on(Prefs.PINYIN_GLOBE_RAW, true);
    }

    /** Gboard 输入事件入口：同时供 Shift + Backspace、数字/切面板触发与地球键切换触发复用。 */
    private void hookInputEvents(ClassLoader loader) throws Exception {
        Method entry = null;
        Method dispatch = null;
        for (Class<?> c = loader.loadClass("com.android.inputmethod.latin.LatinIME");
                c != null && c != InputMethodService.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getParameterCount() != 1 || Modifier.isStatic(m.getModifiers())
                        || !isEvent(m.getParameterTypes()[0])) continue;
                if (m.getReturnType() == void.class) {
                    if (entry != null) throw new IllegalStateException("input entry is ambiguous: " + entry + ", " + m);
                    entry = m;
                } else if (m.getReturnType() == boolean.class && dispatch == null) {
                    dispatch = m;
                }
            }
        }
        if (entry == null) throw new IllegalStateException("input entry not found");
        shape = new EventShape(entry.getParameterTypes()[0]);
        module.hook(entry, chain -> {
            Object event = chain.getArg(0);
            if (pinyinRawEnabled()) notePinyinRawTrigger(event, chain.getThisObject());
            boolean shiftDeleteNow = on(Prefs.SHIFT_DELETE);
            Object mapped = shiftDeleteNow ? remap(event) : event;
            if (mapped == event) return chain.proceed();
            Object[] args = chain.getArgs().toArray();
            args[0] = mapped;
            return chain.proceed(args);
        });
        if (dispatch != null && pinyinRawEnabled()) {
            module.hook(dispatch, chain -> {
                if (pinyinRawEnabled()) notePinyinRawTrigger(chain.getArg(0), chain.getThisObject());
                return chain.proceed();
            });
        }
        Method touch = ownDispatch(loader.loadClass(INPUT_VIEW));
        module.hook(touch, chain -> {
            if (!on(Prefs.SHIFT_DELETE)) {
                shiftHeld = false;
                return chain.proceed();
            }
            MotionEvent e = (MotionEvent) chain.getArg(0);
            int masked = e == null ? -1 : e.getActionMasked();
            if (shiftHeld && (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_CANCEL)) {
                shiftHeld = false;
            }
            Object result = chain.proceed();
            if (shiftHeld && masked == MotionEvent.ACTION_UP) {
                shiftHeld = false;
            }
            return result;
        });
    }

    private static final int KEYCODE_CANDIDATE_SELECT = -10002;
    private static final int KEYCODE_READING_TEXT_SELECT = -10003;
    private static final int KEYCODE_SWITCH_KEYBOARD = -10004;
    private static final int KEYCODE_SWITCH_TO_NON_PRIME = -10030;
    private static final int KEYCODE_SWITCH_KEYBOARD_WITH_PAYLOAD = -10104;
    private static final int KEYCODE_SWITCH_KEYBOARD_AND_CLOSE_EXT = -10117;
    private static final int KEYCODE_DEACTIVATE_SUPP_KEYBOARD = -10160;
    private static final int KEYCODE_SWITCH_KEYBOARD_WITH_INPUT = -10210;

    private final PinyinDigitRewrite.RawLetterBuffer typedLetters = new PinyinDigitRewrite.RawLetterBuffer();
    private volatile boolean pinyinRawDisabled;
    private volatile boolean globeCjkComposing;
    private volatile boolean globePinyinSepComposing;
    private volatile boolean globeNonPinyinComposing;
    private volatile String globeComposingRaw;
    private volatile Object lastKeyEventObj;
    private volatile long lastKeyEventAt;
    private final ThreadLocal<Boolean> selfRewriting = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private volatile Method funnelCommitText;

    /**
     * 追踪原始拼音按键流（覆盖 Gboard 中文 inlineComposing=false 时不调 setComposingText("x") 的场景），
     * 并分别记录两个独立功能的触发器：
     * 1) 数字键按下或切往数字/符号面板（?123 / 123） -> 受 PINYIN_DIGIT_RAW 控制；
     * 2) 地球键切换语言/输入法 -> 受 PINYIN_GLOBE_RAW 控制（仅在活跃拼音组字态下生效）。
     * 忽略 IME_COMMIT_TEXT (-10216) 与 SHOW_SYSTEM_IME_PICKER (-10022)，并优先判断 1 字符 payload
     * 避免 ASCII '0'..'9' (48..57) 与 KeyEvent.KEYCODE_T..Z (48..54) 冲突。
     */
    private void notePinyinRawTrigger(Object event, Object imeObj) {
        EventShape s = shape;
        if (pinyinRawDisabled || s == null || event == null || event.getClass() != s.type) return;
        long nowEv = android.os.SystemClock.uptimeMillis();
        if (event == lastKeyEventObj && nowEv - lastKeyEventAt < 8L) return;
        lastKeyEventObj = event;
        lastKeyEventAt = nowEv;
        try {
            Object kind = s.action.get(event);
            String act = kind instanceof Enum<?> e ? e.name() : "";
            boolean isPress = "PRESS".equals(act) || act.isEmpty();
            boolean isDelete = isPress || act.contains("REPEAT") || act.contains("LONG");
            boolean digitOn = on(Prefs.PINYIN_DIGIT_RAW, true);
            boolean globeOn = on(Prefs.PINYIN_GLOBE_RAW, true);
            Object data = s.entries.get(event);
            if (data == null) return;
            int n = Array.getLength(data);
            for (int i = 0; i < n; i++) {
                Object entry = Array.get(data, i);
                if (entry == null) continue;
                int code = s.code.getInt(entry);
                if (PinyinGlobeRewrite.isIgnoredKeycode(code)) continue;
                if (isLanguageSwitch(code)) {
                    if (globeOn) {
                        globeTriggerAt = nowEv;
                        if (imeObj instanceof InputMethodService ims) {
                            commitRawOnGlobeSwitch(ims);
                        }
                    }
                    return;
                }
                if (code == KeyEvent.KEYCODE_DEL && isDelete) {
                    popTypedLetter();
                    return;
                }
                if (code == KeyEvent.KEYCODE_SPACE || code == KeyEvent.KEYCODE_ENTER
                        || code == KEYCODE_CANDIDATE_SELECT || code == KEYCODE_READING_TEXT_SELECT) {
                    clearTypedLetters();
                    clearGlobeComposingState();
                    consumeTriggers();
                    return;
                }
                Object payload = s.payload.get(entry);
                if (payload instanceof CharSequence cs && cs.length() == 1) {
                    char ch = cs.charAt(0);
                    if (PinyinDigitRewrite.isDigit(ch)) {
                        if (digitOn) digitTriggerAt = nowEv;
                        return;
                    }
                    if (isPress) {
                        if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) {
                            appendTypedLetter(ch);
                            consumeTriggers();
                        } else {
                            typedLetters.invalidate();
                        }
                        return;
                    }
                }
                if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) {
                    if (digitOn) digitTriggerAt = nowEv;
                    return;
                }
                if (isDigitPanelSwitch(code, payload)) {
                    if (digitOn) digitTriggerAt = nowEv;
                    return;
                }
                if (isPress && payload == null) {
                    char letter = extractAsciiLetterFromCode(code);
                    if (letter != 0) {
                        appendTypedLetter(letter);
                        consumeTriggers();
                        return;
                    }
                }
            }
        } catch (Throwable failure) {
            pinyinRawDisabled = true;
            clearTypedLetters();
            clearGlobeComposingState();
            consumeTriggers();
            module.error("pinyin trigger disabled", failure);
        }
    }

    private static char extractAsciiLetterFromCode(int code) {
        if (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z) {
            return (char) ('a' + (code - KeyEvent.KEYCODE_A));
        }
        if ((code >= 'a' && code <= 'z') || (code >= 'A' && code <= 'Z')) {
            return (char) code;
        }
        return 0;
    }

    private void appendTypedLetter(char c) {
        typedLetters.append(c, android.os.SystemClock.uptimeMillis());
    }

    private void popTypedLetter() {
        typedLetters.pop(android.os.SystemClock.uptimeMillis());
    }

    private String currentTypedLetters() {
        return typedLetters.snapshot(android.os.SystemClock.uptimeMillis());
    }

    private void clearTypedLetters() {
        typedLetters.clear();
    }

    private void clearGlobeComposingState() {
        globeCjkComposing = false;
        globePinyinSepComposing = false;
        globeNonPinyinComposing = false;
        globeComposingRaw = null;
    }

    private static boolean isChineseSubtype(InputMethodService ime) {
        if (ime == null) return false;
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) ime.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm == null) return false;
            android.view.inputmethod.InputMethodSubtype sub = imm.getCurrentInputMethodSubtype();
            if (sub == null) return false;
            String tag = sub.getLanguageTag();
            if (tag == null || tag.isEmpty()) tag = sub.getLocale();
            return PinyinGlobeRewrite.isChineseLanguageTag(tag);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 仅识别切往数字/符号面板（?123 / 123）的事件，绝不命中主键盘 prime/表情/剪贴板切换。 */
    private static boolean isDigitPanelSwitch(int code, Object payload) {
        if (code != KEYCODE_SWITCH_KEYBOARD
                && code != KEYCODE_SWITCH_TO_NON_PRIME
                && code != KEYCODE_SWITCH_KEYBOARD_WITH_PAYLOAD
                && code != KEYCODE_SWITCH_KEYBOARD_AND_CLOSE_EXT
                && code != KEYCODE_DEACTIVATE_SUPP_KEYBOARD
                && code != KEYCODE_SWITCH_KEYBOARD_WITH_INPUT) {
            return false;
        }
        if (payload == null) return false;
        String target = payload.toString().toLowerCase(java.util.Locale.ROOT);
        return target.contains("digit") || target.contains("symbol") || target.contains("number");
    }

    /** 点地球键切换语言或输入法时，仅在活跃拼音组字态下将原始字母直接上屏。 */
    private void commitRawOnGlobeSwitch(InputMethodService ime) {
        if (pinyinRawDisabled || ime == null || !on(Prefs.PINYIN_GLOBE_RAW, true)) return;
        android.view.inputmethod.InputConnection ic = ime.getCurrentInputConnection();
        if (ic == null) return;
        String raw = globeComposingRaw != null ? globeComposingRaw : currentTypedLetters();
        if (!PinyinGlobeRewrite.isActivePinyinComposition(
                globeCjkComposing, globePinyinSepComposing, globeNonPinyinComposing,
                isChineseSubtype(ime), raw)) {
            return;
        }
        clearTypedLetters();
        clearGlobeComposingState();
        clearComposingState(ic);
        consumeTriggers();
        globeCommittedAt = android.os.SystemClock.uptimeMillis();
        selfRewriting.set(Boolean.TRUE);
        try {
            ic.commitText(raw, 1);
            module.info("pinyin globe commit: " + raw.length() + " raw");
        } catch (Throwable failure) {
            module.error("pinyin globe commit failed", failure);
        } finally {
            selfRewriting.set(Boolean.FALSE);
        }
    }

    /** 兜底拦截 InputMethodService 级别的切输入法入口（覆盖小米底栏/系统地球键切换）。 */
    private void hookImeSwitchForGlobe() {
        int hooked = 0;
        for (Method m : InputMethodService.class.getDeclaredMethods()) {
            String n = m.getName();
            if (!"switchToNextInputMethod".equals(n)
                    && !"switchToPreviousInputMethod".equals(n)
                    && !"switchInputMethod".equals(n)) {
                continue;
            }
            try {
                module.hook(m, chain -> {
                    if (chain.getThisObject() instanceof InputMethodService ims) {
                        commitRawOnGlobeSwitch(ims);
                    }
                    return chain.proceed();
                });
                hooked++;
            } catch (Throwable failure) {
                module.error("globe switch hook unavailable: " + n, failure);
            }
        }
        if (hooked > 0) module.info("pinyin globe switch hooks ready: " + hooked);
    }

    /** 仅识别真正触发地球键切换语言或切换系统输入法的事件（不含 -10022 输入法列表弹窗）。 */
    private static boolean isLanguageSwitch(int code) {
        return code == KeyEvent.KEYCODE_LANGUAGE_SWITCH || PinyinGlobeRewrite.isLanguageSwitch(code);
    }

    // ---------------------------------------------------------------- pinyin + digit raw letters

    /**
     * Chinese Pinyin: a digit key pressed mid-composition commits the raw letters + digits
     * ("x256") instead of Gboard's first-candidate + digits ("汉256"). The rewrite fires only
     * on a commit that immediately follows a digit key press (see {@link #noteDigitTrigger}),
     * so candidate taps, space/Enter confirmations and English input are never touched.
     * Logs carry lengths and states only, never typed text.
     */
    private void hookPinyinDigitRaw(ClassLoader loader) throws Exception {
        Class<?> funnel = null;
        for (String name : new String[] {
                "android.inputmethodservice.RemoteInputConnection",
                "com.android.internal.view.IInputContext$Stub$Proxy" }) {
            try {
                funnel = Class.forName(name, false, loader);
                break;
            } catch (Throwable ignored) { }
        }
        if (funnel == null) throw new IllegalStateException("commit funnel not found");
        int hooked = 0;
        for (Method m : funnel.getDeclaredMethods()) {
            String n = m.getName();
            Class<?>[] p = m.getParameterTypes();
            if ("commitText".equals(n) && p.length == 2
                    && CharSequence.class.isAssignableFrom(p[0]) && p[1] == int.class) {
                m.setAccessible(true);
                funnelCommitText = m;
            }
            if (("commitText".equals(n) || "setComposingText".equals(n))
                    && p.length >= 1 && CharSequence.class.isAssignableFrom(p[0])) {
                boolean composing = "setComposingText".equals(n);
                module.hook(m, chain -> {
                    if (Boolean.TRUE.equals(selfRewriting.get())) {
                        return chain.proceed();
                    }
                    if (chain.getArg(0) instanceof CharSequence text) {
                        Object self = chain.getThisObject();
                        if (!composing && PinyinGlobeRewrite.shouldSuppressTrailingCjk(
                                text.toString(), globeCommittedAt, android.os.SystemClock.uptimeMillis())) {
                            globeCommittedAt = 0L;
                            module.info("pinyin globe dedup cjk: " + text.length());
                            return Boolean.TRUE;
                        }
                        Composing st = composingState(self);
                        String raw = st.raw != null ? st.raw : currentTypedLetters();
                        boolean digitHit = !pinyinRawDisabled && on(Prefs.PINYIN_DIGIT_RAW, true) && digitTriggerFresh();
                        boolean globeHit = !pinyinRawDisabled && on(Prefs.PINYIN_GLOBE_RAW, true) && globeTriggerFresh();
                        if (raw != null && (digitHit || globeHit)) {
                            String rewritten = PinyinDigitRewrite.rewrite(text.toString(), raw);
                            if (rewritten != null) {
                                Object[] args = chain.getArgs().toArray();
                                args[0] = rewritten;
                                st.raw = null;
                                st.cjkComposing = false;
                                clearTypedLetters();
                                clearGlobeComposingState();
                                consumeTriggers();
                                module.info("pinyin " + (globeHit ? "globe" : "digit") + " rewrite: "
                                        + raw.length() + " raw + "
                                        + (rewritten.length() - raw.length()) + " digits");
                                return chain.proceed(args);
                            }
                        }
                        if (composing) {
                            String s = text.toString();
                            String pinyin = pinyinRawOf(s);
                            if (pinyin != null) {
                                if (!pinyin.equals(st.raw)) {
                                    // 新一轮组字开始时清掉陈旧触发器。
                                    st.raw = pinyin;
                                    consumeTriggers();
                                }
                                st.cjkComposing = false;
                            } else {
                                st.raw = null;
                                st.cjkComposing = !s.isEmpty() && PinyinDigitRewrite.isCjkIdeographs(s);
                            }
                            if (s.isEmpty()) {
                                clearGlobeComposingState();
                                clearTypedLetters();
                            } else if (PinyinDigitRewrite.isCjkIdeographs(s)) {
                                globeCjkComposing = true;
                                globePinyinSepComposing = false;
                                globeNonPinyinComposing = false;
                                globeComposingRaw = null;
                            } else if (PinyinGlobeRewrite.isPinyinWithSeparator(s)) {
                                String stripped = PinyinGlobeRewrite.stripPinyinSeparators(s);
                                String typed = currentTypedLetters();
                                if (stripped != null && typed != null && stripped.equalsIgnoreCase(typed)) {
                                    globeCjkComposing = false;
                                    globePinyinSepComposing = true;
                                    globeNonPinyinComposing = false;
                                    globeComposingRaw = stripped;
                                } else {
                                    globeCjkComposing = false;
                                    globePinyinSepComposing = false;
                                    globeNonPinyinComposing = true;
                                    globeComposingRaw = null;
                                }
                            } else {
                                globeCjkComposing = false;
                                globePinyinSepComposing = false;
                                globeNonPinyinComposing = true;
                                globeComposingRaw = null;
                            }
                        } else {
                            // 任意提交结束当前组字并清掉触发器。
                            st.raw = null;
                            st.cjkComposing = false;
                            clearTypedLetters();
                            clearGlobeComposingState();
                            consumeTriggers();
                        }
                    }
                    return chain.proceed();
                });
                hooked++;
            } else if ("finishComposingText".equals(n) && p.length == 0) {
                module.hook(m, chain -> {
                    Object self = chain.getThisObject();
                    Composing st = composingState(self);
                    String raw = st.raw != null ? st.raw : currentTypedLetters();
                    Method cm = funnelCommitText;
                    boolean digitHit = !pinyinRawDisabled && on(Prefs.PINYIN_DIGIT_RAW, true) && digitTriggerFresh();
                    boolean globeHit = !pinyinRawDisabled && on(Prefs.PINYIN_GLOBE_RAW, true) && globeTriggerFresh()
                            && PinyinGlobeRewrite.isActivePinyinComposition(
                                    globeCjkComposing, globePinyinSepComposing, globeNonPinyinComposing,
                                    isChineseSubtype(activeIme.get()), raw);
                    if (cm != null && raw != null && ((st.cjkComposing && digitHit) || globeHit)) {
                        st.raw = null;
                        st.cjkComposing = false;
                        clearTypedLetters();
                        clearGlobeComposingState();
                        consumeTriggers();
                        if (globeHit) globeCommittedAt = android.os.SystemClock.uptimeMillis();
                        module.info("pinyin " + (globeHit ? "globe" : "digit")
                                + " finish rewrite: " + raw.length() + " raw");
                        selfRewriting.set(Boolean.TRUE);
                        try {
                            return cm.invoke(self, raw, 1);
                        } finally {
                            selfRewriting.set(Boolean.FALSE);
                        }
                    }
                    clearComposingState(self);
                    clearTypedLetters();
                    clearGlobeComposingState();
                    return chain.proceed();
                });
                hooked++;
            } else if (("deleteSurroundingText".equals(n) && p.length >= 2)
                    || ("setComposingRegion".equals(n) && p.length >= 2)) {
                module.hook(m, chain -> {
                    clearComposingState(chain.getThisObject());
                    clearTypedLetters();
                    clearGlobeComposingState();
                    return chain.proceed();
                });
                hooked++;
            }
        }
        if (hooked == 0) throw new IllegalStateException("commit funnel methods missing");
        hookImeSwitchForGlobe();
        module.info("pinyin digit commit funnel ready: " + funnel.getSimpleName());
    }

    /** Raw pinyin letters of a composing update (separators stripped), or null when not letter-shaped. */
    private static String pinyinRawOf(String s) {
        if (s.isEmpty()) return null;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                sb.append(c);
            } else if (c == '\'' || c == 'ʼ' || c == '’') {
                // Syllable separator: drop it.
            } else {
                return null;
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private boolean digitTriggerFresh() {
        long at = digitTriggerAt;
        return at != 0L && android.os.SystemClock.uptimeMillis() - at <= 1000L;
    }

    private boolean globeTriggerFresh() {
        long at = globeTriggerAt;
        return at != 0L && android.os.SystemClock.uptimeMillis() - at <= 1000L;
    }

    private void consumeTriggers() {
        digitTriggerAt = 0L;
        globeTriggerAt = 0L;
    }

    private static final class Composing {
        String raw;
        boolean cjkComposing;
    }

    private final Map<Object, Composing> icComposing = new WeakHashMap<>();

    private Composing composingState(Object self) {
        synchronized (icComposing) {
            Composing st = icComposing.get(self);
            if (st == null) icComposing.put(self, st = new Composing());
            return st;
        }
    }

    private void clearComposingState(Object self) {
        synchronized (icComposing) {
            Composing st = icComposing.get(self);
            if (st != null) {
                st.raw = null;
                st.cjkComposing = false;
            }
        }
    }

    /**
     * The view's own dispatchTouchEvent. If Gboard stops overriding it, getMethod would return
     * ViewGroup's, and hooking that would run for every touch of every view group in Gboard.
     */
    private static Method ownDispatch(Class<?> view) throws NoSuchMethodException {
        Method m = view.getMethod("dispatchTouchEvent", MotionEvent.class);
        if (m.getDeclaringClass().getName().startsWith("android.")) {
            throw new NoSuchMethodException(view.getName() + " no longer overrides dispatchTouchEvent");
        }
        return m;
    }

    private static boolean isEvent(Class<?> type) {
        boolean softKey = false, key = false;
        for (Field f : type.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (f.getType().getName().equals(SOFT_KEY_DEF)) softKey = true;
            if (f.getType() == KeyEvent.class) key = true;
        }
        return softKey && key;
    }

    private Object remap(Object event) {
        EventShape s = shape;
        if (s == null || event == null || event.getClass() != s.type) return event;
        try {
            Object data = s.entries.get(event);
            if (data == null || Array.getLength(data) != 1) return event;
            Object entry = Array.get(data, 0);
            if (entry == null || s.hardware.get(event) != null || s.metadata.get(event) == null
                    || s.payload.get(entry) != null) return event;
            Object kind = s.action.get(event);
            if (!(kind instanceof Enum<?> action)) return event;
            int code = s.code.getInt(entry);
            String a = action.name();
            if (code == SHIFT_DOWN && "DOWN".equals(a)) shiftHeld = true;
            if (code == SHIFT_UP && "UP".equals(a)) shiftHeld = false;
            // PRESS deletes once; holding Delete repeats with a long-press / repeat action.
            boolean deletes = "PRESS".equals(a) || a.contains("REPEAT") || a.contains("LONG");
            if (!shiftHeld || code != KeyEvent.KEYCODE_DEL || !deletes) return event;
            Object replacement = s.entry.newInstance(KeyEvent.KEYCODE_FORWARD_DEL, s.intention.get(entry), null,
                    s.flags.getInt(entry));
            Object copy = s.copy.invoke(null, event);
            Object array = Array.newInstance(s.entryType, 1);
            Array.set(array, 0, replacement);
            s.entries.set(copy, array);
            return copy;
        } catch (Throwable failure) {
            shape = null;
            module.error("shift delete disabled", failure);
            return event;
        }
    }

    /** Gboard's key event, resolved by field and constructor shape (same rules as Gboard-patches). */
    private static final class EventShape {
        final Class<?> type, entryType;
        final Field action, entries, metadata, hardware, code, intention, payload, flags;
        final Constructor<?> entry;
        final Method copy;

        EventShape(Class<?> event) throws Exception {
            type = event;
            action = unique(event, f -> f.getType().isEnum() && names(f.getType()).containsAll(Set.of("DOWN", "UP", "PRESS")));
            entries = unique(event, f -> f.getType().isArray() && ctor(f.getType().getComponentType()) != null);
            entryType = entries.getType().getComponentType();
            entry = ctor(entryType);
            Class<?> intentionType = entry.getParameterTypes()[1];
            metadata = unique(event, f -> f.getType().getName().equals(SOFT_KEY_DEF));
            hardware = unique(event, f -> f.getType() == KeyEvent.class);
            intention = unique(entryType, f -> f.getType() == intentionType);
            payload = unique(entryType, f -> f.getType() == Object.class);
            Object[] enumConstants = intentionType.getEnumConstants();
            Object probeIntention = (enumConstants != null && enumConstants.length > 0) ? enumConstants[0] : null;
            Object probe = entry.newInstance(0x5a17, probeIntention, null, 0x2b3c);
            code = unique(entryType, f -> f.getType() == int.class && f.getInt(probe) == 0x5a17);
            flags = unique(entryType, f -> f.getType() == int.class && f.getInt(probe) == 0x2b3c);
            Method found = null;
            for (Method m : event.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) && m.getReturnType() == event
                        && m.getParameterCount() == 1 && m.getParameterTypes()[0] == event) {
                    if (found != null) throw new IllegalStateException("event copy is ambiguous");
                    found = m;
                }
            }
            if (found == null) throw new IllegalStateException("event copy missing");
            found.setAccessible(true);
            copy = found;
        }

        private static Set<String> names(Class<?> enumType) {
            Set<String> out = new HashSet<>();
            for (Object c : enumType.getEnumConstants()) out.add(((Enum<?>) c).name());
            return out;
        }

        private static Constructor<?> ctor(Class<?> type) {
            Constructor<?> found = null;
            for (Constructor<?> c : type.getDeclaredConstructors()) {
                Class<?>[] p = c.getParameterTypes();
                if (p.length == 4 && p[0] == int.class && p[1].isEnum() && p[2] == Object.class && p[3] == int.class) {
                    if (found != null) return null;
                    found = c;
                }
            }
            if (found != null) found.setAccessible(true);
            return found;
        }

        private interface Shape {
            boolean matches(Field f) throws Exception;
        }

        private static Field unique(Class<?> owner, Shape shape) throws Exception {
            Field found = null;
            for (Field f : owner.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                if (!shape.matches(f)) continue;
                if (found != null) throw new NoSuchFieldException("ambiguous field in " + owner.getName());
                found = f;
            }
            if (found == null) throw new NoSuchFieldException("field missing in " + owner.getName());
            return found;
        }
    }
}

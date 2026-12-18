// Same two looks as XApps: HyperOS style from compose-miuix-ui/miuix (Apache-2.0) and the Material
// style following tiann/KernelSU conventions (GPL-3.0).
@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package io.github.leekin2.xgboard

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsControllerCompat
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.window.WindowListPopup
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import androidx.compose.material3.Icon as MIcon
import androidx.compose.material3.Scaffold as MScaffold
import androidx.compose.material3.Switch as MSwitch
import androidx.compose.material3.Text as MText
import androidx.compose.material3.TextButton as MTextButton
import top.yukonga.miuix.kmp.basic.Icon as XIcon
import top.yukonga.miuix.kmp.basic.Text as XText

/** One switch: [group] is the remote preferences group its hook reads; [requires] folds it under that switch. */
private data class Toggle(
    val group: String, val key: String, val default: Boolean,
    val title: Int, val summary: Int, val icon: ImageVector,
    val requires: String? = null,
    val note: Int? = null,
)

private const val CLIP = ClipFixEngine.GROUP
private const val XG = Prefs.GROUP

private val KEYBOARD = listOf(
    Toggle(XG, Prefs.KASHI_BAR, true, R.string.t_kashi_bar, R.string.s_kashi_bar, Icons.Rounded.Keyboard),
    Toggle(CLIP, "ime_fullscreen_unlock", true, R.string.t_fullscreen, R.string.s_fullscreen, Icons.Rounded.Keyboard),
    Toggle(CLIP, "ime_sink_layout", false, R.string.t_sink, R.string.s_sink, Icons.Rounded.KeyboardDoubleArrowDown,
        requires = "ime_fullscreen_unlock"),
    Toggle(XG, Prefs.COMPACT_BAR, true, R.string.t_compact, R.string.s_compact, Icons.Rounded.VerticalAlignBottom),
    Toggle(XG, Prefs.REMOVE_BOTTOM_CUTOUT, true, R.string.t_remove_bottom_cutout, R.string.s_remove_bottom_cutout, Icons.Rounded.Fullscreen),
)

private val GLASS = listOf(
    Toggle(XG, Prefs.GLASS, true, R.string.t_glass, R.string.s_glass, Icons.Rounded.BlurOn),
    Toggle(XG, Prefs.BAR_GLASS, true, R.string.t_bar_glass, R.string.s_bar_glass, Icons.Rounded.VerticalAlignBottom,
        requires = Prefs.GLASS),
    Toggle(XG, Prefs.GLASS_THEME, true, R.string.t_glass_theme, R.string.s_glass_theme, Icons.Rounded.Style),
)

private val CLIPBOARD = listOf(
    Toggle(CLIP, "clipboard_unlimit_count", false, R.string.t_unlimit_count, R.string.s_unlimit_count, Icons.Rounded.ContentPaste),
    Toggle(CLIP, "clipboard_unlimit_time", false, R.string.t_unlimit_time, R.string.s_unlimit_time, Icons.Rounded.Timer),
    Toggle(CLIP, "clipboard_panel_color", false, R.string.t_panel_color, R.string.s_panel_color, Icons.Rounded.Palette),
    Toggle(CLIP, "clipboard_panel_advanced_material", false, R.string.t_soft_glass, R.string.s_soft_glass, Icons.Rounded.Layers,
        requires = "clipboard_panel_color"),
    Toggle(CLIP, "clipboard_pin_entry", false, R.string.t_pin, R.string.s_pin, Icons.Rounded.PushPin),
    Toggle(CLIP, "clipboard_group_filter", false, R.string.t_groups, R.string.s_groups, Icons.Rounded.Folder),
    Toggle(CLIP, "clipboard_group_remember", false, R.string.t_group_remember, R.string.s_group_remember, Icons.Rounded.History,
        requires = "clipboard_group_filter"),
)

private val EXTRAS = listOf(
    Toggle(XG, Prefs.GRAMMAR, false, R.string.t_grammar, R.string.s_grammar, Icons.Rounded.Spellcheck),
    Toggle(XG, Prefs.INLINE, false, R.string.t_inline, R.string.s_inline, Icons.Rounded.AutoAwesome),
    Toggle(XG, Prefs.KEY_SHAPE, false, R.string.t_key_shape, R.string.s_key_shape, Icons.Rounded.RoundedCorner),
    Toggle(XG, Prefs.TRACKPAD, false, R.string.t_trackpad, R.string.s_trackpad, Icons.Rounded.PanTool),
    Toggle(XG, Prefs.HAPTICS, false, R.string.t_haptics, R.string.s_haptics, Icons.Rounded.Vibration),
    Toggle(XG, Prefs.CLOSE_SUGGESTIONS, false, R.string.t_close_suggestions, R.string.s_close_suggestions, Icons.Rounded.Close),
    Toggle(XG, Prefs.BT_MIC, false, R.string.t_bt_mic, R.string.s_bt_mic, Icons.Rounded.BluetoothAudio),
    Toggle(XG, Prefs.FOLDABLE_SPLIT, false, R.string.t_foldable_split, R.string.s_foldable_split, Icons.Rounded.DevicesFold),
    Toggle(XG, Prefs.AI_WRITING, true, R.string.t_ai_writing, R.string.s_ai_writing, Icons.Rounded.AutoAwesome),
    Toggle(XG, Prefs.ADV_VOICE, true, R.string.t_adv_voice, R.string.s_adv_voice, Icons.Rounded.Mic),
    Toggle(XG, Prefs.RAMBLER, true, R.string.t_rambler, R.string.s_rambler, Icons.Rounded.GraphicEq),
    Toggle(XG, Prefs.RAMBLER_VERBATIM, false, R.string.t_rambler_verbatim, R.string.s_rambler_verbatim, Icons.Rounded.RecordVoiceOver,
        requires = Prefs.RAMBLER),
    Toggle(XG, Prefs.EMOJI_KITCHEN, true, R.string.t_emoji_kitchen, R.string.s_emoji_kitchen, Icons.Rounded.EmojiEmotions),
    Toggle(XG, Prefs.EMOJI_EXTRAS, false, R.string.t_emoji_extras, R.string.s_emoji_extras, Icons.Rounded.AddReaction),
    Toggle(XG, Prefs.TRANSLATE_UNLIMIT, false, R.string.t_translate_unlimit, R.string.s_translate_unlimit, Icons.Rounded.Translate),
    Toggle(XG, Prefs.PIXEL_EXTRAS, false, R.string.t_pixel_extras, R.string.s_pixel_extras, Icons.Rounded.Tune),
    Toggle(XG, Prefs.PINYIN_DIGIT_RAW, true, R.string.t_pinyin_digit, R.string.s_pinyin_digit, Icons.Rounded.Dialpad),
    Toggle(XG, Prefs.PINYIN_GLOBE_RAW, true, R.string.t_pinyin_globe, R.string.s_pinyin_globe, Icons.Rounded.Language),
    // 暂时搁置本地 LLM 语音润色，改由 xgboard-doubao 接管语音输入
    // Toggle(XG, Prefs.VOICE_POLISH, true, R.string.t_voice_polish, R.string.s_voice_polish, Icons.Rounded.AutoFixHigh,
    //     note = R.string.n_voice_polish),
)

private val GESTURES = listOf(
    Toggle(XG, Prefs.SWIPE_DISMISS, false, R.string.t_swipe_dismiss, R.string.s_swipe_dismiss, Icons.Rounded.SwipeDown),
    Toggle(XG, Prefs.SHIFT_DELETE, false, R.string.t_shift_delete, R.string.s_shift_delete, Icons.AutoMirrored.Rounded.Backspace),
)

private val CLIPBOARD_LIMITS = listOf(20, 30, 50, 100, 200, 0)

/** The app's languages, as in XApps; the first launch picks the system language, else English. */
private enum class AppLanguage(val code: String, val label: String) {
    TR("tr", "Türkçe"), EN("en", "English"), RU("ru", "Русский"), ES("es", "Español"), ZH("zh", "简体中文");

    companion object {
        fun of(code: String?) = entries.firstOrNull { it.code == code }
        fun forSystem() = of(java.util.Locale.getDefault().language) ?: EN
    }
}


/** A titled card on the home tab. */
private data class Group(val title: Int, val items: List<Toggle>)

private val GROUPS = listOf(
    Group(R.string.g_keyboard, KEYBOARD),
    Group(R.string.g_glass, GLASS),
    Group(R.string.g_clipboard, CLIPBOARD),
    Group(R.string.g_hidden, EXTRAS),
    Group(R.string.g_gestures, GESTURES),
)

private val ALL = KEYBOARD + GLASS + CLIPBOARD + EXTRAS + GESTURES

/** Clipboard-engine switches the advanced keyboard bar already covers; hidden while it is on. */
private val COVERED_BY_BAR = setOf("ime_fullscreen_unlock", "clipboard_unlimit_count", "clipboard_unlimit_time",
    "clipboard_panel_color", "clipboard_pin_entry")

/** Same switches as XApps' Settings tab: HyperOS style, theme (system/light/dark), wallpaper colours, frosted bars. */
private data class Look(val hyper: Boolean = true, val theme: Int = 0, val monet: Boolean = true, val blur: Boolean = true)

private data class WritingToolsDeps(val hasAiCore: Boolean, val hasGboardBeta: Boolean) {
    val ready get() = hasAiCore && hasGboardBeta
}

/**
 * The LSPosed service for the whole process. XposedServiceHelper hands its binder to the first
 * listener only, so registering again from a recreated activity would never hear back.
 */
private object ModuleService {
    @Volatile var current: XposedService? = null
        private set
    val io = Executors.newSingleThreadExecutor()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(XposedService?) -> Unit>()
    private var registered = false

    @Synchronized
    fun observe(listener: (XposedService?) -> Unit): () -> Unit {
        var notified = false
        val wrapped: (XposedService?) -> Unit = { value ->
            notified = true
            listener(value)
        }
        listeners += wrapped
        if (!registered) {
            registered = true
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(value: XposedService) {
                    current = value
                    listeners.forEach { it(value) }
                }
                override fun onServiceDied(value: XposedService) {
                    if (current === value) {
                        current = null
                        listeners.forEach { it(null) }
                    }
                }
            })
        }
        if (!notified) current?.let(wrapped)
        return { listeners -= wrapped }
    }
}

class MainActivity : ComponentActivity() {
    private var stopObserving: (() -> Unit)? = null
    private var service by mutableStateOf<XposedService?>(null)
    private var prefsReady by mutableStateOf(false)
    private var prefsLoaded by mutableStateOf(false)
    private var apiVersion by mutableIntStateOf(0)
    private var confirmReboot by mutableStateOf(false)
    private var look by mutableStateOf(Look())
    private var wtDeps by mutableStateOf(WritingToolsDeps(true, true))
    private var wtDismissed by mutableStateOf(false)
    private val values = mutableStateMapOf<String, Any>()
    private val writeSeq = ConcurrentHashMap<String, Long>()
    private val seqGen = AtomicLong(0L)
    private var language by mutableStateOf(AppLanguage.EN)
    private var res by mutableStateOf<Resources?>(null)
    private val ui by lazy { getSharedPreferences("xgboard_ui", Context.MODE_PRIVATE) }
    private val polishExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "xgboard-polish-test").apply { isDaemon = true }
    }
    private var vpUpstream by mutableStateOf(VoicePolishConfig.Upstream.TAIYI_LOCAL)
    private var vpOpenAiUrl by mutableStateOf(OpenAiVoiceRewriter.DEFAULT_BASE_URL)
    private var vpOpenAiKey by mutableStateOf("")
    private var vpOpenAiModel by mutableStateOf(OpenAiVoiceRewriter.DEFAULT_MODEL)
    private var showVpOpenAiDialog by mutableStateOf(false)
    private var showVpTestDialog by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        look = Look(ui.getBoolean("hyper_style", true), ui.getInt("look_theme", 0),
            ui.getBoolean("look_monet", true), ui.getBoolean("look_blur", true))
        wtDismissed = ui.getBoolean("wt_warning_dismissed", false)
        useLanguage(AppLanguage.of(ui.getString("language", null)) ?: AppLanguage.forSystem())
        wtDeps = checkWritingToolsDeps(this)
        // loadVoicePolishConfig()
        stopObserving = ModuleService.observe { value -> onServiceChanged(value) }
        setContent {
            var tab by rememberSaveable { mutableIntStateOf(0) }
            Theme(look) {
                if (look.hyper) MiuixScreen(tab) { tab = it } else MaterialScreen(tab) { tab = it }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        wtDeps = checkWritingToolsDeps(this)
        // 暂时搁置本地 LLM 语音润色配置加载与握手广播
        // loadVoicePolishConfig()
        // try {
        //     sendBroadcast(Intent(VoicePolishHook.ACTION_VISIBILITY_PING).setPackage(XGboardModule.GBOARD))
        // } catch (_: Throwable) { }
    }

    override fun onDestroy() {
        stopObserving?.invoke()
        polishExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun loadVoicePolishConfig() {
        vpUpstream = VoicePolishConfig.getUpstream(this)
        val cfg = VoicePolishConfig.getOpenAiSettings(this)
        vpOpenAiUrl = cfg.baseUrl.ifEmpty { OpenAiVoiceRewriter.DEFAULT_BASE_URL }
        vpOpenAiKey = cfg.apiKey
        vpOpenAiModel = cfg.model.ifEmpty { OpenAiVoiceRewriter.DEFAULT_MODEL }
        syncVoicePolishConfigToRemote(service)
    }

    private fun chooseVpUpstream(u: VoicePolishConfig.Upstream) {
        vpUpstream = u
        VoicePolishConfig.setUpstream(this, u)
        syncVoicePolishConfigToRemote(service)
    }

    /** 将上游配置同步到 LSPosed API 100 RemotePreferences，避免伴侣进程未运行时 Gboard 遇 provider_invisible。 */
    private fun syncVoicePolishConfigToRemote(svc: XposedService?) {
        if (svc == null) return
        val upId = VoicePolishConfig.getUpstream(this).id
        val cfg = VoicePolishConfig.getOpenAiSettings(this)
        ModuleService.io.execute {
            runCatching {
                svc.getRemotePreferences(XG).edit()
                    .putString(Prefs.VP_UPSTREAM, upId)
                    .putString(Prefs.VP_OPENAI_URL, cfg.baseUrl)
                    .putString(Prefs.VP_OPENAI_KEY, cfg.apiKey)
                    .putString(Prefs.VP_OPENAI_MODEL, cfg.model)
                    .apply()
            }
        }
    }

    private fun vpUpstreamLabel(u: VoicePolishConfig.Upstream): String = when (u) {
        VoicePolishConfig.Upstream.TAIYI_LOCAL -> s(R.string.vp_upstream_taiyi)
        VoicePolishConfig.Upstream.OPENAI_COMPAT -> s(R.string.vp_upstream_openai)
    }

    private fun vpActiveUpstreamShort(): String = when (vpUpstream) {
        VoicePolishConfig.Upstream.TAIYI_LOCAL -> s(R.string.vp_upstream_taiyi)
        VoicePolishConfig.Upstream.OPENAI_COMPAT -> {
            val m = vpOpenAiModel.ifBlank { OpenAiVoiceRewriter.DEFAULT_MODEL }
            "${s(R.string.vp_upstream_openai)} · $m"
        }
    }

    private fun vpOpenAiSummary(): String {
        val url = vpOpenAiUrl.trim()
        val mdl = vpOpenAiModel.trim()
        if (url.isEmpty() || mdl.isEmpty()) return s(R.string.vp_openai_config_summary_empty)
        val host = runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("").ifEmpty { url }
        return "$host · $mdl"
    }

    private fun applyLook(value: Look) {
        look = value
        ui.edit().putBoolean("hyper_style", value.hyper).putInt("look_theme", value.theme)
            .putBoolean("look_monet", value.monet).putBoolean("look_blur", value.blur).apply()
    }

    /** Same as XApps: the chosen language's resources, independent of the system locale. */
    private fun useLanguage(value: AppLanguage) {
        language = value
        res = createConfigurationContext(Configuration(resources.configuration).apply {
            setLocale(Locale.forLanguageTag(value.code)) }).resources
    }

    private fun chooseLanguage(value: AppLanguage) {
        ui.edit().putString("language", value.code).apply()
        useLanguage(value)
    }

    private fun s(id: Int, vararg args: Any): String = (res ?: resources).getString(id, *args)

    private fun onServiceChanged(value: XposedService?) {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            service = value
            if (value == null) {
                prefsReady = false
                prefsLoaded = false
                apiVersion = 0
            }
        }
        if (value != null) load(value)
    }

    private fun readIntCompat(p: SharedPreferences, key: String, default: Int): Int {
        runCatching { return p.getInt(key, default) }
        return runCatching { p.getString(key, null)?.trim()?.toIntOrNull() }.getOrNull() ?: default
    }

    private fun load(value: XposedService) {
        ModuleService.io.execute {
            val xg = runCatching { value.getRemotePreferences(XG) }.getOrNull()
            if (xg == null) {
                runOnUiThread {
                    if (!isDestroyed && service === value) {
                        prefsReady = false
                        prefsLoaded = true
                        apiVersion = 0
                    }
                }
                return@execute
            }
            val api = runCatching { value.apiVersion }.getOrDefault(0)
            val loaded = HashMap<String, Any>(ALL.size + 6)
            val groups = HashMap<String, SharedPreferences?>()
            groups[XG] = xg
            for (t in ALL) {
                val p = groups.getOrPut(t.group) { runCatching { value.getRemotePreferences(t.group) }.getOrNull() }
                loaded[id(t.group, t.key)] = if (p == null) t.default
                    else runCatching { p.getBoolean(t.key, t.default) }.getOrDefault(t.default)
            }
            loaded[id(XG, Prefs.GLASS_OPACITY)] = readIntCompat(xg, Prefs.GLASS_OPACITY, 40)
            loaded[id(XG, Prefs.GLASS_BLUR)] = readIntCompat(xg, Prefs.GLASS_BLUR, 20)
            loaded[id(XG, Prefs.BOTTOM_PADDING)] = readIntCompat(xg, Prefs.BOTTOM_PADDING, 0)
            loaded[id(XG, Prefs.CLIPBOARD_LIMIT)] = readIntCompat(xg, Prefs.CLIPBOARD_LIMIT, Prefs.DEFAULT_CLIPBOARD_LIMIT)
            loaded[id(XG, Prefs.THEME_REQUEST)] = readIntCompat(xg, Prefs.THEME_REQUEST, 0)
            syncVoicePolishConfigToRemote(value)
            runOnUiThread {
                if (isDestroyed || service !== value) return@runOnUiThread
                values.putAll(loaded)
                apiVersion = api
                prefsReady = true
                prefsLoaded = true
            }
        }
    }

    private fun id(group: String, key: String) = "$group/$key"
    private fun bool(t: Toggle) = values[id(t.group, t.key)] as? Boolean ?: t.default
    private fun summary(t: Toggle): String = t.note?.let { s(t.summary) + "\n\n" + s(it) } ?: s(t.summary)
    private fun children(t: Toggle) = ALL.filter { it.requires == t.key }
    private fun barOn() = bool(KEYBOARD.first { it.key == Prefs.KASHI_BAR })
    private fun aiWritingOn() = bool(EXTRAS.first { it.key == Prefs.AI_WRITING })
    private fun showWtWarning() = connected && prefsLoaded && aiWritingOn() && !wtDeps.ready && !wtDismissed
    private fun dismissWtWarning() {
        wtDismissed = true
        ui.edit().putBoolean("wt_warning_dismissed", true).apply()
    }
    private fun hiddenByBar(t: Toggle) = barOn() && (t.key in COVERED_BY_BAR || t.requires in COVERED_BY_BAR)

    private fun checkWritingToolsDeps(context: Context): WritingToolsDeps {
        val pm = context.packageManager
        val hasAiCore = runCatching {
            pm.getPackageInfo("com.google.android.aicore", 0).applicationInfo?.enabled == true
        }.getOrDefault(false)
        val hasGboardBeta = runCatching {
            val info = pm.getPackageInfo("com.google.android.inputmethod.latin", 0)
            info.applicationInfo?.enabled == true &&
                info.versionName?.lowercase(Locale.ROOT)?.contains("beta") == true
        }.getOrDefault(false)
        return WritingToolsDeps(hasAiCore, hasGboardBeta)
    }

    private fun openUrl(url: String) {
        val ok = runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (!ok) toast(s(R.string.open_link_failed))
    }

    private fun openPlayStore(pkg: String) {
        val play = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg"))
            .setPackage("com.android.vending")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { startActivity(play) }.isFailure) {
            openUrl("https://play.google.com/store/apps/details?id=$pkg")
        }
    }

    private fun wtWarningBody(): String = when {
        !wtDeps.hasGboardBeta && !wtDeps.hasAiCore -> s(R.string.wt_req_both)
        !wtDeps.hasGboardBeta -> s(R.string.wt_req_gboard_beta)
        else -> s(R.string.wt_req_aicore)
    }
    private fun opacity() = values[id(XG, Prefs.GLASS_OPACITY)] as? Int ?: 40
    private fun blurRadius() = values[id(XG, Prefs.GLASS_BLUR)] as? Int ?: 20
    private fun bottomPadding() = values[id(XG, Prefs.BOTTOM_PADDING)] as? Int ?: 0
    private fun clipboardLimit() = values[id(XG, Prefs.CLIPBOARD_LIMIT)] as? Int ?: Prefs.DEFAULT_CLIPBOARD_LIMIT
    private fun clipboardLimitLabel(v: Int) = if (v <= 0) s(R.string.clipboard_limit_unlimited) else v.toString()

    private fun nextSeq(fullKey: String): Long = seqGen.incrementAndGet().also { writeSeq[fullKey] = it }

    /** Asks Gboard to select the glass theme again (light or dark, as the system), then restarts it. */
    private fun applyTheme() {
        val svc = service
        if (svc == null || !prefsReady) return toast(s(R.string.no_lsposed))
        val fullKey = id(XG, Prefs.THEME_REQUEST)
        val prev = values[fullKey] as? Int ?: 0
        val next = prev + 1
        val seq = nextSeq(fullKey)
        values[fullKey] = next
        val reloadedMsg = s(R.string.reloaded)
        val notRunningMsg = s(R.string.not_running)
        val rootMsg = s(R.string.root_needed)
        ModuleService.io.execute {
            val ok = runCatching {
                svc.getRemotePreferences(XG).edit().putInt(Prefs.THEME_REQUEST, next).commit()
            }.getOrDefault(false)
            if (ok) {
                su("killall com.miui.phrase com.milink.service; killall com.google.android.inputmethod.latin",
                    reloadedMsg, notRunningMsg, rootMsg)
            } else {
                runOnUiThread {
                    if (!isDestroyed && writeSeq[fullKey] == seq) values[fullKey] = prev
                    toast(s(R.string.no_lsposed))
                }
            }
        }
    }

    private fun parentOn(t: Toggle): Boolean =
        t.requires == null || ALL.firstOrNull { it.key == t.requires }?.let(::bool) == true

    private fun set(t: Toggle, on: Boolean) {
        val svc = service
        if (svc == null || !prefsReady) return toast(s(R.string.no_lsposed))
        val fullKey = id(t.group, t.key)
        val prev = bool(t)
        val seq = nextSeq(fullKey)
        values[fullKey] = on
        if (t.key == Prefs.AI_WRITING && on && wtDismissed) {
            wtDismissed = false
            ui.edit().putBoolean("wt_warning_dismissed", false).apply()
        }
        ModuleService.io.execute {
            val ok = runCatching {
                svc.getRemotePreferences(t.group).edit().putBoolean(t.key, on).commit()
            }.getOrDefault(false)
            if (!ok) {
                runOnUiThread {
                    if (!isDestroyed && writeSeq[fullKey] == seq) values[fullKey] = prev
                    toast(s(R.string.no_lsposed))
                }
            }
        }
    }

    private fun setInt(key: String, v: Int, asString: Boolean, onFailed: (() -> Unit)? = null) {
        val svc = service
        if (svc == null || !prefsReady) {
            onFailed?.invoke()
            toast(s(R.string.no_lsposed))
            return
        }
        val fullKey = id(XG, key)
        val prev = values[fullKey]
        val seq = nextSeq(fullKey)
        values[fullKey] = v
        ModuleService.io.execute {
            val ok = runCatching {
                val editor = svc.getRemotePreferences(XG).edit()
                if (asString) editor.putString(key, v.toString()) else editor.putInt(key, v)
                editor.commit()
            }.getOrDefault(false)
            if (!ok) {
                runOnUiThread {
                    if (!isDestroyed && writeSeq[fullKey] == seq) {
                        if (prev != null) values[fullKey] = prev else values.remove(fullKey)
                        onFailed?.invoke()
                    }
                    toast(s(R.string.no_lsposed))
                }
            }
        }
    }

    private val suBusy = AtomicBoolean(false)

    private fun toast(text: String) {
        val appCtx = applicationContext
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(appCtx, text, Toast.LENGTH_SHORT).show()
        }
    }

    /** Runs [cmd] as root; [failed] is shown when root works but the command itself fails. */
    private fun su(cmd: String, done: String, failed: String = done, rootMsg: String = s(R.string.root_needed),
                   onNoRoot: (() -> Boolean)? = null) {
        // One root command at a time: a double tap must not start two restarts.
        if (!suBusy.compareAndSet(false, true)) return
        val appCtx = applicationContext
        Thread {
            val result = try {
                runCatching {
                    val process = ProcessBuilder("su", "-c", "echo xg-root; $cmd")
                        .redirectErrorStream(true)
                        .start()
                    var rooted = false
                    val reader = Thread {
                        runCatching {
                            process.inputStream.bufferedReader().useLines { lines ->
                                var first = true
                                for (line in lines) {
                                    if (first) {
                                        rooted = line.trim() == "xg-root"
                                        first = false
                                    }
                                }
                            }
                        }
                    }.apply { isDaemon = true; start() }
                    val finished = process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
                    if (!finished) process.destroyForcibly()
                    reader.join(1000)
                    rooted to (finished && process.exitValue() == 0)
                }.getOrDefault(false to false)
            } finally {
                suBusy.set(false)
            }
            val msg = when {
                !result.first -> if (onNoRoot?.invoke() == true) null else rootMsg
                result.second -> done
                else -> failed
            }
            if (msg != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** Restarts Gboard, the clipboard app and Mi Connect after pending preference commits finish. */
    private fun reload() {
        val reloadedMsg = s(R.string.reloaded)
        val notRunningMsg = s(R.string.not_running)
        val rootMsg = s(R.string.root_needed)
        ModuleService.io.execute {
            su("killall com.miui.phrase com.milink.service; killall com.google.android.inputmethod.latin",
                reloadedMsg, notRunningMsg, rootMsg)
        }
    }

    /** Soft reboot: restarts system_server without killing zygote so LSPosed/Zygisk modules stay active. */
    private fun softReboot() {
        val msg = s(R.string.soft_rebooting)
        val rootMsg = s(R.string.root_needed)
        ModuleService.io.execute {
            su("am restart || killall system_server", msg, msg, rootMsg)
        }
    }

    /** Opens the LSPosed manager through its parasitic launcher, with standalone fallback if unrooted. */
    private fun openLsposed() {
        val appCtx = applicationContext
        val opening = s(R.string.lsposed_opening)
        val failed = s(R.string.lsposed_open_failed)
        val rootMsg = s(R.string.root_needed)
        su("am start -c org.lsposed.manager.LAUNCH_MANAGER -a android.intent.action.MAIN " +
            "-n com.android.shell/.BugreportWarningActivity", opening, failed, rootMsg) {
            val launch = appCtx.packageManager.getLaunchIntentForPackage("org.lsposed.manager")
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return@su false
            runCatching { appCtx.startActivity(launch); true }.getOrDefault(false)
        }
    }

    private val connected get() = service != null && prefsReady
    private fun statusTitle() = if (connected) s(R.string.status_working) else s(R.string.status_inactive)
    private fun statusLine() = if (connected && apiVersion > 0)
        s(R.string.status_version, BuildConfig.VERSION_NAME, apiVersion)
    else s(R.string.status_version_plain, BuildConfig.VERSION_NAME)
    private fun statusHint(): String {
        if (!connected) return s(R.string.status_enable)
        val visible = ALL.filterNot(::hiddenByBar)
        return s(R.string.status_count, visible.count { bool(it) && parentOn(it) }, visible.size)
    }
    private val title get() = "XGboard"
    private val subtitle get() = s(R.string.app_subtitle)

    @Composable
    private fun XClipboardLimitRow() {
        var open by remember { mutableStateOf(false) }
        val current = clipboardLimit()
        Box {
            ArrowPreference(title = s(R.string.clipboard_limit_title), summary = clipboardLimitLabel(current),
                startAction = { XRowIcon(Icons.Rounded.ContentPaste, connected) }, enabled = connected, onClick = { open = true })
            WindowListPopup(show = open, onDismissRequest = { open = false }, alignment = PopupPositionProvider.Align.End) {
                ListPopupColumn {
                    CLIPBOARD_LIMITS.forEachIndexed { index, item ->
                        DropdownImpl(text = clipboardLimitLabel(item), optionSize = CLIPBOARD_LIMITS.size,
                            isSelected = item == current, index = index,
                            onSelectedIndexChange = { open = false; setInt(Prefs.CLIPBOARD_LIMIT, CLIPBOARD_LIMITS[it], false) })
                    }
                }
            }
        }
    }

    @Composable
    private fun MClipboardLimitRow(index: Int, count: Int) {
        var open by remember { mutableStateOf(false) }
        val current = clipboardLimit()
        Box {
            MItem(index, count, Icons.Rounded.ContentPaste, s(R.string.clipboard_limit_title), connected, { open = true },
                trailing = { MIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                supporting = { MText(clipboardLimitLabel(current)) })
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                CLIPBOARD_LIMITS.forEach { item ->
                    DropdownMenuItem(text = { MText(clipboardLimitLabel(item)) },
                        onClick = { open = false; setInt(Prefs.CLIPBOARD_LIMIT, item, false) },
                        trailingIcon = if (item == current) { { MIcon(Icons.Rounded.Check, null) } } else null)
                }
            }
        }
    }

    @Composable
    private fun XLanguageRow() {
        var open by remember { mutableStateOf(false) }
        Box {
            ArrowPreference(title = s(R.string.language), summary = language.label,
                startAction = { XRowIcon(Icons.Rounded.Language) }, onClick = { open = true })
            WindowListPopup(show = open, onDismissRequest = { open = false }, alignment = PopupPositionProvider.Align.End) {
                ListPopupColumn {
                    val all = AppLanguage.entries
                    all.forEachIndexed { index, item ->
                        DropdownImpl(text = item.label, optionSize = all.size, isSelected = item == language, index = index,
                            onSelectedIndexChange = { open = false; chooseLanguage(all[it]) })
                    }
                }
            }
        }
    }

    @Composable
    private fun MLanguageRow(index: Int, count: Int) {
        var open by remember { mutableStateOf(false) }
        Box {
            MRow(index, count, Icons.Rounded.Language, s(R.string.language), language.label) { open = true }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                AppLanguage.entries.forEach { item ->
                    DropdownMenuItem(text = { MText(item.label) }, onClick = { open = false; chooseLanguage(item) },
                        trailingIcon = if (item == language) { { MIcon(Icons.Rounded.Check, null) } } else null)
                }
            }
        }
    }

    private fun themeLabel(): Pair<ImageVector, String> = when (look.theme) {
        1 -> Icons.Rounded.LightMode to s(R.string.theme_light)
        2 -> Icons.Rounded.DarkMode to s(R.string.theme_dark)
        else -> Icons.Rounded.BrightnessAuto to s(R.string.theme_system)
    }

    // ------------------------------------------------------------------ HyperOS style (miuix)

    @Composable
    private fun MiuixScreen(tab: Int, onTab: (Int) -> Unit) {
        val bar = MiuixScrollBehavior()
        val blur = look.blur
        val backdrop = rememberLayerBackdrop()
        val surface = MiuixTheme.colorScheme.surface
        Scaffold(
            topBar = {
                TopAppBar(
                    title = if (tab == 0) title else s(R.string.tab_settings),
                    subtitle = if (tab == 0) subtitle else title,
                    modifier = if (blur) Modifier.textureBlur(backdrop, RectangleShape, 25f,
                        colors = BlurColors(blendColors = listOf(BlendColorEntry(surface.copy(alpha = 0.8f))))) else Modifier,
                    color = if (blur) Color.Transparent else surface,
                    scrollBehavior = bar)
            },
            bottomBar = { XTabs(tab, onTab, if (blur) backdrop else null) }
        ) { padding ->
            key(tab) {
                LazyColumn(
                    Modifier.fillMaxHeight()
                        .then(if (blur) Modifier.layerBackdrop(backdrop).background(surface) else Modifier)
                        .overScrollVertical().nestedScroll(bar.nestedScrollConnection),
                    contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()),
                    overscrollEffect = null
                ) {
                    item {
                        if (tab == 0) {
                            if (showWtWarning()) XWtWarning()
                            XStatus()
                            GROUPS.forEach { g ->
                                XGroup(s(g.title)) {
                                    g.items.filter { it.requires == null && !hiddenByBar(it) }.forEach { XToggleTree(it) }
                                    if (g.items === CLIPBOARD && barOn()) XClipboardLimitRow()
                                    if (g.items === KEYBOARD) XSlider(Icons.Rounded.VerticalAlignTop, s(R.string.padding_title), " dp",
                                        bottomPadding(), 0..48, connected) { v, onFail -> setInt(Prefs.BOTTOM_PADDING, v, false, onFail) }
                                }
                            }
                            XGroup(s(R.string.g_actions)) {
                                ArrowPreference(title = s(R.string.theme_apply_title), summary = s(R.string.theme_apply_summary),
                                    startAction = { XRowIcon(Icons.Rounded.Style) }, onClick = ::applyTheme)
                                ArrowPreference(title = s(R.string.reload_title), summary = s(R.string.reload_summary),
                                    startAction = { XRowIcon(Icons.Rounded.RestartAlt) }, onClick = ::reload)
                                ArrowPreference(title = s(R.string.soft_title),
                                    summary = s(R.string.soft_summary),
                                    startAction = { XRowIcon(Icons.Rounded.PowerSettingsNew) }, onClick = { confirmReboot = true })
                            }
                        } else {
                            Spacer(Modifier.height(6.dp))
                            XGroup(s(R.string.g_look)) {
                                XLanguageRow()
                                val (icon, label) = themeLabel()
                                ArrowPreference(title = s(R.string.theme), summary = label, startAction = { XRowIcon(icon) },
                                    onClick = { applyLook(look.copy(theme = (look.theme + 1) % 3)) })
                                XToggle(Icons.Rounded.Palette, s(R.string.hyper_title), s(R.string.hyper_summary), true, true) {
                                    applyLook(look.copy(hyper = it)) }
                                XToggle(Icons.Rounded.Wallpaper, s(R.string.monet_title), s(R.string.monet_summary), look.monet, true) {
                                    applyLook(look.copy(monet = it)) }
                                XToggle(Icons.Rounded.BlurOn, s(R.string.blur_title), s(R.string.blur_summary), look.blur, true) {
                                    applyLook(look.copy(blur = it)) }
                            }
                            XGroup(s(R.string.g_app)) {
                                ArrowPreference(title = s(R.string.open_lsposed), summary = s(R.string.open_lsposed_summary),
                                    startAction = { XRowIcon(Icons.Rounded.Extension) }, onClick = ::openLsposed)
                                BasicComponent(title = "XGboard ${BuildConfig.VERSION_NAME}",
                                    summary = s(R.string.about_summary),
                                    startAction = { XRowIcon(Icons.Rounded.Info) })
                            }
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                }
            }
        }
        WindowDialog(show = confirmReboot, title = s(R.string.soft_title), onDismissRequest = { confirmReboot = false }) {
            Column {
                XText(s(R.string.soft_message), Modifier.fillMaxWidth(),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                Spacer(Modifier.height(24.dp))
                Row {
                    TextButton(s(R.string.cancel), { confirmReboot = false }, Modifier.weight(1f))
                    Spacer(Modifier.size(16.dp))
                    TextButton(s(R.string.soft_confirm), { confirmReboot = false; softReboot() }, Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
        // XVoicePolishOpenAiDialog()
        // XVoicePolishTestDialog()
    }

    /** Floating Home/Settings bar, as in XApps. */
    @Composable
    private fun XTabs(selected: Int, onSelect: (Int) -> Unit, backdrop: LayerBackdrop?) {
        val colors = MiuixTheme.colorScheme
        val surface = if (backdrop == null) Modifier.background(colors.surfaceContainerHigh)
            else Modifier.textureBlur(backdrop, CircleShape, 25f,
                colors = BlurColors(blendColors = listOf(BlendColorEntry(colors.surfaceContainerHigh.copy(alpha = 0.6f)))))
                .border(1.dp, colors.onSurface.copy(alpha = 0.1f), CircleShape)
        Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp), contentAlignment = Alignment.Center) {
            Row(Modifier.shadow(8.dp, CircleShape).clip(CircleShape).then(surface).padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(Icons.Rounded.Home to s(R.string.tab_home), Icons.Rounded.Settings to s(R.string.tab_settings)).forEachIndexed { index, (icon, label) ->
                    val active = index == selected
                    val tint = if (active) colors.onPrimary else colors.onSurfaceVariantSummary
                    Row(Modifier.clip(CircleShape).background(if (active) colors.primary else Color.Transparent)
                        .clickable { onSelect(index) }.semantics { this.selected = active }
                        .padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        XIcon(icon, null, Modifier.size(22.dp), tint = tint)
                        Spacer(Modifier.width(8.dp))
                        XText(label, color = tint, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }

    /** KernelSU-style status card: green working, red inactive. Opens LSPosed. */
    @Composable
    private fun XWtWarning() {
        val colors = MiuixTheme.colorScheme
        val dark = colors.surface.luminance() < 0.5f
        val (container, content) = if (dark) Color(0xFF4A3500) to Color(0xFFFFE08C) else Color(0xFFFFEFC7) to Color(0xFF5D3F00)
        Card(Modifier.padding(horizontal = 12.dp).padding(top = 12.dp), colors = CardDefaults.defaultColors(container, content)) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    XIcon(Icons.Rounded.WarningAmber, null, Modifier.size(28.dp), tint = content)
                    Spacer(Modifier.width(12.dp))
                    XText(s(R.string.wt_req_title), Modifier.weight(1f), color = content, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Box(Modifier.size(32.dp).clip(CircleShape).clickable(onClick = ::dismissWtWarning),
                        contentAlignment = Alignment.Center) {
                        XIcon(Icons.Rounded.Close, s(R.string.wt_dismiss), Modifier.size(20.dp), tint = content.copy(alpha = 0.8f))
                    }
                }
                XText(wtWarningBody(), color = content.copy(alpha = 0.85f), fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                Spacer(Modifier.height(14.dp))
                if (!wtDeps.hasGboardBeta) {
                    TextButton(s(R.string.wt_download_gboard), { openPlayStore("com.google.android.inputmethod.latin") },
                        Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
                }
                if (!wtDeps.hasGboardBeta && !wtDeps.hasAiCore) Spacer(Modifier.height(8.dp))
                if (!wtDeps.hasAiCore) {
                    TextButton(s(R.string.wt_download_aicore), { openUrl("https://www.apkmirror.com/apk/google-inc/google-ai-services/") },
                        Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }

    @Composable
    private fun XStatus() {
        val colors = MiuixTheme.colorScheme
        val dark = colors.surface.luminance() < 0.5f
        val (container, content) = if (!connected)
            (if (dark) Color(0xFF5C1A1A) else Color(0xFFFFDAD6)) to (if (dark) Color(0xFFFFDAD6) else Color(0xFF6B0F0F))
            else if (dark) Color(0xFF1F4D26) to Color(0xFFB9F0C0) else Color(0xFFC9EFCB) to Color(0xFF14501E)
        Card(Modifier.padding(horizontal = 12.dp).padding(top = 12.dp), colors = CardDefaults.defaultColors(container, content),
            onClick = ::openLsposed, showIndication = true) {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 22.dp), verticalAlignment = Alignment.CenterVertically) {
                XIcon(if (connected) Icons.Rounded.CheckCircle else Icons.Rounded.HighlightOff, null, Modifier.size(36.dp), tint = content)
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f)) {
                    XText(statusTitle(), color = content, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    XText(statusLine(), color = content, fontSize = 14.sp, modifier = Modifier.padding(top = 2.dp))
                    XText(statusHint(), color = content.copy(alpha = 0.75f), fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
                }
            }
        }
    }

    @Composable
    private fun XGroup(title: String, content: @Composable () -> Unit) {
        SmallTitle(title, Modifier.padding(top = 6.dp))
        Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp)) { content() }
    }

    @Composable
    private fun XRowIcon(icon: ImageVector, enabled: Boolean = true) {
        val colors = MiuixTheme.colorScheme
        XIcon(icon, null, Modifier.padding(end = 16.dp).size(24.dp),
            tint = if (enabled) colors.onSurfaceVariantSummary else colors.disabledOnSecondaryVariant)
    }

    @Composable
    private fun XToggle(icon: ImageVector, title: String, summary: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
        SwitchPreference(checked = checked, onCheckedChange = onChange, title = title, summary = summary,
            startAction = { XRowIcon(icon, enabled) }, enabled = enabled, modifier = Modifier.semantics { role = Role.Switch })
    }

    /** A switch; its dependent switches (and the glass sliders / voice polish options) fold under it, as in XApps. */
    @Composable
    private fun XToggleTree(t: Toggle) {
        val kids = children(t)
        val sliders = t.key == Prefs.GLASS
        // val voicePolish = t.key == Prefs.VOICE_POLISH
        if (kids.isEmpty() && !sliders) {
            XToggle(t.icon, s(t.title), summary(t), bool(t), connected) { set(t, it) }
            return
        }
        var open by rememberSaveable(t.key) { mutableStateOf(false) }
        val turn by animateFloatAsState(if (open) 180f else 0f, label = t.key)
        val on = bool(t)
        BasicComponent(
            modifier = Modifier.semantics { stateDescription = if (on) s(R.string.on) else s(R.string.off) },
            title = s(t.title), summary = summary(t),
            startAction = { XRowIcon(t.icon, connected) },
            endActions = {
                XIcon(Icons.Rounded.ExpandMore, s(R.string.options), Modifier.padding(end = 8.dp).rotate(turn),
                    tint = if (connected) MiuixTheme.colorScheme.onSurfaceVariantActions else MiuixTheme.colorScheme.disabledOnSecondaryVariant)
                Switch(on, { set(t, it) }, enabled = connected)
            },
            enabled = connected,
            onClick = { open = !open })
        AnimatedVisibility(open, enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()) {
            Column {
                kids.forEach { k -> XToggle(k.icon, s(k.title), summary(k), bool(k), connected && on) { set(k, it) } }
                if (sliders) {
                    XSlider(Icons.Rounded.Opacity, s(R.string.opacity), "%", opacity(), 0..100, connected && on) { v, onFail ->
                        setInt(Prefs.GLASS_OPACITY, v, false, onFail)
                    }
                    XSlider(Icons.Rounded.Grain, s(R.string.blur_strength), "", blurRadius(), 0..60, connected && on) { v, onFail ->
                        setInt(Prefs.GLASS_BLUR, v, true, onFail)
                    }
                }
                /* 暂时搁置本地 LLM 语音润色设置项
                if (voicePolish) {
                    XVoicePolishUpstreamRow()
                    if (vpUpstream == VoicePolishConfig.Upstream.OPENAI_COMPAT) {
                        ArrowPreference(
                            title = s(R.string.vp_openai_config_title),
                            summary = vpOpenAiSummary(),
                            startAction = { XRowIcon(Icons.Rounded.Key) },
                            onClick = { showVpOpenAiDialog = true })
                    }
                    ArrowPreference(
                        title = s(R.string.vp_test_title),
                        summary = s(R.string.vp_test_summary),
                        startAction = { XRowIcon(Icons.Rounded.Science) },
                        onClick = { showVpTestDialog = true })
                }
                */
            }
        }
    }

    @Composable
    private fun XVoicePolishUpstreamRow() {
        var open by remember { mutableStateOf(false) }
        val options = VoicePolishConfig.Upstream.entries
        Box {
            ArrowPreference(
                title = s(R.string.vp_upstream_title),
                summary = vpUpstreamLabel(vpUpstream),
                startAction = { XRowIcon(Icons.Rounded.Hub) },
                onClick = { open = true })
            WindowListPopup(show = open, onDismissRequest = { open = false }, alignment = PopupPositionProvider.Align.End) {
                ListPopupColumn {
                    options.forEachIndexed { index, item ->
                        DropdownImpl(
                            text = vpUpstreamLabel(item),
                            optionSize = options.size,
                            isSelected = item == vpUpstream,
                            index = index,
                            onSelectedIndexChange = { open = false; chooseVpUpstream(options[it]) })
                    }
                }
            }
        }
    }

    @Composable
    private fun XStyledInput(
        label: String,
        value: String,
        onValueChange: (String) -> Unit,
        singleLine: Boolean = true,
        minLines: Int = 1,
        maxLines: Int = if (singleLine) 1 else 8,
        placeholder: String = "",
        secret: Boolean = false,
        enabled: Boolean = true,
    ) {
        val colors = MiuixTheme.colorScheme
        Column(Modifier.fillMaxWidth()) {
            if (label.isNotEmpty()) {
                XText(label, fontSize = 12.sp, color = colors.onSurfaceVariantSummary,
                    modifier = Modifier.padding(bottom = 4.dp))
            }
            Box(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceContainerHighest)
                    .border(1.dp, colors.outline.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    XText(placeholder, fontSize = 14.sp, color = colors.onSurfaceVariantSummary.copy(alpha = 0.6f))
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    singleLine = singleLine,
                    minLines = minLines,
                    maxLines = maxLines,
                    textStyle = TextStyle(color = colors.onSurface, fontSize = 14.sp, lineHeight = 20.sp),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = if (secret) {
                        KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
                    } else KeyboardOptions.Default,
                    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                    modifier = Modifier.fillMaxWidth())
            }
        }
    }

    @Composable
    private fun XVoicePolishOpenAiDialog() {
        var urlDraft by remember(showVpOpenAiDialog) { mutableStateOf(vpOpenAiUrl) }
        var keyDraft by remember(showVpOpenAiDialog) { mutableStateOf(vpOpenAiKey) }
        var modelDraft by remember(showVpOpenAiDialog) { mutableStateOf(vpOpenAiModel) }
        WindowDialog(
            show = showVpOpenAiDialog,
            title = s(R.string.vp_openai_config_title),
            onDismissRequest = { showVpOpenAiDialog = false }
        ) {
            Column {
                XStyledInput(s(R.string.vp_openai_base_url), urlDraft, { urlDraft = it },
                    placeholder = OpenAiVoiceRewriter.DEFAULT_BASE_URL)
                Spacer(Modifier.height(10.dp))
                XStyledInput(s(R.string.vp_openai_api_key), keyDraft, { keyDraft = it },
                    placeholder = "sk-...", secret = true)
                Spacer(Modifier.height(10.dp))
                XStyledInput(s(R.string.vp_openai_model), modelDraft, { modelDraft = it },
                    placeholder = OpenAiVoiceRewriter.DEFAULT_MODEL)
                Spacer(Modifier.height(20.dp))
                Row {
                    TextButton(s(R.string.cancel), { showVpOpenAiDialog = false }, Modifier.weight(1f))
                    Spacer(Modifier.size(12.dp))
                    TextButton(s(R.string.vp_save), {
                        VoicePolishConfig.saveOpenAiSettings(this@MainActivity, urlDraft, keyDraft, modelDraft)
                        loadVoicePolishConfig()
                        showVpOpenAiDialog = false
                        toast(s(R.string.vp_saved))
                    }, Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }

    @Composable
    private fun XVoicePolishTestDialog() {
        val preset = s(R.string.vp_test_preset)
        val history = remember(showVpTestDialog, preset) { VoicePolishHistory(preset) }
        var text by remember(showVpTestDialog, preset) { mutableStateOf(history.text) }
        var canUndo by remember(showVpTestDialog) { mutableStateOf(false) }
        var canRedo by remember(showVpTestDialog) { mutableStateOf(false) }
        var running by remember(showVpTestDialog) { mutableStateOf(false) }
        var testSeq by remember(showVpTestDialog) { mutableIntStateOf(0) }
        var statusLine by remember(showVpTestDialog, vpUpstream, vpOpenAiModel) {
            mutableStateOf(s(R.string.vp_status_ready, vpActiveUpstreamShort()))
        }
        fun syncHistory() {
            text = history.text
            canUndo = history.canUndo()
            canRedo = history.canRedo()
        }
        WindowDialog(
            show = showVpTestDialog,
            title = s(R.string.vp_test_title),
            onDismissRequest = { if (!running) showVpTestDialog = false }
        ) {
            Column {
                XText(statusLine, fontSize = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                Spacer(Modifier.height(10.dp))
                XStyledInput(
                    label = "",
                    value = text,
                    onValueChange = {
                        history.onUserEdit(it)
                        syncHistory()
                    },
                    singleLine = false,
                    minLines = 5,
                    maxLines = 9,
                    placeholder = s(R.string.vp_test_hint),
                    enabled = !running)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(s(R.string.vp_action_undo), {
                        if (history.undo()) syncHistory()
                    }, Modifier.weight(1f), enabled = canUndo && !running)
                    TextButton(s(R.string.vp_action_redo), {
                        if (history.redo()) syncHistory()
                    }, Modifier.weight(1f), enabled = canRedo && !running)
                    TextButton(s(R.string.vp_action_reset), {
                        history.resetToPreset(preset)
                        syncHistory()
                        statusLine = s(R.string.vp_status_ready, vpActiveUpstreamShort())
                    }, Modifier.weight(1f), enabled = !running && text != preset)
                }
                Spacer(Modifier.height(12.dp))
                Row {
                    TextButton(s(R.string.vp_action_close), { showVpTestDialog = false },
                        Modifier.weight(1f), enabled = !running)
                    Spacer(Modifier.size(12.dp))
                    TextButton(
                        text = if (running) s(R.string.vp_action_polishing) else s(R.string.vp_action_polish),
                        onClick = {
                            val input = text
                            if (running || input.isBlank()) return@TextButton
                            val upstreamLabel = vpActiveUpstreamShort()
                            val mySeq = ++testSeq
                            running = true
                            statusLine = s(R.string.vp_status_running, upstreamLabel)
                            polishExecutor.execute {
                                val r = VoicePolishConfig.dispatchRewrite(
                                    this@MainActivity, input, TaiyiVoiceRewriter.DEFAULT_API)
                                runOnUiThread {
                                    if (isDestroyed || isFinishing || !showVpTestDialog || testSeq != mySeq) return@runOnUiThread
                                    running = false
                                    if (r.isOk) {
                                        history.applyPolish(r.text)
                                        syncHistory()
                                        statusLine = s(R.string.vp_status_ok, r.latencyMs, upstreamLabel)
                                    } else {
                                        val detail = if (r.reason.isNullOrEmpty()) r.status.name else r.reason
                                        statusLine = s(R.string.vp_status_skipped, detail, r.latencyMs)
                                    }
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !running && text.isNotBlank(),
                        colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }
        }
    }

    @Composable
    private fun XSlider(icon: ImageVector, title: String, unit: String, value: Int, range: IntRange, enabled: Boolean,
                        onDone: (Int, () -> Unit) -> Unit) {
        val minF = range.first.toFloat()
        val maxF = range.last.toFloat()
        val span = (maxF - minF).coerceAtLeast(0f)
        val clamped = value.coerceIn(range.first, range.last).toFloat()
        var current by remember { mutableFloatStateOf(clamped) }
        var isDragging by remember { mutableStateOf(false) }
        LaunchedEffect(clamped) {
            if (!isDragging) current = clamped
        }
        val currentOnDone by rememberUpdatedState(onDone)
        val colors = MiuixTheme.colorScheme
        val titleColor = if (enabled) colors.onSurface else colors.disabledOnSurface
        val valueColor = if (enabled) colors.onSurfaceVariantSummary else colors.disabledOnSecondaryVariant
        val trackBg = if (enabled) colors.sliderBackground else colors.disabledSecondary
        val activeColor = if (enabled) colors.primary else colors.disabledPrimarySlider
        val thumbColor = if (enabled) colors.onPrimary else colors.disabledOnPrimary
        val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val haptic = LocalHapticFeedback.current
        val trackHeight = 28.dp
        val trackRadiusPx = with(LocalDensity.current) { (trackHeight / 2).toPx() }
        val thumbScale by animateFloatAsState(if (isDragging) 1.08f else 1f, label = "thumbScale")
        val fraction = if (span > 0f) ((current - minF) / span).coerceIn(0f, 1f) else 0f

        fun xToValue(x: Float, widthPx: Int): Float {
            if (span <= 0f || widthPx <= 0) return minF
            val r = trackRadiusPx.coerceAtMost(widthPx / 2f)
            val usable = (widthPx - 2f * r).coerceAtLeast(1f)
            val visual = ((x - r) / usable).coerceIn(0f, 1f)
            val frac = if (isRtl) 1f - visual else visual
            return (minF + frac * span).coerceIn(minF, maxF)
        }

        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                XRowIcon(icon, enabled)
                XText(title, Modifier.weight(1f), color = titleColor, fontSize = 17.sp)
                XText("${current.roundToInt()}$unit", color = valueColor, fontSize = 14.sp)
            }
            Spacer(Modifier.height(2.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 40.dp)
                    .height(36.dp)
                    .semantics(mergeDescendants = true) {
                        if (!enabled) disabled()
                        progressBarRangeInfo = ProgressBarRangeInfo(current, minF..maxF)
                        stateDescription = "${current.roundToInt()}$unit"
                        setProgress { target ->
                            if (!enabled) return@setProgress false
                            val prev = current
                            val nextInt = target.coerceIn(minF, maxF).roundToInt()
                            current = nextInt.toFloat()
                            currentOnDone(nextInt) { current = prev }
                            true
                        }
                    }
                    .pointerInput(enabled, range, isRtl, trackRadiusPx) {
                        if (!enabled) return@pointerInput
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            val startInt = current.roundToInt()
                            isDragging = true
                            var latest = xToValue(down.position.x, size.width)
                            var lastHapticInt = startInt
                            current = latest
                            val downInt = latest.roundToInt()
                            if (downInt != startInt && (downInt == range.first || downInt == range.last)) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                lastHapticInt = downInt
                            }
                            val pointerId = down.id
                            var completed = false
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                    if (!change.pressed) {
                                        change.consume()
                                        completed = true
                                        break
                                    }
                                    latest = xToValue(change.position.x, size.width)
                                    current = latest
                                    val curInt = latest.roundToInt()
                                    if (curInt != lastHapticInt && (curInt == range.first || curInt == range.last)) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        lastHapticInt = curInt
                                    }
                                    change.consume()
                                }
                            } finally {
                                isDragging = false
                                val finalInt = latest.roundToInt()
                                if (completed || finalInt != startInt) {
                                    current = finalInt.toFloat()
                                    currentOnDone(finalInt) { current = startInt.toFloat() }
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(trackHeight)
                        .clip(CircleShape)
                        .background(trackBg)
                ) {
                    val r = size.height / 2f
                    val usable = (size.width - 2f * r).coerceAtLeast(0f)
                    val visual = if (isRtl) 1f - fraction else fraction
                    val thumbX = r + visual * usable
                    drawLine(
                        color = activeColor,
                        start = Offset(if (isRtl) size.width else 0f, r),
                        end = Offset(thumbX, r),
                        strokeWidth = size.height,
                        cap = StrokeCap.Round
                    )
                    drawCircle(
                        color = thumbColor,
                        radius = r * 0.72f * thumbScale,
                        center = Offset(thumbX, r)
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------------ Material style (KernelSU conventions)

    @Composable
    private fun MaterialScreen(tab: Int, onTab: (Int) -> Unit) {
        val bar = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
        val backdrop = rememberLayerBackdrop()
        val background = MaterialTheme.colorScheme.surfaceContainer
        MScaffold(
            modifier = Modifier.nestedScroll(bar.nestedScrollConnection),
            containerColor = background,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                LargeFlexibleTopAppBar(
                    title = { MText(if (tab == 0) title else s(R.string.tab_settings)) },
                    subtitle = { MText(if (tab == 0) subtitle else title) },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = background, scrolledContainerColor = background),
                    windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                    scrollBehavior = bar)
            }
        ) { padding ->
            Box(Modifier.fillMaxSize()) {
                key(tab) {
                    Column(Modifier.padding(padding)
                        .then(if (look.blur) Modifier.layerBackdrop(backdrop).background(background) else Modifier)
                        .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                        Spacer(Modifier.height(12.dp))
                        if (tab == 0) {
                            if (showWtWarning()) {
                                MWtWarning()
                                Spacer(Modifier.height(12.dp))
                            }
                            MStatus()
                            GROUPS.forEach { g ->
                                val visible = g.items.filterNot(::hiddenByBar)
                                val glass = g.items === GLASS
                                val keyboard = g.items === KEYBOARD
                                val extras = g.items === EXTRAS
                                val showClipLimit = g.items === CLIPBOARD && barOn()
                                // 暂时搁置本地 LLM 语音润色设置项
                                // val vpExtraRows = if (extras) {
                                //     if (vpUpstream == VoicePolishConfig.Upstream.OPENAI_COMPAT) 3 else 2
                                // } else 0
                                val count = visible.size + if (glass) 2 else if (keyboard || showClipLimit) 1 else 0
                                MGroup(s(g.title)) {
                                    visible.forEachIndexed { i, t ->
                                        MToggle(i, count, t.icon, s(t.title), summary(t), bool(t), connected && parentOn(t)) { set(t, it) }
                                    }
                                    /* 暂时搁置本地 LLM 语音润色设置项
                                    if (extras) {
                                        var idx = visible.size
                                        MVoicePolishUpstreamRow(idx++, count)
                                        if (vpUpstream == VoicePolishConfig.Upstream.OPENAI_COMPAT) {
                                            MRow(idx++, count, Icons.Rounded.Key, s(R.string.vp_openai_config_title),
                                                vpOpenAiSummary()) { showVpOpenAiDialog = true }
                                        }
                                        MRow(idx, count, Icons.Rounded.Science, s(R.string.vp_test_title),
                                            s(R.string.vp_test_summary)) { showVpTestDialog = true }
                                    }
                                    */
                                    if (showClipLimit) MClipboardLimitRow(visible.size, count)
                                    if (keyboard) MSlider(visible.size, count, Icons.Rounded.VerticalAlignTop, s(R.string.padding_title), " dp",
                                        bottomPadding(), 0..48, connected) { v, onFail -> setInt(Prefs.BOTTOM_PADDING, v, false, onFail) }
                                    if (glass) {
                                        val on = bool(GLASS.first { it.key == Prefs.GLASS }) && connected
                                        MSlider(visible.size, count, Icons.Rounded.Opacity, s(R.string.opacity), "%", opacity(), 0..100, on) { v, onFail ->
                                            setInt(Prefs.GLASS_OPACITY, v, false, onFail)
                                        }
                                        MSlider(visible.size + 1, count, Icons.Rounded.Grain, s(R.string.blur_strength), "", blurRadius(), 0..60, on) { v, onFail ->
                                            setInt(Prefs.GLASS_BLUR, v, true, onFail)
                                        }
                                    }
                                }
                            }
                            MGroup(s(R.string.g_actions)) {
                                MRow(0, 3, Icons.Rounded.Style, s(R.string.theme_apply_title), s(R.string.theme_apply_summary), ::applyTheme)
                                MRow(1, 3, Icons.Rounded.RestartAlt, s(R.string.reload_title), s(R.string.reload_summary), ::reload)
                                MRow(2, 3, Icons.Rounded.PowerSettingsNew, s(R.string.soft_title),
                                    s(R.string.soft_summary)) { confirmReboot = true }
                            }
                        } else {
                            MGroup(s(R.string.g_look)) {
                                val (icon, label) = themeLabel()
                                MLanguageRow(0, 5)
                                MRow(1, 5, icon, s(R.string.theme), label) { applyLook(look.copy(theme = (look.theme + 1) % 3)) }
                                MToggle(2, 5, Icons.Rounded.Palette, s(R.string.hyper_title), s(R.string.hyper_summary), false, true) { applyLook(look.copy(hyper = it)) }
                                MToggle(3, 5, Icons.Rounded.Wallpaper, s(R.string.monet_title), s(R.string.monet_summary), look.monet, true) { applyLook(look.copy(monet = it)) }
                                MToggle(4, 5, Icons.Rounded.BlurOn, s(R.string.blur_title), s(R.string.blur_summary), look.blur, true) { applyLook(look.copy(blur = it)) }
                            }
                            MGroup(s(R.string.g_app)) {
                                MRow(0, 2, Icons.Rounded.Extension, s(R.string.open_lsposed), s(R.string.open_lsposed_summary), ::openLsposed)
                                MStaticRow(1, 2, Icons.Rounded.Info, "XGboard ${BuildConfig.VERSION_NAME}", s(R.string.about_summary))
                            }
                        }
                        Spacer(Modifier.height(112.dp))
                    }
                }
                MTabs(tab, onTab, if (look.blur) backdrop else null, Modifier.align(Alignment.BottomCenter))
            }
        }
        if (confirmReboot) AlertDialog(
            onDismissRequest = { confirmReboot = false },
            shape = MaterialTheme.shapes.extraLarge,
            icon = { MIcon(Icons.Rounded.RestartAlt, null) },
            title = { MText(s(R.string.soft_title)) },
            text = { MText(s(R.string.soft_message)) },
            confirmButton = { MTextButton(onClick = { confirmReboot = false; softReboot() }) { MText(s(R.string.soft_confirm)) } },
            dismissButton = { MTextButton(onClick = { confirmReboot = false }) { MText(s(R.string.cancel)) } })
        // MVoicePolishOpenAiDialog()
        // MVoicePolishTestDialog()
    }

    @Composable
    private fun MVoicePolishUpstreamRow(index: Int, count: Int) {
        var open by remember { mutableStateOf(false) }
        val options = VoicePolishConfig.Upstream.entries
        Box {
            MRow(index, count, Icons.Rounded.Hub, s(R.string.vp_upstream_title), vpUpstreamLabel(vpUpstream)) { open = true }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { item ->
                    DropdownMenuItem(
                        text = { MText(vpUpstreamLabel(item)) },
                        onClick = { open = false; chooseVpUpstream(item) },
                        trailingIcon = if (item == vpUpstream) { { MIcon(Icons.Rounded.Check, null) } } else null)
                }
            }
        }
    }

    @Composable
    private fun MVoicePolishOpenAiDialog() {
        if (!showVpOpenAiDialog) return
        var urlDraft by remember(showVpOpenAiDialog) { mutableStateOf(vpOpenAiUrl) }
        var keyDraft by remember(showVpOpenAiDialog) { mutableStateOf(vpOpenAiKey) }
        var modelDraft by remember(showVpOpenAiDialog) { mutableStateOf(vpOpenAiModel) }
        AlertDialog(
            onDismissRequest = { showVpOpenAiDialog = false },
            shape = MaterialTheme.shapes.extraLarge,
            title = { MText(s(R.string.vp_openai_config_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = urlDraft, onValueChange = { urlDraft = it },
                        label = { MText(s(R.string.vp_openai_base_url)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        value = keyDraft, onValueChange = { keyDraft = it },
                        label = { MText(s(R.string.vp_openai_api_key)) },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        value = modelDraft, onValueChange = { modelDraft = it },
                        label = { MText(s(R.string.vp_openai_model)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                MTextButton(onClick = {
                    VoicePolishConfig.saveOpenAiSettings(this@MainActivity, urlDraft, keyDraft, modelDraft)
                    loadVoicePolishConfig()
                    showVpOpenAiDialog = false
                    toast(s(R.string.vp_saved))
                }) { MText(s(R.string.vp_save)) }
            },
            dismissButton = {
                MTextButton(onClick = { showVpOpenAiDialog = false }) { MText(s(R.string.cancel)) }
            })
    }

    @Composable
    private fun MVoicePolishTestDialog() {
        if (!showVpTestDialog) return
        val preset = s(R.string.vp_test_preset)
        val history = remember(showVpTestDialog, preset) { VoicePolishHistory(preset) }
        var text by remember(showVpTestDialog, preset) { mutableStateOf(history.text) }
        var canUndo by remember(showVpTestDialog) { mutableStateOf(false) }
        var canRedo by remember(showVpTestDialog) { mutableStateOf(false) }
        var running by remember(showVpTestDialog) { mutableStateOf(false) }
        var testSeq by remember(showVpTestDialog) { mutableIntStateOf(0) }
        var statusLine by remember(showVpTestDialog, vpUpstream, vpOpenAiModel) {
            mutableStateOf(s(R.string.vp_status_ready, vpActiveUpstreamShort()))
        }
        fun syncHistory() {
            text = history.text
            canUndo = history.canUndo()
            canRedo = history.canRedo()
        }
        AlertDialog(
            onDismissRequest = { if (!running) showVpTestDialog = false },
            shape = MaterialTheme.shapes.extraLarge,
            title = { MText(s(R.string.vp_test_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MText(statusLine, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = text,
                        onValueChange = {
                            history.onUserEdit(it)
                            syncHistory()
                        },
                        enabled = !running,
                        minLines = 5,
                        maxLines = 9,
                        placeholder = { MText(s(R.string.vp_test_hint)) },
                        modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        MTextButton(onClick = { if (history.undo()) syncHistory() },
                            enabled = canUndo && !running) { MText(s(R.string.vp_action_undo)) }
                        MTextButton(onClick = { if (history.redo()) syncHistory() },
                            enabled = canRedo && !running) { MText(s(R.string.vp_action_redo)) }
                        MTextButton(onClick = {
                            history.resetToPreset(preset)
                            syncHistory()
                            statusLine = s(R.string.vp_status_ready, vpActiveUpstreamShort())
                        }, enabled = !running && text != preset) { MText(s(R.string.vp_action_reset)) }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val input = text
                        if (running || input.isBlank()) return@Button
                        val upstreamLabel = vpActiveUpstreamShort()
                        val mySeq = ++testSeq
                        running = true
                        statusLine = s(R.string.vp_status_running, upstreamLabel)
                        polishExecutor.execute {
                            val r = VoicePolishConfig.dispatchRewrite(
                                this@MainActivity, input, TaiyiVoiceRewriter.DEFAULT_API)
                            runOnUiThread {
                                if (isDestroyed || isFinishing || !showVpTestDialog || testSeq != mySeq) return@runOnUiThread
                                running = false
                                if (r.isOk) {
                                    history.applyPolish(r.text)
                                    syncHistory()
                                    statusLine = s(R.string.vp_status_ok, r.latencyMs, upstreamLabel)
                                } else {
                                    val detail = if (r.reason.isNullOrEmpty()) r.status.name else r.reason
                                    statusLine = s(R.string.vp_status_skipped, detail, r.latencyMs)
                                }
                            }
                        }
                    },
                    enabled = !running && text.isNotBlank()
                ) { MText(if (running) s(R.string.vp_action_polishing) else s(R.string.vp_action_polish)) }
            },
            dismissButton = {
                MTextButton(onClick = { showVpTestDialog = false }, enabled = !running) {
                    MText(s(R.string.vp_action_close))
                }
            })
    }

    @Composable
    private fun MTabs(selected: Int, onSelect: (Int) -> Unit, backdrop: LayerBackdrop?, modifier: Modifier) {
        val pill = MaterialTheme.colorScheme.surfaceContainerHighest
        val glass = if (backdrop == null) Modifier else Modifier.clip(CircleShape).textureBlur(backdrop, CircleShape, 25f,
            colors = BlurColors(blendColors = listOf(BlendColorEntry(pill.copy(alpha = 0.6f)))))
            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f), CircleShape)
        Surface(modifier.navigationBarsPadding().padding(bottom = 16.dp).then(glass), shape = CircleShape,
            color = if (backdrop == null) pill else Color.Transparent, shadowElevation = if (backdrop == null) 6.dp else 0.dp) {
            Row(Modifier.padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(Icons.Rounded.Home to s(R.string.tab_home), Icons.Rounded.Settings to s(R.string.tab_settings)).forEachIndexed { index, (icon, label) ->
                    val active = index == selected
                    Surface(onClick = { onSelect(index) }, shape = CircleShape,
                        color = if (active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                        contentColor = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { this.selected = active }) {
                        Row(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            MIcon(icon, null, Modifier.size(22.dp))
                            Spacer(Modifier.width(8.dp))
                            MText(label, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun MWtWarning() {
        val scheme = MaterialTheme.colorScheme
        val dark = scheme.surface.luminance() < 0.5f
        val (container, content) = if (dark) Color(0xFF4A3500) to Color(0xFFFFE08C) else Color(0xFFFFEFC7) to Color(0xFF5D3F00)
        Surface(Modifier.fillMaxWidth(), color = container, contentColor = content, shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(horizontal = 24.dp, vertical = 20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MIcon(Icons.Rounded.WarningAmber, null, Modifier.size(28.dp))
                    Spacer(Modifier.width(12.dp))
                    MText(s(R.string.wt_req_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Box(Modifier.size(32.dp).clip(CircleShape).clickable(onClick = ::dismissWtWarning),
                        contentAlignment = Alignment.Center) {
                        MIcon(Icons.Rounded.Close, s(R.string.wt_dismiss), Modifier.size(20.dp), tint = content.copy(alpha = 0.8f))
                    }
                }
                MText(wtWarningBody(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp).alpha(0.85f))
                Spacer(Modifier.height(14.dp))
                if (!wtDeps.hasGboardBeta) {
                    Button(onClick = { openPlayStore("com.google.android.inputmethod.latin") }, modifier = Modifier.fillMaxWidth()) {
                        MText(s(R.string.wt_download_gboard))
                    }
                }
                if (!wtDeps.hasGboardBeta && !wtDeps.hasAiCore) Spacer(Modifier.height(8.dp))
                if (!wtDeps.hasAiCore) {
                    Button(onClick = { openUrl("https://www.apkmirror.com/apk/google-inc/google-ai-services/") }, modifier = Modifier.fillMaxWidth()) {
                        MText(s(R.string.wt_download_aicore))
                    }
                }
            }
        }
    }

    @Composable
    private fun MStatus() {
        val scheme = MaterialTheme.colorScheme
        val dark = scheme.surface.luminance() < 0.5f
        val (container, content) = if (!connected) scheme.errorContainer to scheme.onErrorContainer
            else if (dark) Color(0xFF1F4D26) to Color(0xFFB9F0C0) else Color(0xFFC9EFCB) to Color(0xFF14501E)
        Surface(onClick = ::openLsposed, modifier = Modifier.fillMaxWidth(), color = container, contentColor = content,
            shape = MaterialTheme.shapes.extraLarge) {
            Row(Modifier.padding(horizontal = 24.dp, vertical = 22.dp), verticalAlignment = Alignment.CenterVertically) {
                MIcon(if (connected) Icons.Rounded.CheckCircle else Icons.Rounded.HighlightOff, null, Modifier.size(36.dp))
                Spacer(Modifier.width(20.dp))
                Column(Modifier.weight(1f)) {
                    MText(statusTitle(), style = MaterialTheme.typography.titleLarge)
                    MText(statusLine(), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 2.dp))
                    MText(statusHint(), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 10.dp).alpha(0.75f))
                }
            }
        }
    }

    @Composable
    private fun MGroup(title: String, content: @Composable () -> Unit) {
        Column(Modifier.padding(top = 24.dp)) {
            MText(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, bottom = 8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) { content() }
        }
    }

    @Composable
    private fun MItem(index: Int, count: Int, icon: ImageVector, title: String, enabled: Boolean, onClick: () -> Unit,
                      modifier: Modifier = Modifier, trailing: @Composable () -> Unit, supporting: @Composable () -> Unit) {
        SegmentedListItem(
            modifier = modifier.fillMaxWidth(),
            shapes = ListItemDefaults.segmentedShapes(index, count),
            colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceBright,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceBright,
                supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            enabled = enabled, onClick = onClick, verticalAlignment = Alignment.CenterVertically,
            leadingContent = {
                Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    MIcon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            trailingContent = trailing, supportingContent = supporting, content = { MText(title) })
    }

    @Composable
    private fun MStaticItem(index: Int, count: Int, icon: ImageVector, title: String, enabled: Boolean,
                            trailing: (@Composable () -> Unit)? = null, supporting: @Composable () -> Unit) {
        SegmentedListItem(
            modifier = Modifier.fillMaxWidth(),
            shapes = ListItemDefaults.segmentedShapes(index, count),
            colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceBright,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceBright,
                supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            enabled = enabled, verticalAlignment = Alignment.CenterVertically,
            leadingContent = {
                Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    MIcon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            trailingContent = trailing, supportingContent = supporting, content = { MText(title) })
    }

    @Composable
    private fun MStaticRow(index: Int, count: Int, icon: ImageVector, title: String, summary: String) {
        MStaticItem(index, count, icon, title, true, supporting = { MText(summary) })
    }

    @Composable
    private fun MRow(index: Int, count: Int, icon: ImageVector, title: String, summary: String, onClick: () -> Unit) {
        MItem(index, count, icon, title, true, onClick,
            trailing = { MIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) }, supporting = { MText(summary) })
    }

    @Composable
    private fun MToggle(index: Int, count: Int, icon: ImageVector, title: String, summary: String, checked: Boolean,
                        enabled: Boolean, onChange: (Boolean) -> Unit) {
        MItem(index, count, icon, title, enabled, { onChange(!checked) },
            Modifier.semantics { role = Role.Switch; stateDescription = if (checked) s(R.string.on) else s(R.string.off) },
            trailing = {
                MSwitch(checked = checked, onCheckedChange = null, enabled = enabled,
                    thumbContent = { MIcon(if (checked) Icons.Rounded.Check else Icons.Rounded.Close, null, Modifier.size(SwitchDefaults.IconSize)) },
                    colors = SwitchDefaults.colors(checkedIconColor = MaterialTheme.colorScheme.primary,
                        uncheckedIconColor = MaterialTheme.colorScheme.surfaceContainerHighest))
            }, supporting = { MText(summary) })
    }

    @Composable
    private fun MSlider(index: Int, count: Int, icon: ImageVector, title: String, unit: String, value: Int,
                        range: IntRange, enabled: Boolean, onDone: (Int, () -> Unit) -> Unit) {
        val clamped = value.coerceIn(range.first, range.last).toFloat()
        val state = rememberSliderState(
            value = clamped,
            trackRange = range.first.toFloat()..range.last.toFloat()
        )
        LaunchedEffect(clamped) {
            if (!state.isDragging) state.value = clamped
        }
        MStaticItem(index, count, icon, title, enabled,
            trailing = { MText("${state.value.roundToInt()}$unit", style = MaterialTheme.typography.labelLarge) },
            supporting = {
                Slider(
                    state = state,
                    enabled = enabled,
                    onValueChange = { state.value = it },
                    onValueChangeFinished = {
                        onDone(state.value.roundToInt()) { state.value = clamped }
                    }
                )
            })
    }

    // ------------------------------------------------------------------ theme

    @Composable
    private fun Theme(look: Look, content: @Composable () -> Unit) {
        val context = LocalContext.current
        val dark = when (look.theme) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
        LaunchedEffect(dark) {
            val activity = context as? Activity ?: return@LaunchedEffect
            WindowInsetsControllerCompat(activity.window, activity.window.decorView).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        if (look.hyper) {
            val mode = if (look.monet) { if (dark) ColorSchemeMode.MonetDark else ColorSchemeMode.MonetLight }
                else { if (dark) ColorSchemeMode.Dark else ColorSchemeMode.Light }
            val controller = remember(mode) { ThemeController(mode) }
            MiuixTheme(controller = controller, content = content)
        } else {
            val scheme = if (look.monet) {
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else {
                if (dark) darkColorScheme() else lightColorScheme()
            }
            MaterialExpressiveTheme(
                colorScheme = scheme,
                motionScheme = MotionScheme.expressive(), content = content)
        }
    }
}

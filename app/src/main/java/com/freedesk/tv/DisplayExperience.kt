package com.freedesk.tv

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.util.AtomicFile
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import android.provider.Settings
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.darkColorScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

internal val LocalTvDisplay = staticCompositionLocalOf { TvDisplaySettings() }
internal val LocalReduceMotion = staticCompositionLocalOf { false }

/** Single writer in main, uncached atomic snapshot on each YouTube foreground entry. */
internal object DisplaySettingsStore {
    private fun file(context: Context) = AtomicFile(File(context.filesDir, "display-settings-v1.json"))
    private fun <T> withSnapshot(context: Context, action: (AtomicFile) -> T): T =
        java.io.RandomAccessFile(File(context.filesDir, "display-settings-v1.lock"), "rw").use { lockFile -> lockFile.channel.lock().use {
            action(file(context))
        } }

    private fun AtomicFile.decode() = openRead().use { TvDisplaySettings.from(JSONObject(it.readBytesBounded(8192).toString(Charsets.UTF_8))) }

    @Synchronized fun read(context: Context): TvDisplaySettings = runCatching { withSnapshot(context) { it.decode() } }.getOrElse {
        val prefs = context.getSharedPreferences("display", Context.MODE_PRIVATE)
        TvDisplaySettings(prefs.getInt("textScale", 100).takeIf { value -> value in listOf(100,125,150,175,200) } ?: 100,
            prefs.getInt("safeInset", 0).takeIf { value -> value in listOf(0,16,32,48) } ?: 0,
            prefs.getBoolean("reduceMotion", false), prefs.getBoolean("lowPower", false),
            prefs.getBoolean("compactLayout", true), prefs.getBoolean("posterWall", true),
            season = TvSeason.fromId(prefs.getString("season", null)))
    }

    private fun AtomicFile.write(settings: TvDisplaySettings) {
        val stream = startWrite()
        try { stream.write(settings.json().toString().toByteArray()); finishWrite(stream) }
        catch (failure: Exception) { failWrite(stream); throw failure }
    }

    @Synchronized fun publish(context: Context, settings: TvDisplaySettings) = withSnapshot(context) { target ->
        // An earlier appearance update can finish after an explicit theme selection.
        val season = runCatching { target.decode().season }.getOrDefault(settings.season)
        target.write(settings.copy(season = season))
    }

    @Synchronized fun saveSeason(context: Context, settings: TvDisplaySettings) = withSnapshot(context) {
        it.write(settings)
        check(it.decode().season == settings.season)
    }
}

@Composable internal fun rememberTvDisplay(): TvDisplaySettings? {
    val context = LocalContext.current; val owner = LocalLifecycleOwner.current
    // Do not acquire the cross-process file lock on the composition/UI thread.
    var settings by remember { mutableStateOf<TvDisplaySettings?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_START) revision++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(revision) { settings = withContext(Dispatchers.IO) { DisplaySettingsStore.read(context) } }
    return settings
}

@Composable internal fun TvDisplayTheme(settings: TvDisplaySettings, content: @Composable () -> Unit) {
    val config = LocalConfiguration.current; val system = LocalDensity.current
    val context = LocalContext.current
    val leanback = remember(context) { context.packageManager.hasSystemFeature("android.software.leanback") }
    val touchscreenHardware = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) }
    val hasTouchscreen = touchscreenHardware && config.touchscreen != Configuration.TOUCHSCREEN_NOTOUCH
    val television = (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION || leanback
    val systemStatic = rememberSystemMotionDisabled()
    val typography = remember { Typography(titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 28.sp, lineHeight = 36.sp),
        titleMedium = TextStyle(fontSize = 24.sp, lineHeight = 32.sp), bodyLarge = TextStyle(fontSize = 20.sp, lineHeight = 30.sp),
        bodyMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp), bodySmall = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
        labelLarge = TextStyle(fontSize = 18.sp, lineHeight = 24.sp)) }
    val palette = settings.season.palette
    val colors = remember(palette) { darkColorScheme(primary = palette.accent, onPrimary = palette.background,
        background = palette.background, onBackground = palette.text, surface = palette.surface, onSurface = palette.text) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val widthPx = if (constraints.hasBoundedWidth && constraints.maxWidth > 0) constraints.maxWidth else (config.screenWidthDp * system.density).toInt().coerceAtLeast(1)
        val heightPx = if (constraints.hasBoundedHeight && constraints.maxHeight > 0) constraints.maxHeight else (config.screenHeightDp * system.density).toInt().coerceAtLeast(1)
        val density = adaptiveLayoutDensity(widthPx, heightPx, system.density, settings.compact, television, hasTouchscreen)
        val effective = settings.copy(effectiveFontScale = system.fontScale * settings.textScale / 100f,
            layoutWidth = widthPx / density, reduceMotion = settings.reduceMotion || systemStatic,
            television = television,
            layoutHeight = heightPx / density)
        MaterialTheme(typography = typography, colorScheme = colors) {
            CompositionLocalProvider(LocalTvDisplay provides effective, LocalReduceMotion provides effective.staticMotion,
                LocalTvPalette provides palette, LocalContentColor provides palette.text,
                LocalDensity provides Density(density, system.fontScale * settings.textScale / 100f), content = content)
        }
    }
}

internal const val TvButtonFocusScale = 1.05f

/**
 * 零动画延迟的 TV 焦点缩放层：直接通过 graphicsLayer 施加缩放，
 * 避免每次按方向键启动 120ms 逐帧动画占用主线程，让遥控器移动即时跟手。
 */
@Composable internal fun Modifier.tvFocusMotion(focused: Boolean, pressed: Boolean = false): Modifier {
    if (LocalReduceMotion.current) return this
    val show = focused && LocalWindowInfo.current.isWindowFocused
    val scale = if (pressed) .98f else if (show) TvButtonFocusScale else 1f
    // 常驻 graphicsLayer 节点，仅在绘制层读缩放值，避免聚焦/失焦增删 Modifier 节点触发重新布局。
    return graphicsLayer { scaleX = scale; scaleY = scale }
}

@Composable internal fun rememberSystemMotionDisabled(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun disabled() = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    var result by remember { mutableStateOf(disabled()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) { override fun onChange(selfChange: Boolean) { result = disabled() } }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return result
}

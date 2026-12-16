package com.freedesk.tv

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.AtomicFile
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import androidx.tv.material3.lightColorScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Calendar

internal val LocalTvDisplay = staticCompositionLocalOf { TvDisplaySettings() }
internal val LocalReduceMotion = staticCompositionLocalOf { false }
internal val LocalEffectiveTheme = staticCompositionLocalOf { TvThemeId.OBSIDIAN_AMBER }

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
            season = TvThemeId.fromId(prefs.getString("season", null)),
            autoDayNight = prefs.getBoolean("autoDayNight", false))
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

/** 仅两套液态玻璃主题加载 720p RGB_565 WebP 背景（~1.8 MB 显存），低配或 Android 5–7 默认回退纯底/微渐变。 */
internal fun TvThemeId.backgroundResId(): Int? = when (this) {
    TvThemeId.OBSIDIAN_AMBER -> R.drawable.bg_theme_obsidian_amber
    TvThemeId.LIQUID_GLASS -> R.drawable.bg_theme_liquid_glass
    else -> null
}

/** 进程级轻量背景位图缓存（最多 2 张 720p），进出全屏播放或预览主题时免重复 IO 解码与纹理上传。 */
private object BackdropBitmapCache {
    private val cache = java.util.concurrent.ConcurrentHashMap<Int, ImageBitmap>()
    fun get(resId: Int): ImageBitmap? = cache[resId]
    fun put(resId: Int, bitmap: ImageBitmap) { cache[resId] = bitmap }
}

private val ObsidianWarmSandScrimBrush = Brush.verticalGradient(
    0f to Color(0xFF14100C).copy(alpha = 0.34f),
    0.42f to Color(0xFF14100C).copy(alpha = 0.18f),
    1f to Color(0xFF14100C).copy(alpha = 0.28f),
)

@Composable
internal fun TvThemeBackdrop(
    modifier: Modifier = Modifier,
    lowPower: Boolean = LocalTvDisplay.current.lowPower,
    showImage: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val context = LocalContext.current
    val theme = LocalEffectiveTheme.current
    val palette = LocalTvPalette.current
    // 四级硬件降档：L4(lowPower) 纯色；四季零图；L3(API<26) 默认关背景图；L1/L2 仅两套玻璃加载 720p WebP
    val resId = if (showImage && !lowPower && theme.isGlass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        theme.backgroundResId()
    } else null
    val cachedBitmap = resId?.let(BackdropBitmapCache::get)
    val bgBitmap by produceState<ImageBitmap?>(initialValue = cachedBitmap, key1 = resId) {
        if (resId == null) {
            value = null
            return@produceState
        }
        BackdropBitmapCache.get(resId)?.let {
            value = it
            return@produceState
        }
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val opts = BitmapFactory.Options().apply {
                    // 720p ARGB_8888（~3.5 MB 显存）避免柔雾与浅蓝天空渐变出现 RGB_565 色带断层
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                BitmapFactory.decodeResource(context.resources, resId, opts)?.asImageBitmap()
            }.getOrNull()
        }
        if (decoded != null) BackdropBitmapCache.put(resId, decoded)
        value = decoded
    }
    // 有背景图时跳过底层全屏渐变绘制，直接消除 1 整层 1080p GPU Overdraw
    val fallbackBgModifier = if (bgBitmap != null) {
        Modifier
    } else {
        Modifier.background(if (lowPower) palette.surfaceSolidBrush else palette.backgroundBrush)
    }
    Box(modifier = modifier.then(fallbackBgModifier)) {
        if (bgBitmap != null) {
            Image(
                bitmap = bgBitmap!!,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (theme == TvThemeId.OBSIDIAN_AMBER) {
                Box(Modifier.fillMaxSize().background(ObsidianWarmSandScrimBrush))
            } else if (palette.scrimOverlay.alpha > 0f) {
                Box(Modifier.fillMaxSize().background(palette.scrimOverlay))
            }
        }
        content()
    }
}

@Composable internal fun TvDisplayTheme(
    settings: TvDisplaySettings,
    previewTheme: TvThemeId? = null,
    content: @Composable () -> Unit,
) {
    val config = LocalConfiguration.current; val system = LocalDensity.current
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val leanback = remember(context) { context.packageManager.hasSystemFeature("android.software.leanback") }
    val touchscreenHardware = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) }
    val hasTouchscreen = touchscreenHardware && config.touchscreen != Configuration.TOUCHSCREEN_NOTOUCH
    val television = (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION || leanback
    val systemStatic = rememberSystemMotionDisabled()
    var currentHour by remember { mutableIntStateOf(Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) }
    DisposableEffect(owner, settings.autoDayNight) {
        if (!settings.autoDayNight) return@DisposableEffect onDispose { }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME) {
                currentHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val typography = remember { Typography(titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 28.sp, lineHeight = 36.sp),
        titleMedium = TextStyle(fontSize = 24.sp, lineHeight = 32.sp), bodyLarge = TextStyle(fontSize = 20.sp, lineHeight = 30.sp),
        bodyMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp), bodySmall = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
        labelLarge = TextStyle(fontSize = 18.sp, lineHeight = 24.sp)) }
    val effectiveTheme = previewTheme ?: resolveEffectiveTheme(settings.season, settings.autoDayNight, currentHour)
    val palette = effectiveTheme.palette
    val colors = remember(palette) {
        if (palette.isDark) {
            darkColorScheme(
                primary = palette.accent,
                onPrimary = palette.onAccent,
                background = palette.background,
                onBackground = palette.text,
                surface = palette.surface,
                onSurface = palette.text,
            )
        } else {
            lightColorScheme(
                primary = palette.accent,
                onPrimary = palette.onAccent,
                background = palette.background,
                onBackground = palette.text,
                surface = palette.surface,
                onSurface = palette.text,
            )
        }
    }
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
                LocalEffectiveTheme provides effectiveTheme,
                LocalTvPalette provides palette, LocalContentColor provides palette.text,
                LocalDensity provides Density(density, system.fontScale * settings.textScale / 100f), content = content)
        }
    }
}

internal const val TvButtonFocusScale = 1.04f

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

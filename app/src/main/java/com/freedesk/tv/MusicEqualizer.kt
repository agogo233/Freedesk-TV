package com.freedesk.tv

import android.content.Context
import android.media.audiofx.Equalizer
import android.os.Bundle

internal class MusicEqualizer(context: Context) : AutoCloseable {
    private val preferences = context.getSharedPreferences("music-equalizer", Context.MODE_PRIVATE)
    private var effect: Equalizer? = null
    private var reason = "等待音频会话"
    private var revision = 0L

    fun attach(sessionId: Int) {
        revision++
        effect?.release(); effect = null
        if (sessionId <= 0) { reason = "播放器尚未建立音频会话"; return }
        try {
            val equalizer = Equalizer(0, sessionId)
            effect = equalizer; reason = ""
            if (preferences.getBoolean("custom", false)) {
                for (band in 0 until equalizer.numberOfBands.toInt()) {
                    val index = band.toShort(); val frequency = equalizer.getCenterFreq(index)
                    if (preferences.contains("band:$frequency")) equalizer.setBandLevel(index,
                        preferences.getInt("band:$frequency", 0).coerceIn(equalizer.bandLevelRange[0].toInt(), equalizer.bandLevelRange[1].toInt()).toShort())
                }
            } else {
                val preset = preferences.getInt("preset", 0)
                if (preset in 0 until equalizer.numberOfPresets.toInt()) equalizer.usePreset(preset.toShort())
            }
            equalizer.enabled = preferences.getBoolean("enabled", false)
        } catch (failure: Exception) {
            effect?.release(); effect = null
            reason = "此设备或当前音频输出不支持均衡器：${failure.javaClass.simpleName}"
        }
    }

    fun command(args: Bundle): Bundle {
        val equalizer = effect ?: run { require(args.getString("operation") != "apply") { "当前音频会话不支持均衡器，请重新读取" }; return status() }
        when (args.getString("operation")) {
            "apply" -> {
                require(args.getLong("revision", -1) == revision) { "音频会话或设置已变化，请重新读取后编辑" }
                val preset = args.getInt("preset", -1)
                require(preset == -1 || preset in 0 until equalizer.numberOfPresets.toInt()) { "均衡器预设无效" }
                val frequencies = IntArray(equalizer.numberOfBands.toInt()) { equalizer.getCenterFreq(it.toShort()) }
                require(args.getIntArray("frequencies")?.contentEquals(frequencies) == true) { "音频频段已变化，请重新读取" }
                val levels = args.getIntArray("levels") ?: error("缺少均衡器频段")
                val range = equalizer.bandLevelRange
                require(levels.size == frequencies.size && levels.all { it in range[0]..range[1] }) { "均衡器增益超出设备范围" }
                val before = equalizer.properties; val enabled = equalizer.enabled
                val keys = listOf("enabled", "custom", "preset") + frequencies.map { "band:$it" }
                val saved = preferences.all.filterKeys { it in keys }
                try {
                    if (preset >= 0) equalizer.usePreset(preset.toShort())
                    else equalizer.properties = Equalizer.Settings().apply {
                        curPreset = (-1).toShort(); numBands = levels.size.toShort(); bandLevels = levels.map(Int::toShort).toShortArray()
                    }
                    equalizer.enabled = args.getBoolean("enabled")
                    val editor = preferences.edit().putBoolean("enabled", equalizer.enabled)
                        .putBoolean("custom", preset < 0).putInt("preset", preset)
                    frequencies.forEachIndexed { index, frequency -> editor.putInt("band:$frequency", equalizer.getBandLevel(index.toShort()).toInt()) }
                    check(editor.commit()) { "均衡器保存失败，请重试" }
                } catch (failure: Exception) {
                    runCatching { equalizer.properties = before; equalizer.enabled = enabled }.exceptionOrNull()?.let(failure::addSuppressed)
                    val restore = preferences.edit()
                    keys.forEach { key -> when (val value = saved[key]) {
                        is Boolean -> restore.putBoolean(key, value)
                        is Int -> restore.putInt(key, value)
                        else -> restore.remove(key)
                    } }
                    restore.commit()
                    throw failure
                }
            }
            "enabled" -> {
                val enabled = args.getBoolean("enabled")
                equalizer.enabled = enabled; preferences.edit().putBoolean("enabled", enabled).commit()
            }
            "preset" -> {
                val preset = args.getInt("preset", -1)
                require(preset in 0 until equalizer.numberOfPresets.toInt()) { "均衡器预设无效" }
                equalizer.usePreset(preset.toShort())
                preferences.edit().putBoolean("custom", false).putInt("preset", preset).commit()
            }
            "band" -> {
                val band = args.getInt("band", -1)
                require(band in 0 until equalizer.numberOfBands.toInt()) { "均衡器频段无效" }
                val range = equalizer.bandLevelRange; val index = band.toShort()
                val level = (equalizer.getBandLevel(index) + args.getInt("delta", 0)).coerceIn(range[0].toInt(), range[1].toInt()).toShort()
                equalizer.setBandLevel(index, level)
                val editor = preferences.edit().putBoolean("custom", true)
                for (i in 0 until equalizer.numberOfBands.toInt()) editor.putInt("band:${equalizer.getCenterFreq(i.toShort())}", equalizer.getBandLevel(i.toShort()).toInt())
                editor.commit()
            }
            null, "status" -> Unit
            else -> error("未知均衡器操作")
        }
        if (args.getString("operation") !in listOf(null, "status")) revision++
        return status()
    }

    fun status(): Bundle {
        val equalizer = effect ?: return Bundle().apply { putBoolean("supported", false); putString("reason", reason) }
        val bands = equalizer.numberOfBands.toInt()
        return Bundle().apply {
            putLong("revision", revision)
            putBoolean("supported", true); putBoolean("enabled", equalizer.enabled)
            putIntArray("frequencies", IntArray(bands) { equalizer.getCenterFreq(it.toShort()) })
            putIntArray("levels", IntArray(bands) { equalizer.getBandLevel(it.toShort()).toInt() })
            putIntArray("range", equalizer.bandLevelRange.map(Short::toInt).toIntArray())
            putStringArray("presets", Array(equalizer.numberOfPresets.toInt()) { equalizer.getPresetName(it.toShort()) })
            putInt("preset", if (preferences.getBoolean("custom", false)) -1 else equalizer.currentPreset.toInt())
        }
    }

    override fun close() { revision++; effect?.release(); effect = null }
}

@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.freedesk.tv

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.media.MediaFormat
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

internal enum class HdrColorMode(val key: String, val label: String) {
    AUTO("AUTO", "自动匹配"),
    FORCE_SDR("FORCE_SDR", "HDR/DV→SDR 校正"),
    PASSTHROUGH("PASSTHROUGH", "原始直通"),
    ;

    companion object {
        fun fromKey(key: String?): HdrColorMode = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

internal enum class VideoColorTransform(val shaderMode: Int, val badgeLabel: String) {
    NONE(0, ""),
    DV_PROFILE5_TO_SDR(1, "DV5→SDR"),
    HDR10_PQ_TO_SDR(2, "HDR→SDR"),
    HLG_TO_SDR(3, "HLG→SDR"),
}

internal data class DisplayHdrCapabilitiesInfo(
    val supportsDolbyVision: Boolean,
    val supportsHdr10: Boolean,
    val supportsHlg: Boolean,
)

internal fun queryDisplayHdrSupport(context: Context): DisplayHdrCapabilitiesInfo {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
        return DisplayHdrCapabilitiesInfo(false, false, false)
    }
    return runCatching {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching DisplayHdrCapabilitiesInfo(false, false, false)
        @Suppress("DEPRECATION")
        val types = display.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()
        DisplayHdrCapabilitiesInfo(
            supportsDolbyVision = Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in types,
            supportsHdr10 = Display.HdrCapabilities.HDR_TYPE_HDR10 in types,
            supportsHlg = Display.HdrCapabilities.HDR_TYPE_HLG in types,
        )
    }.getOrDefault(DisplayHdrCapabilitiesInfo(false, false, false))
}

private val DV_CODEC_PROFILE_REGEX = Regex("""^(?:dvhe|dvh1|dvav|dva1|dav1)\.(\d{2})""", RegexOption.IGNORE_CASE)

/** 从视频轨道 MIME / codecs 字符串解析 Dolby Vision Profile 编号（如 dvhe.05.09 -> 5，dvh1.08.06 -> 8）。 */
internal fun parseDolbyVisionProfile(mimeType: String?, codecs: String?): Int? {
    val c = codecs?.trim().orEmpty()
    if (c.isNotEmpty()) {
        DV_CODEC_PROFILE_REGEX.find(c)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    }
    if (mimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) {
        // 某些封装未填完整 codecs 字符串但明确标了 video/dolby-vision，默认按无已知 profile (-1) 处理
        return -1
    }
    return null
}

/** 判断指定 Dolby Vision Profile 是否具备可回退 HEVC 的 HDR10/HLG/SDR 兼容基础层（Profile 5 无兼容层）。 */
internal fun isDolbyVisionHevcFallbackProfile(profile: Int?): Boolean =
    profile != null && profile != 5 && profile >= 0

/**
 * 判断设备芯片平台是否内置硬件 VPP HDR→SDR 显示管线（如 Amlogic 电视盒子）。
 * Amlogic 硬件解码器（awesome2）解码 4K 10-bit 视频输出至 SurfaceTexture(OES) 时，
 * Mali Valhall GPU 会触发 0xC2 TRANSLATION_FAULT 导致任务终止黑屏；保持原生 SurfaceView
 * 零拷贝直通即可由芯片内置 VPP 硬件正常输出 SDR 画面。
 */
internal fun isHardwareHdrToSdrPlatform(hardware: String?, board: String?): Boolean {
    val h = hardware?.lowercase().orEmpty()
    val b = board?.lowercase().orEmpty()
    return "amlogic" in h || "meson" in h || "amlogic" in b || "meson" in b
}

internal fun isCurrentDeviceHardwareHdrToSdr(): Boolean =
    isHardwareHdrToSdrPlatform(Build.HARDWARE, Build.BOARD)

/**
 * 决策当前播放视频是否需要启用 OpenGL ES 实时色彩校正：
 * - 电视支持原生 HDR10/HLG/DV 且处于 AUTO 模式：返回 NONE，保持 SurfaceView 零拷贝直通；
 * - Amlogic 等具备硬件 VPP HDR→SDR 的盒子在 AUTO 模式下，HDR10/HLG/P7/P8 与 4K 视频保持原生 SurfaceView，
 *   避免 4K 10-bit 硬件缓冲送入 SurfaceTexture 触发 Mali TRANSLATION_FAULT 黑屏；
 * - 无硬件 VPP 映射的设备遇非 DV/非 HDR 电视（或用户手动切「HDR/DV→SDR 校正」）：启用 GLES 动态 L1 校正；
 * - 用户切「原始直通」：始终返回 NONE。
 */
internal fun decideVideoColorTransform(
    format: Format?,
    display: DisplayHdrCapabilitiesInfo,
    userMode: HdrColorMode,
    hasHardwareHdrToSdr: Boolean = isCurrentDeviceHardwareHdrToSdr(),
): VideoColorTransform {
    if (format == null) return VideoColorTransform.NONE
    return decideVideoColorTransform(
        mimeType = format.sampleMimeType,
        codecs = format.codecs,
        colorSpace = format.colorInfo?.colorSpace ?: Format.NO_VALUE,
        colorTransfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE,
        display = display,
        userMode = userMode,
        hasHardwareHdrToSdr = hasHardwareHdrToSdr,
        videoWidth = format.width,
        videoHeight = format.height,
    )
}

internal fun decideVideoColorTransform(
    mimeType: String?,
    codecs: String?,
    colorSpace: Int,
    colorTransfer: Int,
    display: DisplayHdrCapabilitiesInfo,
    userMode: HdrColorMode,
    hasHardwareHdrToSdr: Boolean = false,
    videoWidth: Int = 0,
    videoHeight: Int = 0,
): VideoColorTransform {
    if (userMode == HdrColorMode.PASSTHROUGH) return VideoColorTransform.NONE
    val dvProfile = parseDolbyVisionProfile(mimeType, codecs)
    val isUhd = videoWidth >= 3840 || videoHeight >= 2160
    if (dvProfile == 5) {
        if (hasHardwareHdrToSdr && isUhd && userMode == HdrColorMode.AUTO) {
            return VideoColorTransform.NONE
        }
        return if (!display.supportsDolbyVision || userMode == HdrColorMode.FORCE_SDR) {
            VideoColorTransform.DV_PROFILE5_TO_SDR
        } else {
            VideoColorTransform.NONE
        }
    }
    if (colorTransfer == C.COLOR_TRANSFER_ST2084) {
        if (hasHardwareHdrToSdr && userMode == HdrColorMode.AUTO) {
            return VideoColorTransform.NONE
        }
        return if (!display.supportsHdr10 || userMode == HdrColorMode.FORCE_SDR) {
            VideoColorTransform.HDR10_PQ_TO_SDR
        } else {
            VideoColorTransform.NONE
        }
    }
    if (colorTransfer == C.COLOR_TRANSFER_HLG) {
        if (hasHardwareHdrToSdr && userMode == HdrColorMode.AUTO) {
            return VideoColorTransform.NONE
        }
        return if (!display.supportsHlg || userMode == HdrColorMode.FORCE_SDR) {
            VideoColorTransform.HLG_TO_SDR
        } else {
            VideoColorTransform.NONE
        }
    }
    if (dvProfile != null && (!display.supportsDolbyVision && (!display.supportsHdr10 || userMode == HdrColorMode.FORCE_SDR))) {
        if (hasHardwareHdrToSdr && userMode == HdrColorMode.AUTO) {
            return VideoColorTransform.NONE
        }
        return VideoColorTransform.HDR10_PQ_TO_SDR
    }
    if (userMode == HdrColorMode.FORCE_SDR && colorSpace == C.COLOR_SPACE_BT2020) {
        return VideoColorTransform.HDR10_PQ_TO_SDR
    }
    return VideoColorTransform.NONE
}

/**
 * 具备电视 HDR/DV 能力感知的视频渲染器：
 * - 当所接电视不支持 Dolby Vision 时，对 video/dolby-vision 优先路由到标准 video/hevc 硬件解码器，
 *   避免 Amlogic 等盒子的 DV 组件在系统关闭 DV 引擎（operate_mode=0）时输出色彩错乱帧：
 *   * Profile 7 / 8 等含兼容基础层片源直接以标准 HDR10 正常出彩；
 *   * Profile 5（IPT-PQ-C2）输出确定性原始 YUV 帧供 HdrColorCorrectingVideoView GPU 实时还原。
 * - Android 12+（API 31+）且电视不支持 HDR10/HLG 时，自动向 MediaCodec 请求硬件 SDR 色调映射。
 */
internal class HdrAwareVideoRenderer(
    private val appContext: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long,
    enableDecoderFallback: Boolean,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int,
) : MediaCodecVideoRenderer(
    appContext,
    codecAdapterFactory,
    mediaCodecSelector,
    allowedJoiningTimeMs,
    enableDecoderFallback,
    eventHandler,
    eventListener,
    maxDroppedFramesToNotify,
) {
    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): MutableList<MediaCodecInfo> {
        val original = super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder)
        val dvProfile = parseDolbyVisionProfile(format.sampleMimeType, format.codecs)
        if (dvProfile == null) return original

        val caps = queryDolbyVisionDeviceCaps(appContext)
        val preferHevcFallback = !caps.displaySupportsDv ||
            (dvProfile == 7 && !caps.codecSupportsP7) ||
            (dvProfile == 8 && !caps.codecSupportsP8)
        if (!preferHevcFallback) return original

        // 电视不支持 DV 或芯片硬解不支持当前 DV Profile：优先走标准 HEVC 硬解器，保留原 DV 解码器作为末尾兜底，确保不断播。
        val hevcFallback = runCatching {
            mediaCodecSelector.getDecoderInfos(MimeTypes.VIDEO_H265, requiresSecureDecoder, false)
        }.getOrDefault(emptyList())
        if (hevcFallback.isEmpty()) return original

        val merged = ArrayList<MediaCodecInfo>(hevcFallback.size + original.size)
        val seen = HashSet<String>(hevcFallback.size + original.size)
        for (info in hevcFallback) {
            if (seen.add(info.name)) merged += info
        }
        for (info in original) {
            if (seen.add(info.name)) merged += info
        }
        Log.i(
            "FreedeskHdr",
            "dvCaps=${caps.summaryLabel()}; " +
                "dvProfile=$dvProfile codecs=${format.codecs.orEmpty()} -> prefer HEVC decoder=${hevcFallback.firstOrNull()?.name.orEmpty()}",
        )
        return merged
    }

    override fun getMediaFormat(
        format: Format,
        codecMimeType: String,
        codecMaxValues: CodecMaxValues,
        codecOperatingRate: Float,
        deviceNeedsNoPostProcessWorkaround: Boolean,
        tunnelingAudioSessionId: Int,
    ): MediaFormat {
        val mediaFormat = super.getMediaFormat(
            format,
            codecMimeType,
            codecMaxValues,
            codecOperatingRate,
            deviceNeedsNoPostProcessWorkaround,
            tunnelingAudioSessionId,
        )
        // Android 12+（API 31+）针对不支持 HDR 的纯 SDR 屏幕，请求标准 HDR10/HLG 硬件转 SDR（DV5 走 GPU 着色器，不走此分支）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val dvProfile = parseDolbyVisionProfile(format.sampleMimeType, format.codecs)
            val transfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE
            if (dvProfile != 5 && (transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG)) {
                val display = queryDisplayHdrSupport(appContext)
                val needsSdrToneMap = (transfer == C.COLOR_TRANSFER_ST2084 && !display.supportsHdr10) ||
                    (transfer == C.COLOR_TRANSFER_HLG && !display.supportsHlg)
                if (needsSdrToneMap) {
                    mediaFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                }
            }
        }
        return mediaFormat
    }
}

/**
 * 零第三方依赖 OpenGL ES 2.0 实时色彩校正视频视图（GLSurfaceView + SurfaceTexture）：
 * - 仅在检测到 DV Profile 5（非 DV 电视）或 HDR10/HLG（非 HDR 电视 / 强制校正）时激活；
 * - 普通 SDR 与电视原生支持的 HDR10/HLG 继续走原生 SurfaceView 零拷贝直通；
 * - GPU Fragment Shader 单 Pass 完成：
 *   * Mode 1（DV Profile 5）：逆 YCbCr(BT.2020/BT.709) 还原 (I, P, T) -> Ebner-Fairchild 逆矩阵 LMS' ->
 *     ST.2084 PQ EOTF -> LMS_c2(2% crosstalk) 逆矩阵 -> BT.2020->BT.709 -> ACES Filmic Tone-Map -> sRGB；
 *   * Mode 2（HDR10 PQ）：ST.2084 PQ EOTF -> BT.2020->BT.709 -> ACES Tone-Map -> sRGB；
 *   * Mode 3（HLG）：ARIB STD-B67 HLG 逆 OETF -> BT.2020->BT.709 -> ACES Tone-Map -> sRGB。
 */
internal class HdrColorCorrectingVideoView(context: Context) : GLSurfaceView(context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderer: ColorCorrectingRenderer
    @Volatile private var boundPlayer: Player? = null
    @Volatile private var activeSurface: Surface? = null

    init {
        setEGLContextClientVersion(2)
        preserveEGLContextOnPause = true
        renderer = ColorCorrectingRenderer(
            onSurfaceReady = { surface ->
                mainHandler.post {
                    val prev = activeSurface
                    activeSurface = surface
                    boundPlayer?.setVideoSurface(surface)
                    if (prev != null && prev !== surface) runCatching { prev.release() }
                }
            },
            requestDraw = { requestRender() },
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        isFocusable = false
    }

    fun attachPlayer(player: Player?) {
        if (boundPlayer === player) return
        val prev = boundPlayer
        boundPlayer = player
        val surf = activeSurface
        if (prev != null && surf != null) {
            runCatching { prev.clearVideoSurface(surf) }
        }
        if (player != null && surf != null && surf.isValid) {
            player.setVideoSurface(surf)
        }
    }

    fun updateConfig(
        transform: VideoColorTransform,
        aspectMode: PlaybackAspectMode,
        videoSize: VideoSize,
        colorSpace: Int,
        colorRange: Int,
    ) {
        renderer.updateConfig(transform, aspectMode, videoSize, colorSpace, colorRange)
        requestRender()
    }

    fun releaseResources() {
        val p = boundPlayer
        boundPlayer = null
        val surf = activeSurface
        activeSurface = null
        if (p != null && surf != null) {
            runCatching { p.clearVideoSurface(surf) }
        }
        queueEvent { renderer.releaseGl() }
        if (surf != null) {
            runCatching { surf.release() }
        }
    }

    override fun onDetachedFromWindow() {
        releaseResources()
        super.onDetachedFromWindow()
    }

    private class ColorCorrectingRenderer(
        private val onSurfaceReady: (Surface) -> Unit,
        private val requestDraw: () -> Unit,
    ) : Renderer, SurfaceTexture.OnFrameAvailableListener {

        private val frameAvailable = AtomicBoolean(false)
        private val stMatrix = FloatArray(16)
        private val vertexData: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                // x, y, u, v (TRIANGLE_STRIP)
                put(floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f,
                ))
                position(0)
            }

        @Volatile private var shaderMode = VideoColorTransform.DV_PROFILE5_TO_SDR.shaderMode
        @Volatile private var aspectMode = PlaybackAspectMode.FIT
        @Volatile private var videoWidth = 1920
        @Volatile private var videoHeight = 1080
        @Volatile private var pixelRatio = 1f
        @Volatile private var inputColorSpace = Format.NO_VALUE
        @Volatile private var inputColorRange = Format.NO_VALUE

        private var viewWidth = 1920
        private var viewHeight = 1080
        private var programId = 0
        private var oesTexId = 0
        private var surfaceTexture: SurfaceTexture? = null

        private var aPosLoc = -1
        private var aTexLoc = -1
        private var uStMatrixLoc = -1
        private var uScaleLoc = -1
        private var uModeLoc = -1
        private var uInputSpaceLoc = -1
        private var uInputRangeLoc = -1
        private var uDynamicExposureLoc = -1
        private var uBlackLiftLoc = -1
        private val toneMapController = DynamicToneMapController()

        fun updateConfig(
            transform: VideoColorTransform,
            aspect: PlaybackAspectMode,
            size: VideoSize,
            colorSpace: Int,
            colorRange: Int,
        ) {
            shaderMode = transform.shaderMode
            aspectMode = aspect
            if (size.width > 0 && size.height > 0) {
                videoWidth = size.width
                videoHeight = size.height
                pixelRatio = if (size.pixelWidthHeightRatio > 0f) size.pixelWidthHeightRatio else 1f
            }
            inputColorSpace = colorSpace
            inputColorRange = colorRange
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            programId = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            aPosLoc = GLES20.glGetAttribLocation(programId, "aPosition")
            aTexLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
            uStMatrixLoc = GLES20.glGetUniformLocation(programId, "uSTMatrix")
            uScaleLoc = GLES20.glGetUniformLocation(programId, "uScale")
            uModeLoc = GLES20.glGetUniformLocation(programId, "uMode")
            uInputSpaceLoc = GLES20.glGetUniformLocation(programId, "uInputSpace")
            uInputRangeLoc = GLES20.glGetUniformLocation(programId, "uInputRange")
            uDynamicExposureLoc = GLES20.glGetUniformLocation(programId, "uDynamicExposure")
            uBlackLiftLoc = GLES20.glGetUniformLocation(programId, "uBlackLift")
            toneMapController.reset()

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            oesTexId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            surfaceTexture?.release()
            val st = SurfaceTexture(oesTexId)
            st.setOnFrameAvailableListener(this)
            surfaceTexture = st
            onSurfaceReady(Surface(st))
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            viewWidth = width.coerceAtLeast(1)
            viewHeight = height.coerceAtLeast(1)
            GLES20.glViewport(0, 0, viewWidth, viewHeight)
        }

        override fun onFrameAvailable(st: SurfaceTexture?) {
            frameAvailable.set(true)
            requestDraw()
        }

        override fun onDrawFrame(gl: GL10?) {
            val st = surfaceTexture ?: return
            if (frameAvailable.compareAndSet(true, false)) {
                runCatching { st.updateTexImage() }
                st.getTransformMatrix(stMatrix)
            }
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (programId == 0) return

            val (scaleX, scaleY) = computeViewportScale()
            GLES20.glUseProgram(programId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

            GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
            GLES20.glUniform2f(uScaleLoc, scaleX, scaleY)
            GLES20.glUniform1i(uModeLoc, shaderMode)
            // 1 = 明确标记 BT.2020，0 = BT.709 / 未标定默认（Android 4K HEVC 默认按 BT.709 解 YUV）
            GLES20.glUniform1i(uInputSpaceLoc, if (inputColorSpace == C.COLOR_SPACE_BT2020) 1 else 0)
            // 1 = 明确标记 FULL，0 = LIMITED 或未标定默认（还原 GPU 对未标定 Full-Range DV5 的 Limited 拉伸）
            GLES20.glUniform1i(uInputRangeLoc, if (inputColorRange == C.COLOR_RANGE_FULL) 1 else 0)
            val (dynExposure, blackLift) = toneMapController.step(DvDynamicL1Bus.queue.latest())
            if (uDynamicExposureLoc >= 0) GLES20.glUniform1f(uDynamicExposureLoc, dynExposure)
            if (uBlackLiftLoc >= 0) GLES20.glUniform1f(uBlackLiftLoc, blackLift)

            vertexData.position(0)
            GLES20.glEnableVertexAttribArray(aPosLoc)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, vertexData)
            vertexData.position(2)
            GLES20.glEnableVertexAttribArray(aTexLoc)
            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, vertexData)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(aPosLoc)
            GLES20.glDisableVertexAttribArray(aTexLoc)
        }

        private fun computeViewportScale(): Pair<Float, Float> {
            val vw = viewWidth.toFloat()
            val vh = viewHeight.toFloat()
            val viewAspect = vw / vh
            val contentAspect = (videoWidth.toFloat() * pixelRatio / videoHeight.toFloat()).coerceIn(0.2f, 5f)
            return when (aspectMode) {
                PlaybackAspectMode.FILL -> 1f to 1f
                PlaybackAspectMode.ZOOM -> {
                    if (contentAspect > viewAspect) (contentAspect / viewAspect) to 1f
                    else 1f to (viewAspect / contentAspect)
                }
                PlaybackAspectMode.RATIO_16_9 -> fitAspect(16f / 9f, viewAspect)
                PlaybackAspectMode.RATIO_4_3 -> fitAspect(4f / 3f, viewAspect)
                PlaybackAspectMode.ORIGINAL -> {
                    val sx = (videoWidth.toFloat() / vw).coerceIn(0.1f, 1f)
                    val sy = (videoHeight.toFloat() / vh).coerceIn(0.1f, 1f)
                    sx to sy
                }
                PlaybackAspectMode.FIT -> fitAspect(contentAspect, viewAspect)
            }
        }

        private fun fitAspect(targetAspect: Float, viewAspect: Float): Pair<Float, Float> =
            if (targetAspect > viewAspect) 1f to (viewAspect / targetAspect)
            else (targetAspect / viewAspect) to 1f

        fun releaseGl() {
            runCatching { surfaceTexture?.release() }
            surfaceTexture = null
            if (oesTexId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                oesTexId = 0
            }
            if (programId != 0) {
                GLES20.glDeleteProgram(programId)
                programId = 0
            }
        }

        private fun buildProgram(vsSrc: String, fsSrc: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            return prog
        }

        private fun compileShader(type: Int, src: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, src)
            GLES20.glCompileShader(id)
            val status = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                Log.e("FreedeskHdr", "GL shader compile failed: ${GLES20.glGetShaderInfoLog(id)}")
            }
            return id
        }
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uSTMatrix;
            uniform vec2 uScale;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition * uScale, 0.0, 1.0);
                vTexCoord = (uSTMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;

            uniform samplerExternalOES sTexture;
            uniform int uMode;
            uniform int uInputSpace;
            uniform int uInputRange;
            uniform float uDynamicExposure;
            uniform float uBlackLift;
            varying vec2 vTexCoord;

            // SMPTE ST.2084 PQ EOTF: 非线性 PQ [0,1] -> 线性光 [0,1]（1.0 对应 10000 nits）
            vec3 pqEotf(vec3 x) {
                vec3 v = clamp(x, 0.0, 1.0);
                const float invM1 = 16384.0 / 2610.0;
                const float invM2 = 32.0 / 2523.0;
                const float c1 = 3424.0 / 4096.0;
                const float c2 = 2413.0 / 128.0;
                const float c3 = 2392.0 / 128.0;
                vec3 vp = pow(v, vec3(invM2));
                vec3 num = max(vp - vec3(c1), vec3(0.0));
                vec3 den = max(vec3(c2) - vec3(c3) * vp, vec3(1e-6));
                return pow(num / den, vec3(invM1));
            }

            // ARIB STD-B67 HLG 逆 OETF -> 线性相对场景光
            vec3 hlgInvOetf(vec3 e) {
                vec3 v = clamp(e, 0.0, 1.0);
                const float a = 0.17883277;
                const float b = 0.28466892;
                const float c = 0.55991073;
                vec3 low = (v * v) / 3.0;
                vec3 high = (exp((v - c) / a) + b) / 12.0;
                return mix(low, high, step(vec3(0.5), v));
            }

            // BT.2020 线性 RGB -> BT.709 线性 RGB（ITU-R BT.2087）
            vec3 bt2020ToBt709(vec3 rgb) {
                return vec3(
                     1.660491 * rgb.r - 0.587641 * rgb.g - 0.072850 * rgb.b,
                    -0.124550 * rgb.r + 1.132900 * rgb.g - 0.008349 * rgb.b,
                    -0.018151 * rgb.r - 0.100579 * rgb.g + 1.118730 * rgb.b
                );
            }

            // ACES Filmic 色调映射：将高动态线性光平滑压入 SDR [0,1]，保留暗部细节与高光层次
            vec3 acesToneMap(vec3 x) {
                vec3 v = max(x, vec3(0.0));
                const float a = 2.51;
                const float b = 0.03;
                const float c = 2.43;
                const float d = 0.59;
                const float e = 0.14;
                return clamp((v * (a * v + b)) / (v * (c * v + d) + e), 0.0, 1.0);
            }

            // 线性 BT.709 -> sRGB / Rec.709 显示伽马
            vec3 linearToSrgb(vec3 lin) {
                vec3 v = clamp(lin, 0.0, 1.0);
                vec3 low = v * 12.92;
                vec3 high = 1.055 * pow(v, vec3(1.0 / 2.4)) - 0.055;
                return mix(low, high, step(vec3(0.0031308), v));
            }

            // 从采样器输出的错误 RGB 反推出解码器原始 YCbCr 三个分量（Y in [0,1], Cb/Cr in [-0.5,0.5]）
            vec3 rgbToRawYCbCr(vec3 rgb) {
                if (uInputSpace == 0) {
                    // BT.709 逆矩阵
                    float y  =  0.212600 * rgb.r + 0.715200 * rgb.g + 0.072200 * rgb.b;
                    float cb = -0.114572 * rgb.r - 0.385428 * rgb.g + 0.500000 * rgb.b;
                    float cr =  0.500000 * rgb.r - 0.454153 * rgb.g - 0.045847 * rgb.b;
                    return vec3(y, cb, cr);
                } else {
                    // BT.2020 逆矩阵（Amlogic/Android DV5 常见 dataspace）
                    float y  =  0.262700 * rgb.r + 0.678000 * rgb.g + 0.059300 * rgb.b;
                    float cb = -0.139630 * rgb.r - 0.360370 * rgb.g + 0.500000 * rgb.b;
                    float cr =  0.500000 * rgb.r - 0.459786 * rgb.g - 0.040214 * rgb.b;
                    return vec3(y, cb, cr);
                }
            }

            void main() {
                vec3 sampled = texture2D(sTexture, vTexCoord).rgb;
                if (uMode == 0) {
                    gl_FragColor = vec4(sampled, 1.0);
                    return;
                }

                if (uMode == 1) {
                    // Mode 1: Dolby Vision Profile 5 (IPTPQc2) -> BT.709 SDR
                    // 1) 反推原始 (Y, Cb, Cr) 即 (I, P, T)
                    vec3 ycc = rgbToRawYCbCr(sampled);
                    float I = ycc.x;
                    float P = ycc.y;
                    float T = ycc.z;
                    // 若 GPU 按 Limited Range 解码了 Full-Range DV5，轻微还原至 [0,1] / [-0.5,0.5]
                    if (uInputRange == 0) {
                        I = clamp(I * (219.0 / 255.0) + (16.0 / 255.0), 0.0, 1.0);
                        P = P * (224.0 / 255.0);
                        T = T * (224.0 / 255.0);
                    }
                    // 2) Ebner-Fairchild IPT 逆矩阵 -> PQ 编码 LMS'
                    vec3 lmsPq = vec3(
                        I + 0.097569 * P + 0.205226 * T,
                        I - 0.113876 * P + 0.133217 * T,
                        I + 0.032615 * P - 0.676887 * T
                    );
                    // 3) ST.2084 PQ EOTF -> 线性 LMS_c2 (1.0 = 10000 nits)
                    vec3 lmsLin = pqEotf(lmsPq);
                    // 4) LMS_c2(2% crosstalk) 逆矩阵 -> 线性 BT.2020 -> 线性 BT.709
                    vec3 rgb2020 = vec3(
                         3.600234 * lmsLin.x - 2.653209 * lmsLin.y + 0.052975 * lmsLin.z,
                        -0.897570 * lmsLin.x + 2.123442 * lmsLin.y - 0.225872 * lmsLin.z,
                        -0.083337 * lmsLin.x - 0.091998 * lmsLin.y + 1.175335 * lmsLin.z
                    );
                    // 将 10000 nits 归一至动态 L1 参考白点（默认 26.0，高光细腻不过曝、暗场自适应保护）
                    vec3 rgb709 = bt2020ToBt709(max(rgb2020, vec3(0.0))) * uDynamicExposure + vec3(uBlackLift);
                    gl_FragColor = vec4(linearToSrgb(acesToneMap(rgb709)), 1.0);
                    return;
                }

                if (uMode == 2) {
                    // Mode 2: HDR10 / DV7 BL (ST.2084 PQ + BT.2020) -> BT.709 SDR（支持动态 L1 曝光自适应）
                    vec3 rgb2020 = pqEotf(sampled);
                    vec3 rgb709 = bt2020ToBt709(rgb2020) * uDynamicExposure + vec3(uBlackLift);
                    gl_FragColor = vec4(linearToSrgb(acesToneMap(rgb709)), 1.0);
                    return;
                }

                // Mode 3: HLG (ARIB STD-B67 + BT.2020) -> BT.709 SDR
                vec3 sceneLin = hlgInvOetf(sampled);
                float ys = 0.2627 * sceneLin.r + 0.6780 * sceneLin.g + 0.0593 * sceneLin.b;
                vec3 displayLin = sceneLin * pow(max(ys, 1e-6), 0.2);
                vec3 rgb709 = bt2020ToBt709(displayLin) * 2.2;
                gl_FragColor = vec4(linearToSrgb(acesToneMap(rgb709)), 1.0);
            }
        """
    }
}

package com.freedesk.tv

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File

internal fun ownedVideoFixture(context: Context, seconds: Int = 4): File {
    require(seconds in 1..120)
    val file=File(context.filesDir,"owned-startup-video.mp4")
    val width=320; val height=180; val frameBytes=width*height*3/2
    val encoder=MediaCodec.createEncoderByType("video/avc")
    val muxer=MediaMuxer(file.absolutePath,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    var started=false; var track=-1
    try {
        encoder.configure(MediaFormat.createVideoFormat("video/avc",width,height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE,240_000); setInteger(MediaFormat.KEY_FRAME_RATE,30); setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1)
        },null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start(); val info=MediaCodec.BufferInfo(); var frame=0; var inputDone=false; var outputDone=false
        val deadline=SystemClock.elapsedRealtime()+20_000+seconds*1000L
        while(!outputDone && SystemClock.elapsedRealtime()<deadline) {
            if(!inputDone) {
                val index=encoder.dequeueInputBuffer(10_000)
                if(index>=0) {
                    val buffer=encoder.getInputBuffer(index)!!.apply { clear() }
                    if(frame<seconds*30) {
                        buffer.put(ByteArray(width*height) { pixel -> (40+(pixel/width+frame*3)%160).toByte() })
                        buffer.put(ByteArray(width*height/4) { 100.toByte() }); buffer.put(ByteArray(width*height/4) { 160.toByte() })
                        encoder.queueInputBuffer(index,0,frameBytes,frame*1_000_000L/30,0); frame++
                    } else { encoder.queueInputBuffer(index,0,0,frame*1_000_000L/30,MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone=true }
                }
            }
            when(val index=encoder.dequeueOutputBuffer(info,10_000)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track=muxer.addTrack(encoder.outputFormat); muxer.start(); started=true }
                else -> if(index>=0) {
                    if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
                        check(started); val buffer=encoder.getOutputBuffer(index)!!.apply { position(info.offset); limit(info.offset+info.size) }
                        muxer.writeSampleData(track,buffer,info)
                    }
                    outputDone=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0
                    encoder.releaseOutputBuffer(index,false)
                }
            }
        }
        check(outputDone && started) { "Owned video encoding timed out" }
    } finally { encoder.release(); if(started) muxer.stop(); muxer.release() }
    check(file.length()>1000); return file
}

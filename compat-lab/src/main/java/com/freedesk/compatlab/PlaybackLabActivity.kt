package com.freedesk.compatlab

import android.app.Activity
import android.os.Bundle
import android.view.SurfaceView

/** Visible video surface for explicitly invoked research playback checks. No automatic source calls. */
class PlaybackLabActivity : Activity() {
    lateinit var video: SurfaceView
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        video = SurfaceView(this)
        setContentView(video)
    }
}

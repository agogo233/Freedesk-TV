package com.freedesk.tv

import android.content.Context
import android.view.LayoutInflater
import androidx.media3.ui.PlayerView

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun videoPlayerView(context: Context, compatibility: Boolean): PlayerView =
    if (compatibility) LayoutInflater.from(context).inflate(R.layout.player_texture, null, false) as PlayerView
    else PlayerView(context)

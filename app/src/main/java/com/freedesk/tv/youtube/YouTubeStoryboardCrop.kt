package com.freedesk.tv.youtube

import android.graphics.Bitmap
import coil.size.Size
import coil.transform.Transformation

internal class YouTubeStoryboardCrop(private val frame: TvStoryboardFrame) : Transformation {
    override val cacheKey = "youtube-grid-${frame.column}-${frame.row}-${frame.columns}-${frame.rows}"
    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val width = input.width / frame.columns; val height = input.height / frame.rows
        require(width > 0 && height > 0)
        return Bitmap.createBitmap(input, frame.column * width, frame.row * height, width, height)
    }
}

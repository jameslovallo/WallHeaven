package com.example.wallpaper

internal class WallpaperLoadRequestTracker {
    private var currentRequestId = 0L

    fun beginRequest(): Long = ++currentRequestId

    fun invalidate() {
        currentRequestId++
    }

    fun isCurrent(requestId: Long): Boolean = requestId == currentRequestId
}
package com.example.wallpaper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperLoadRequestTrackerTest {
    @Test
    fun `newer request makes older completion stale`() {
        val tracker = WallpaperLoadRequestTracker()
        val olderRequest = tracker.beginRequest()
        val newerRequest = tracker.beginRequest()

        assertFalse(tracker.isCurrent(olderRequest))
        assertTrue(tracker.isCurrent(newerRequest))
    }

    @Test
    fun `invalidating request prevents its late completion from applying`() {
        val tracker = WallpaperLoadRequestTracker()
        val request = tracker.beginRequest()

        tracker.invalidate()

        assertFalse(tracker.isCurrent(request))
    }
}
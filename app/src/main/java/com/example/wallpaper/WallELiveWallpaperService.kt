package com.example.wallpaper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import androidx.core.content.ContextCompat
import coil.Coil
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.example.WallEApplication
import com.example.data.local.CurrentWallpaperInfo
import com.example.data.model.ModeFilterSettings
import com.example.worker.WallpaperIntervalWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class WallELiveWallpaperService : WallpaperService() {

    companion object {
        private const val TAG = "WallELiveWallpaper"
        private const val LOAD_ATTEMPTS = 2
        private const val LOAD_RETRY_DELAY_MS = 1200L
    }

    override fun onCreateEngine(): Engine {
        return WallEEngine()
    }

    inner class WallEEngine : Engine() {
        private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        // Shared singleton so live-wallpaper decode reuses the app cache.
        private val imageLoader = Coil.imageLoader(this@WallELiveWallpaperService)
        private val preferences by lazy { (applicationContext as WallEApplication).preferences }
        private val repository by lazy { (applicationContext as WallEApplication).repository }

        private var currentBitmap: Bitmap? = null
        private var currentInfo: CurrentWallpaperInfo? = null
        private var wallpaperLoadJob: Job? = null
        private var pendingWallpaperInfo: CurrentWallpaperInfo? = null
        private val wallpaperLoadRequests = WallpaperLoadRequestTracker()
        private var isNsfwMode: Boolean = false
        private var activeFilters: ModeFilterSettings = ModeFilterSettings()

        // Fade transition state when wallpaper changes
        private var previousBitmap: Bitmap? = null
        private var previousOffset: Float = 0.5f
        private var fadeAnimStartTime = 0L
        private var isFadeAnimating = false
        private val fadeAnimDuration = 650L // Smooth, seamless crossfade
        // Decode at about screen resolution to lower memory use. Large source
        // images are downscaled by Coil instead of decoded at full size.
        private val decodeBoundPx: Int by lazy {
            val metrics = resources.displayMetrics
            val screenMax = maxOf(metrics.widthPixels, metrics.heightPixels)
            screenMax.coerceIn(2048, 3072)
        }

        // Double tap & long press gesture detection state
        private var lastTapTime = 0L
        private var lastTapX = 0f
        private var lastTapY = 0f
        private val doubleTapThreshold = 350L
        private val doubleTapDistance = 120f

        private var touchDownX = 0f
        private var touchDownY = 0f
        private var isLongPressFired = false
        private val longPressThreshold = 1100L
        private val longPressRunnable = Runnable {
            isLongPressFired = true
            handleLongPress(touchDownX, touchDownY)
        }

        // Action feedback animation state (Skip)
        private var feedbackAnimStartTime = 0L
        private var feedbackAnimX = 0f
        private var feedbackAnimY = 0f
        private var feedbackIconType = WallpaperRenderHelper.FeedbackIconType.SKIP
        private var isFeedbackAnimating = false
        private val feedbackAnimDuration = 800L
        private val animHandler = Handler(Looper.getMainLooper())
        private val animRunnable = object : Runnable {
            override fun run() {
                var shouldContinue = false
                val now = SystemClock.uptimeMillis()

                if (isFadeAnimating) {
                    val elapsed = now - fadeAnimStartTime
                    if (elapsed >= fadeAnimDuration) {
                        isFadeAnimating = false
                        previousBitmap?.takeIf { it !== currentBitmap }?.recycle()
                        previousBitmap = null
                    } else {
                        shouldContinue = true
                    }
                }

                if (isFeedbackAnimating) {
                    val elapsed = now - feedbackAnimStartTime
                    if (elapsed >= feedbackAnimDuration) {
                        isFeedbackAnimating = false
                    } else {
                        shouldContinue = true
                    }
                }

                drawFrame()

                if (shouldContinue) {
                    animHandler.postDelayed(this, 16)
                }
            }
        }

        private val updateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                reloadWallpaperAndRedraw()
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder?) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)

            val filter = IntentFilter("com.example.walle.ACTION_WALLPAPER_UPDATED")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(updateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(updateReceiver, filter)
            }

            observePreferences()
        }

        override fun onDestroy() {
            super.onDestroy()
            isFeedbackAnimating = false
            isFadeAnimating = false
            animHandler.removeCallbacks(animRunnable)
            animHandler.removeCallbacks(longPressRunnable)
            try {
                unregisterReceiver(updateReceiver)
            } catch (e: Exception) {
                // Ignore
            }
            cancelPendingWallpaperLoad()
            serviceScope.cancel()
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            if (visible) {
                reloadWallpaperAndRedraw()
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder?, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            drawFrame()
        }

        override fun onSurfaceRedrawNeeded(holder: SurfaceHolder?) {
            super.onSurfaceRedrawNeeded(holder)
            drawFrame()
        }

        private fun observePreferences() {
            serviceScope.launch {
                combine(
                    preferences.isNsfwModeFlow,
                    preferences.sfwFilterFlow,
                    preferences.nsfwFilterFlow
                ) { nsfw, sfwFilter, nsfwFilter ->
                    nsfw to (if (nsfw) nsfwFilter else sfwFilter)
                }.collect { (nsfw, filters) ->
                    isNsfwMode = nsfw
                    activeFilters = filters
                    drawFrame()
                }
            }
            serviceScope.launch {
                preferences.currentWallpaperFlow.collect { info ->
                    loadAndTransitionToWallpaper(info)
                }
            }
        }

        private fun reloadWallpaperAndRedraw() {
            serviceScope.launch {
                val info = preferences.currentWallpaperFlow.first()
                val nsfw = preferences.isNsfwModeFlow.first()
                isNsfwMode = nsfw
                activeFilters = if (nsfw) preferences.nsfwFilterFlow.first() else preferences.sfwFilterFlow.first()
                loadAndTransitionToWallpaper(info)
            }
        }

        private fun loadAndTransitionToWallpaper(newInfo: CurrentWallpaperInfo) {
            if (newInfo.url.isBlank()) {
                cancelPendingWallpaperLoad()
                drawFrame()
                return
            }

            // If the displayed image is still selected, update its offset without reloading it.
            if (currentInfo?.id == newInfo.id && currentInfo?.url == newInfo.url && currentBitmap != null) {
                cancelPendingWallpaperLoad()
                currentInfo = newInfo
                // Always redraw so a re-shown surface never stays blank or stale.
                drawFrame()
                return
            }

            // Reuse a slow in-flight decode when only the pending image's metadata or offset changed.
            if (
                pendingWallpaperInfo?.id == newInfo.id &&
                pendingWallpaperInfo?.url == newInfo.url &&
                wallpaperLoadJob?.isActive == true
            ) {
                pendingWallpaperInfo = newInfo
                return
            }

            cancelPendingWallpaperLoad()
            val requestId = wallpaperLoadRequests.beginRequest()
            pendingWallpaperInfo = newInfo
            val loadJob = serviceScope.launch(start = CoroutineStart.LAZY) {
                try {
                    // Pre-load the next image completely into memory before changing the position offset or image.
                    // Try each fallback source (local file, then URL, then thumbnail) with retries.
                    val nextBmp = loadWallpaperBitmap(newInfo, requestId)
                    if (nextBmp != null) {
                        withContext(Dispatchers.Main) {
                            if (!wallpaperLoadRequests.isCurrent(requestId)) {
                                if (nextBmp !== currentBitmap && nextBmp !== previousBitmap) {
                                    nextBmp.recycle()
                                }
                                return@withContext
                            }
                            val loadedInfo = pendingWallpaperInfo ?: newInfo
                            val oldBmp = currentBitmap

                            if (oldBmp != null) {
                                // Seamless crossfade transition between wallpapers
                                previousBitmap?.takeIf { it !== oldBmp && it !== nextBmp }?.recycle()
                                previousBitmap = oldBmp
                                previousOffset = currentInfo?.horizontalOffset ?: 0.5f
                                currentBitmap = nextBmp
                                currentInfo = loadedInfo
                                fadeAnimStartTime = SystemClock.uptimeMillis()
                                isFadeAnimating = true
                                animHandler.removeCallbacks(animRunnable)
                                animHandler.post(animRunnable)
                            } else {
                                currentBitmap = nextBmp
                                currentInfo = loadedInfo
                                drawFrame()
                            }
                        }
                    } else {
                        Log.w(TAG, "Could not load wallpaper image for ${newInfo.id}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: OutOfMemoryError) {
                    Log.e(TAG, "Out of memory while loading wallpaper: ${newInfo.url}", e)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to preload bitmap: ${newInfo.url}", e)
                } finally {
                    if (wallpaperLoadRequests.isCurrent(requestId)) {
                        pendingWallpaperInfo = null
                        wallpaperLoadJob = null
                    }
                }
            }
            wallpaperLoadJob = loadJob
            loadJob.start()
        }

        /**
         * Local files are tried first so favorites work offline. Remote
         * sources come next, and the thumbnail is the last fallback.
         */
        private fun buildLoadSources(info: CurrentWallpaperInfo): List<String> {
            val sources = listOf(info.url, info.thumbUrl)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
            val (local, remote) = sources.partition {
                it.startsWith("content://") || it.startsWith("file://")
            }
            return local + remote
        }

        private suspend fun loadWallpaperBitmap(
            info: CurrentWallpaperInfo,
            requestId: Long
        ): Bitmap? {
            for (source in buildLoadSources(info)) {
                for (attempt in 0 until LOAD_ATTEMPTS) {
                    if (!wallpaperLoadRequests.isCurrent(requestId)) return null
                    try {
                        val request = ImageRequest.Builder(this@WallELiveWallpaperService)
                            .data(source)
                            .size(decodeBoundPx, decodeBoundPx)
                            .allowHardware(false)
                            .build()
                        val drawable = (imageLoader.execute(request) as? SuccessResult)?.drawable
                        val bitmap = (drawable as? BitmapDrawable)?.bitmap
                        if (bitmap != null && !bitmap.isRecycled) return bitmap
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: OutOfMemoryError) {
                        Log.e(TAG, "Out of memory loading wallpaper source: $source", e)
                    } catch (e: Exception) {
                        Log.w(TAG, "Load attempt ${attempt + 1} failed for $source: ${e.message}")
                    }
                    if (attempt < LOAD_ATTEMPTS - 1) {
                        delay(LOAD_RETRY_DELAY_MS * (attempt + 1))
                    }
                }
            }
            return null
        }

        private fun cancelPendingWallpaperLoad() {
            wallpaperLoadRequests.invalidate()
            wallpaperLoadJob?.cancel()
            wallpaperLoadJob = null
            pendingWallpaperInfo = null
        }

        override fun onTouchEvent(event: MotionEvent?) {
            super.onTouchEvent(event)
            if (event == null) return

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = event.x
                    touchDownY = event.y
                    isLongPressFired = false
                    animHandler.removeCallbacks(longPressRunnable)
                    animHandler.postDelayed(longPressRunnable, longPressThreshold)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(event.x - touchDownX)
                    val dy = abs(event.y - touchDownY)
                    if (dx > 45f || dy > 45f) {
                        animHandler.removeCallbacks(longPressRunnable)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    animHandler.removeCallbacks(longPressRunnable)
                    if (!isLongPressFired) {
                        val now = SystemClock.uptimeMillis()
                        val dx = abs(event.x - lastTapX)
                        val dy = abs(event.y - lastTapY)

                        if (now - lastTapTime <= doubleTapThreshold && dx <= doubleTapDistance && dy <= doubleTapDistance) {
                            // Double tap triggered: skip to next favorite wallpaper and reset timer
                            handleDoubleTap(event.x, event.y)
                            lastTapTime = 0L
                        } else {
                            lastTapTime = now
                            lastTapX = event.x
                            lastTapY = event.y
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    animHandler.removeCallbacks(longPressRunnable)
                }
            }
        }

        private fun handleDoubleTap(x: Float, y: Float) {
            serviceScope.launch {
                // Toggle the synchronized play/pause state. This keeps the
                // homescreen double tap, the settings "Automatic Schedule"
                // switch, and the now-playing play/pause button in sync.
                val currentlyPaused = preferences.isSlideshowPausedFlow.first()
                val nextPaused = !currentlyPaused
                preferences.setSlideshowPaused(nextPaused)

                if (!nextPaused) {
                    // Resuming: skip to next favorite wallpaper and reset timer
                    repository.applyNextScheduledFavoriteWallpaper()
                    val interval = preferences.intervalMinutesFlow.first().coerceAtLeast(1)
                    WallpaperIntervalWorker.scheduleNext(this@WallELiveWallpaperService, interval)
                } else {
                    // Pausing: cancel scheduled advance
                    WallpaperIntervalWorker.cancel(this@WallELiveWallpaperService)
                }

                // Show skip/pause/resume icon where user tapped
                withContext(Dispatchers.Main) {
                    feedbackIconType = if (nextPaused) WallpaperRenderHelper.FeedbackIconType.PAUSE else WallpaperRenderHelper.FeedbackIconType.RESUME
                    feedbackAnimX = x
                    feedbackAnimY = y
                    feedbackAnimStartTime = SystemClock.uptimeMillis()
                    isFeedbackAnimating = true
                    animHandler.removeCallbacks(animRunnable)
                    animHandler.post(animRunnable)
                }
            }
        }

        /**
         * Holding an empty space opens the app and moves directly to the current image / now playing view.
         * The pause/play interaction on hold is removed as requested.
         */
        private fun handleLongPress(x: Float, y: Float) {
            try {
                val launchIntent = Intent(this@WallELiveWallpaperService, com.example.MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra("open_now_playing", true)
                }
                startActivity(launchIntent)
            } catch (e: Exception) {
                Log.e("WallELiveWallpaper", "Error launching app from long press", e)
            }
        }

        private fun drawFrame() {
            val holder = surfaceHolder ?: return
            var canvas: Canvas? = null
            try {
                canvas = holder.lockCanvas()
                if (canvas != null) {
                    val surfaceFrame = holder.surfaceFrame
                    val width = surfaceFrame.width()
                    val height = surfaceFrame.height()

                    val bmp = currentBitmap
                    if (bmp != null) {
                        val offset = currentInfo?.horizontalOffset ?: 0.5f

                        if (isFadeAnimating) {
                            val elapsed = SystemClock.uptimeMillis() - fadeAnimStartTime
                            val progress = (elapsed.toFloat() / fadeAnimDuration.toFloat()).coerceIn(0f, 1f)
                            WallpaperRenderHelper.renderWallpaperFadeTransitionToCanvas(
                                canvas = canvas,
                                oldBitmap = previousBitmap,
                                oldOffset = previousOffset,
                                newBitmap = bmp,
                                newOffset = offset,
                                screenWidth = width,
                                screenHeight = height,
                                progress = progress,
                                filters = activeFilters
                            )
                        } else {
                            WallpaperRenderHelper.renderWallpaperToCanvas(
                                canvas = canvas,
                                bitmap = bmp,
                                screenWidth = width,
                                screenHeight = height,
                                horizontalOffset = offset,
                                filters = activeFilters
                            )
                        }
                    } else {
                        // Minimalist background if no wallpaper yet
                        canvas.drawColor(Color.parseColor("#121316"))
                    }

                    // Render action feedback animation (Skip) if active
                    if (isFeedbackAnimating) {
                        val elapsed = SystemClock.uptimeMillis() - feedbackAnimStartTime
                        val progress = (elapsed.toFloat() / feedbackAnimDuration.toFloat()).coerceIn(0f, 1f)
                        WallpaperRenderHelper.drawFeedbackIcon(
                            canvas = canvas,
                            x = feedbackAnimX,
                            y = feedbackAnimY,
                            type = feedbackIconType,
                            progress = progress
                        )
                    }
                }
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "Out of memory drawing frame", e)
            } catch (e: Exception) {
                Log.e(TAG, "Error drawing frame", e)
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas)
                    } catch (e: Exception) {
                        // Surface was destroyed
                    }
                }
            }
        }
    }
}

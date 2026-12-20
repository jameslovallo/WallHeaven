package com.example.data.repository

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.util.Log
import coil.Coil
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.example.data.api.NetworkClient
import com.example.data.local.AppDatabase
import com.example.data.local.AppPreferences
import com.example.data.local.CurrentWallpaperInfo
import com.example.data.local.FavoriteWallpaper
import com.example.data.model.WallhavenSearchResult
import com.example.data.model.Wallpaper
import com.example.domain.facedetection.FaceDetectorHelper
import com.example.util.FolderUtils
import com.example.util.ThumbnailCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class WallpaperRepository(
    private val context: Context,
    database: AppDatabase,
    private val preferences: AppPreferences
) {
    private val apiService = NetworkClient.apiService
    private val favoriteDao = database.favoriteDao()
    private val imageLoader = Coil.imageLoader(context)
    private val thumbnailCache = ThumbnailCache(context, imageLoader)
    private val memoryOffsetCache = ConcurrentHashMap<String, Float>()
    private val folderSyncManager = FolderSyncManager(context, favoriteDao, preferences)
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initialFetchMutex = Mutex()

    companion object {
        private const val TAG = "WallpaperRepo"
        private const val INITIAL_LOAD_ATTEMPTS = 3
        private const val INITIAL_LOAD_RETRY_DELAY_MS = 2000L

        fun buildWallhavenQuery(query: String?): String? {
            if (query.isNullOrBlank()) return null
            val trimmed = query.trim()
            if (trimmed.startsWith("like:", ignoreCase = true)) {
                val targetId = trimmed.substringAfter("like:").trim()
                return if (targetId.isNotBlank()) "like:$targetId" else null
            }
            return buildWallhavenQuery(trimmed.split(',', ' '))
        }

        fun buildWallhavenQuery(terms: List<String>): String? {
            val cleaned = terms
                .flatMap { it.split(',', ' ') }
                .map { it.trim().trimStart('+', '-').lowercase() }
                .filter { it.isNotBlank() && it != "all" }
                .distinct()
            return if (cleaned.isEmpty()) null else cleaned.joinToString(" ")
        }

        fun normalizeWallpaperId(raw: String): String = FolderSyncManager.normalizeWallpaperId(raw)

        fun extractWallhavenId(raw: String): String = FolderSyncManager.normalizeWallpaperId(raw)

        fun extractOffsetFromJson(item: Any?): Float? = FolderSyncManager.extractOffsetFromJson(item)

        fun parseIndexJsonText(
            jsonString: String,
            targetMap: MutableMap<String, FolderSyncManager.IndexedWallpaperEntry>,
            onRootObject: ((JSONObject) -> Unit)? = null
        ) = FolderSyncManager.parseIndexJsonText(jsonString, targetMap, onRootObject)
    }

    val isNsfwMode: Flow<Boolean> = preferences.isNsfwModeFlow
    val currentWallpaper: Flow<CurrentWallpaperInfo> = preferences.currentWallpaperFlow
    val apiKey: Flow<String> = preferences.apiKeyFlow
    val intervalMinutes: Flow<Int> = preferences.intervalMinutesFlow
    val sfwFilters = preferences.sfwFilterFlow
    val nsfwFilters = preferences.nsfwFilterFlow
    val localFolderUri = preferences.localFolderUriFlow

    fun getCachedOffset(id: String): Float? =
        id.takeIf { it.isNotBlank() }?.let { memoryOffsetCache[it] }

    fun setCachedOffset(id: String, offset: Float) {
        if (id.isNotBlank()) {
            memoryOffsetCache[id] = offset.coerceIn(0f, 1f)
        }
    }

    /**
     * Stored offset: session cache > DB row > 0.5f. Never runs face detection.
     */
    suspend fun getStoredOffset(id: String): Float {
        getCachedOffset(id)?.let { return it }
        if (id.isNotBlank()) {
            val fav = favoriteDao.getFavoriteById(id)
            if (fav != null && fav.horizontalOffset in 0f..1f) {
                setCachedOffset(id, fav.horizontalOffset)
                return fav.horizontalOffset
            }
        }
        return 0.5f
    }

    /**
     * Face detection entry point for the Discover grid (non-favorites only).
     */
    suspend fun lazyDetectOffset(id: String, thumbUrlOrSource: String): Float = withContext(Dispatchers.IO) {
        if (favoriteDao.isFavoriteDirect(id)) return@withContext getStoredOffset(id)
        getCachedOffset(id)?.let { return@withContext it }
        val detected = detectFaceOffset(thumbUrlOrSource)
        if (id.isNotBlank()) setCachedOffset(id, detected)
        detected
    }

    fun getFavorites(isNsfw: Boolean): Flow<List<FavoriteWallpaper>> =
        favoriteDao.getFavoritesByPurities(puritiesForMode(isNsfw))

    /**
     * Synchronous lookup for an already-generated local thumbnail. Used as the
     * initial value in the favorites grid so cached cards render without a flash.
     */
    fun cachedFavoriteThumbnailSource(favorite: FavoriteWallpaper): String? {
        val source = localContentSource(favorite) ?: return null
        return thumbnailCache.cachedFile(favorite.id, source)
            ?.let { Uri.fromFile(it).toString() }
    }

    /**
     * Generates (or returns) the local thumbnail for a SAF-backed favorite.
     * Returns null for remote favorites, which should keep using their own thumb URL.
     */
    suspend fun prepareFavoriteThumbnailSource(favorite: FavoriteWallpaper): String? {
        val source = localContentSource(favorite) ?: return null
        return thumbnailCache.get(favorite.id, source)
            ?.let { Uri.fromFile(it).toString() }
    }

    private fun localContentSource(favorite: FavoriteWallpaper): String? {
        favorite.localFilePath
            ?.takeIf { it.startsWith("content://") }
            ?.let { return it }
        // Re-added current wallpapers can carry a SAF URI in thumbUrl without
        // a localFilePath yet; cache those the same way.
        return favorite.thumbUrl.takeIf { it.startsWith("content://") }
    }

    /**
     * Picks the best readable source for a favorite. A local copy is used
     * first so the live wallpaper works offline. If the local copy is gone,
     * fall back to the stored URL and then the thumbnail.
     */
    private fun resolveFavoriteLoadSource(fav: FavoriteWallpaper): String {
        readableLocalUri(fav.localFilePath)?.let { return it }
        readableLocalUri(fav.thumbUrl)?.let { return it }
        return fav.url.ifBlank { fav.thumbUrl }
    }

    private fun readableLocalUri(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isBlank()) return null
        if (value.startsWith("content://")) {
            return try {
                context.contentResolver.openFileDescriptor(Uri.parse(value), "r")?.use { value }
            } catch (e: Exception) {
                Log.w(TAG, "Local favorite file is not readable: $value", e)
                null
            }
        }
        if (value.startsWith("file://")) {
            val path = Uri.parse(value).path
            if (path != null && File(path).exists()) return value
        }
        return null
    }

    fun getOppositeModeFavoritesCount(isNsfw: Boolean): Flow<Int> =
        favoriteDao.getFavoritesCountByPurities(puritiesForMode(!isNsfw))

    fun canReadFolder(uriString: String): Boolean = FolderUtils.canReadFolder(context, uriString)

    fun isFavorite(id: String): Flow<Boolean> = favoriteDao.isFavorite(id)

    suspend fun toggleFavorite(
        id: String,
        url: String,
        thumbUrl: String,
        purity: String,
        category: String,
        cropOffset: Float,
        tags: List<String> = emptyList()
    ): Boolean = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext false
        if (favoriteDao.isFavoriteDirect(id)) {
            deleteFavorite(id)
            false
        } else {
            val effectiveOffset = getCachedOffset(id) ?: cropOffset.takeIf { it in 0f..1f } ?: 0.5f
            setCachedOffset(id, effectiveOffset)
            val fav = FavoriteWallpaper(
                id = id,
                url = url,
                thumbUrl = thumbUrl.ifBlank { url },
                purity = purity,
                category = category,
                horizontalOffset = effectiveOffset,
                addedTimestamp = System.currentTimeMillis(),
                tags = tags.joinToString(",")
            )
            favoriteDao.insertFavorite(fav)
            folderSyncManager.saveWallpaperToLocalFolder(fav)
            true
        }
    }

    suspend fun deleteFavorite(id: String) = withContext(Dispatchers.IO) {
        if (id.isBlank()) return@withContext
        try {
            favoriteDao.deleteById(id)
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting $id from DB", e)
        }
        memoryOffsetCache.remove(id)

        repoScope.launch {
            try {
                if (preferences.currentWallpaperFlow.first().id == id) {
                    val next = applyNextScheduledFavoriteWallpaper()
                    if (next.isFailure) {
                        fetchAndApplyNextWallpaper()
                    }
                }
                folderSyncManager.deleteFavoriteFiles(id)
            } catch (e: Exception) {
                Log.e(TAG, "Error in async cleanup for deleted favorite $id", e)
            }
        }
    }

    suspend fun updateCropOffset(id: String, offset: Float) = withContext(Dispatchers.IO) {
        val clamped = offset.coerceIn(0f, 1f)
        setCachedOffset(id, clamped)
        if (preferences.currentWallpaperFlow.first().id == id) {
            preferences.updateCurrentWallpaperOffset(clamped)
        }
        if (favoriteDao.isFavoriteDirect(id)) {
            favoriteDao.updateCropOffset(id, clamped)
            folderSyncManager.updateIndexOnOffsetChange()
        }
    }

    suspend fun applyFavorite(fav: FavoriteWallpaper) = withContext(Dispatchers.IO) {
        val finalOffset = fav.horizontalOffset.takeIf { it in 0f..1f } ?: getStoredOffset(fav.id)
        setCachedOffset(fav.id, finalOffset)
        if (fav.horizontalOffset != finalOffset) {
            favoriteDao.updateCropOffset(fav.id, finalOffset)
        }
        val favTags = parseTags(fav.tags)
        preferences.setCurrentWallpaper(
            id = fav.id,
            url = resolveFavoriteLoadSource(fav),
            thumbUrl = fav.thumbUrl,
            purity = fav.purity,
            category = fav.category,
            offset = finalOffset,
            tags = favTags
        )
        notifyWallpaperChanged()
    }

    suspend fun applyNextScheduledFavoriteWallpaper(): Result<Wallpaper> = withContext(Dispatchers.IO) {
        try {
            val isNsfw = preferences.isNsfwModeFlow.first()
            val favorites = favoriteDao.getFavoritesByPuritiesDirect(puritiesForMode(isNsfw))
            if (favorites.isEmpty()) {
                return@withContext Result.failure(Exception("No favorites saved to cycle through"))
            }
            val currentId = preferences.currentWallpaperFlow.first().id
            val candidate = favorites.filter { it.id != currentId }.randomOrNull() ?: favorites.random()
            applyFavorite(candidate)
            Result.success(candidate.toWallpaper())
        } catch (e: Exception) {
            Log.e(TAG, "Error applying next scheduled favorite", e)
            Result.failure(e)
        }
    }

    suspend fun applyPreviousScheduledFavoriteWallpaper(): Result<Wallpaper> = withContext(Dispatchers.IO) {
        try {
            val isNsfw = preferences.isNsfwModeFlow.first()
            val favorites = favoriteDao.getFavoritesByPuritiesDirect(puritiesForMode(isNsfw))
            if (favorites.isEmpty()) {
                return@withContext Result.failure(Exception("No favorites saved to cycle through"))
            }
            val currentId = preferences.currentWallpaperFlow.first().id
            val currentIndex = favorites.indexOfFirst { it.id == currentId }
            val prevIndex = if (currentIndex != -1) {
                (currentIndex - 1 + favorites.size) % favorites.size
            } else {
                favorites.size - 1
            }
            val candidate = favorites[prevIndex]
            applyFavorite(candidate)
            Result.success(candidate.toWallpaper())
        } catch (e: Exception) {
            Log.e(TAG, "Error applying previous scheduled favorite", e)
            Result.failure(e)
        }
    }

    suspend fun switchModeAndApply(nextMode: Boolean) = withContext(Dispatchers.IO) {
        preferences.setNsfwMode(nextMode)
        if (applyNextScheduledFavoriteWallpaper().isFailure) {
            fetchAndApplyNextWallpaper()
        }
    }

    /**
     * Ensures an initial wallpaper is applied exactly once on fresh install,
     * even if invoked from both Application and ViewModel startup paths.
     * Retries with a short backoff so a temporary network failure does not
     * leave the live wallpaper empty.
     */
    suspend fun ensureInitialWallpaperLoaded() = withContext(Dispatchers.IO) {
        initialFetchMutex.withLock {
            if (preferences.currentWallpaperFlow.first().url.isNotBlank()) return@withLock
            val isNsfw = preferences.isNsfwModeFlow.first()
            val targetTag = if (isNsfw) "model" else "nature"
            repeat(INITIAL_LOAD_ATTEMPTS) { attempt ->
                fetchAndApplyInitialWallpaper(isNsfw, targetTag)
                if (preferences.currentWallpaperFlow.first().url.isNotBlank()) return@withLock
                if (attempt < INITIAL_LOAD_ATTEMPTS - 1) {
                    delay(INITIAL_LOAD_RETRY_DELAY_MS * (attempt + 1))
                }
            }
        }
    }

    suspend fun searchWallpapersPaged(
        query: String?,
        category: String,
        purity: String,
        isNsfwMode: Boolean,
        page: Int = 1
    ): Result<WallhavenSearchResult> = withContext(Dispatchers.IO) {
        val apiKey = preferences.apiKeyFlow.first().takeIf { it.isNotBlank() }
        val categoriesCode = categoriesCodeFor(category)
        val purityCode = purityCodeFor(isNsfwMode, purity, apiKey)
        val wallhavenQuery = resolveQueryString(query, apiKey)

        try {
            val sortingMode = if (wallhavenQuery.isNullOrBlank()) "toplist" else "relevance"
            val response = try {
                apiService.searchWallpapers(
                    query = wallhavenQuery,
                    categories = categoriesCode,
                    purity = purityCode,
                    sorting = sortingMode,
                    order = "desc",
                    page = page,
                    apiKey = apiKey
                )
            } catch (e: Exception) {
                if (apiKey != null) {
                    apiService.searchWallpapers(
                        query = wallhavenQuery,
                        categories = categoriesCode,
                        purity = "100",
                        sorting = sortingMode,
                        order = "desc",
                        page = page,
                        apiKey = null
                    )
                } else {
                    throw e
                }
            }

            val meta = response.meta
            val favoriteOffsets = favoriteDao.getAllFavoritesDirect().associate { it.id to it.horizontalOffset }
            val wallpapers = response.data.map { item ->
                val fullUrl = item.path.ifBlank { item.url }
                val thumb = item.thumbs?.large ?: item.thumbs?.original ?: item.thumbs?.small ?: fullUrl
                val offset = getCachedOffset(item.id)
                    ?: favoriteOffsets[item.id]?.takeIf { it in 0f..1f }
                    ?: 0.5f
                Wallpaper(
                    id = item.id,
                    fullUrl = fullUrl,
                    thumbUrl = thumb,
                    purity = item.purity,
                    category = item.category,
                    resolution = item.resolution,
                    horizontalOffset = offset,
                    isFavorite = item.id in favoriteOffsets,
                    tags = item.tags?.map { it.name } ?: emptyList()
                )
            }

            Result.success(
                WallhavenSearchResult(
                    wallpapers = wallpapers,
                    currentPage = meta?.currentPage ?: page,
                    lastPage = meta?.lastPage ?: page,
                    total = meta?.total ?: response.data.size
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error searching wallpapers paged", e)
            Result.failure(e)
        }
    }

    suspend fun fetchAndApplyNextWallpaper(): Result<Wallpaper> = withContext(Dispatchers.IO) {
        try {
            val isNsfw = preferences.isNsfwModeFlow.first()
            val tags = if (isNsfw) preferences.activeNsfwTagsFlow.first() else preferences.activeSfwTagsFlow.first()
            val existingIds = favoriteDao.getAllFavoriteIds().toSet()

            var candidate: Wallpaper? = null
            if (tags.isEmpty()) {
                val randomFav = favoriteDao.getRandomFavorite(puritiesForMode(isNsfw))
                if (randomFav != null) {
                    val finalOffset = randomFav.horizontalOffset.takeIf { it in 0f..1f } ?: getStoredOffset(randomFav.id)
                    if (randomFav.horizontalOffset !in 0f..1f) {
                        favoriteDao.updateCropOffset(randomFav.id, finalOffset)
                    }
                    candidate = randomFav.toWallpaper(overrideOffset = finalOffset)
                }
            }

            if (candidate == null) {
                candidate = fetchFromWallhaven(isNsfw, tags, existingIds)?.let { fetched ->
                    fetched.copy(horizontalOffset = getCachedOffset(fetched.id) ?: 0.5f)
                }
            }

            if (candidate != null) {
                applyWallpaperToPrefs(candidate)
                Result.success(candidate)
            } else {
                Result.failure(Exception("No wallpapers found"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching wallpaper", e)
            Result.failure(e)
        }
    }

    suspend fun fetchAndApplyInitialWallpaper(isNsfw: Boolean, initialTag: String): Result<Wallpaper> =
        withContext(Dispatchers.IO) {
            try {
                val existingIds = favoriteDao.getAllFavoriteIds().toSet()
                val fetched = fetchFromWallhaven(isNsfw, setOf(initialTag), existingIds)
                if (fetched != null) {
                    val finalWallpaper = fetched.copy(horizontalOffset = getCachedOffset(fetched.id) ?: 0.5f)
                    applyWallpaperToPrefs(finalWallpaper)
                    Result.success(finalWallpaper)
                } else {
                    fetchAndApplyNextWallpaper()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error fetching initial wallpaper", e)
                fetchAndApplyNextWallpaper()
            }
        }

    private suspend fun fetchFromWallhaven(
        isNsfw: Boolean,
        tags: Set<String>,
        existingIds: Set<String>
    ): Wallpaper? {
        val apiKey = preferences.apiKeyFlow.first().takeIf { it.isNotBlank() }
        val categorySelection = if (isNsfw) preferences.nsfwCategoryFlow.first() else preferences.sfwCategoryFlow.first()
        val nsfwPuritySelection = preferences.nsfwPurityFlow.first()
        val targetTags = tags.ifEmpty { setOf(if (isNsfw) "model" else "nature") }.toList()
        val wallhavenQuery = buildWallhavenQuery(targetTags)

        val response = try {
            apiService.searchWallpapers(
                query = wallhavenQuery,
                categories = categoriesCodeFor(categorySelection),
                purity = purityCodeFor(isNsfw, nsfwPuritySelection, apiKey),
                sorting = "relevance",
                order = "desc",
                apiKey = apiKey
            )
        } catch (e: Exception) {
            Log.e(TAG, "Wallhaven search failed for '$wallhavenQuery': ${e.message}", e)
            return null
        }

        val item = response.data.filter { it.id !in existingIds }.randomOrNull()
            ?: response.data.randomOrNull()
            ?: return null

        val fullUrl = item.path.ifBlank { item.url }
        val thumb = item.thumbs?.large ?: item.thumbs?.original ?: item.thumbs?.small ?: fullUrl
        val directTags = item.tags?.map { it.name }.orEmpty()

        imageLoader.enqueue(ImageRequest.Builder(context).data(fullUrl).build())

        return Wallpaper(
            id = item.id,
            fullUrl = fullUrl,
            thumbUrl = thumb,
            purity = item.purity,
            category = item.category,
            resolution = item.resolution,
            horizontalOffset = 0.5f,
            isFavorite = false,
            tags = directTags.ifEmpty { targetTags }
        )
    }

    suspend fun detectFaceOffset(imageSource: String): Float = withContext(Dispatchers.IO) {
        if (imageSource.isBlank()) return@withContext 0.5f
        try {
            withTimeout(3500L) {
                var bitmap: Bitmap? = null
                if (imageSource.startsWith("content://") || imageSource.startsWith("file://")) {
                    try {
                        val uri = Uri.parse(imageSource)
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        context.contentResolver.openInputStream(uri)?.use {
                            BitmapFactory.decodeStream(it, null, bounds)
                        }
                        var sample = 1
                        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                        while (maxDim / (sample * 2) >= 720) sample *= 2
                        val opts = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                        context.contentResolver.openInputStream(uri)?.use {
                            bitmap = BitmapFactory.decodeStream(it, null, opts)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error decoding local bitmap for face detection", e)
                    }
                }

                if (bitmap == null) {
                    try {
                        val request = ImageRequest.Builder(context)
                            .data(imageSource)
                            .size(720, 720)
                            .allowHardware(false)
                            .build()
                        val drawable = (imageLoader.execute(request) as? SuccessResult)?.drawable
                        bitmap = (drawable as? BitmapDrawable)?.bitmap
                    } catch (e: Exception) {
                        Log.e(TAG, "Error loading bitmap for face detection", e)
                    }
                }

                bitmap?.let {
                    val metrics = context.resources.displayMetrics
                    val deviceAspect = if (metrics.heightPixels > 0) {
                        metrics.widthPixels.toFloat() / metrics.heightPixels.toFloat()
                    } else {
                        9f / 19.5f
                    }
                    FaceDetectorHelper.calculateSmartCropOffset(it, deviceAspect)
                } ?: 0.5f
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in detectFaceOffset", e)
            0.5f
        }
    }

    suspend fun syncAndLoadFromSelectedFolder(folderUriString: String): Boolean =
        folderSyncManager.syncAndLoadFromSelectedFolder(
            folderUriString = folderUriString,
            memoryOffsetCache = memoryOffsetCache,
            onWallpaperChanged = ::notifyWallpaperChanged
        )

    suspend fun refreshFolderIndex() = folderSyncManager.refreshFolderIndex()

    fun notifyWallpaperChanged() {
        val intent = Intent("com.example.walle.ACTION_WALLPAPER_UPDATED").apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)
    }

    private suspend fun applyWallpaperToPrefs(wp: Wallpaper) {
        preferences.setCurrentWallpaper(
            id = wp.id,
            url = wp.fullUrl,
            thumbUrl = wp.thumbUrl,
            purity = wp.purity,
            category = wp.category,
            offset = wp.horizontalOffset,
            tags = wp.tags
        )
        notifyWallpaperChanged()
    }

    private suspend fun resolveQueryString(query: String?, apiKey: String?): String? {
        if (query?.trim()?.startsWith("like:", ignoreCase = true) != true) {
            return buildWallhavenQuery(query)
        }
        val cleanId = extractWallhavenId(query)
        val localFavTags = parseTags(favoriteDao.getFavoriteById(cleanId)?.tags.orEmpty())
        val currentWp = preferences.currentWallpaperFlow.first()
        val currentWpTags = if (currentWp.id == cleanId || extractWallhavenId(currentWp.url) == cleanId) {
            currentWp.tags
        } else {
            emptyList()
        }

        val knownTags = when {
            localFavTags.isNotEmpty() -> localFavTags
            currentWpTags.isNotEmpty() -> currentWpTags
            else -> try {
                apiService.getWallpaperDetails(cleanId, apiKey).data?.tags?.map { it.name }.orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
        }
        if (knownTags.isEmpty()) return null
        val filtered = knownTags.filter { tag ->
            val lower = tag.lowercase()
            !lower.contains("watermark") && !lower.contains("wallpaper") && !lower.contains("simple background")
        }
        return (filtered.ifEmpty { knownTags }).take(3).joinToString(" ")
    }

    private fun puritiesForMode(isNsfw: Boolean): List<String> =
        if (isNsfw) listOf("sketchy", "nsfw") else listOf("sfw")

    private fun categoriesCodeFor(category: String): String = when (category.lowercase()) {
        "anime" -> "010"
        "people" -> "001"
        else -> "111"
    }

    private fun purityCodeFor(isNsfwMode: Boolean, purity: String, apiKey: String?): String {
        if (!isNsfwMode) return "100"
        if (apiKey == null) return "010"
        return when (purity.lowercase()) {
            "sketchy" -> "010"
            "nsfw" -> "001"
            else -> "011"
        }
    }

    private fun parseTags(raw: String): List<String> =
        if (raw.isBlank()) emptyList() else raw.split(",").map { it.trim() }.filter { it.isNotBlank() }

    private fun FavoriteWallpaper.toWallpaper(overrideOffset: Float = horizontalOffset): Wallpaper =
        Wallpaper(
            id = id,
            fullUrl = url,
            thumbUrl = thumbUrl,
            purity = purity,
            category = category,
            resolution = resolution,
            horizontalOffset = overrideOffset,
            isFavorite = true,
            tags = parseTags(tags)
        )
}

package com.example.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.WallEApplication
import com.example.data.local.CurrentWallpaperInfo
import com.example.data.local.FavoriteWallpaper
import com.example.data.model.ModeFilterSettings
import com.example.data.model.Wallpaper
import com.example.util.FolderUtils
import com.example.worker.WallpaperIntervalWorker
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class WallEUIState(
    val isNsfwMode: Boolean = false,
    val currentWallpaper: CurrentWallpaperInfo = CurrentWallpaperInfo(),
    val isCurrentFavorite: Boolean = false,
    val isLoading: Boolean = false,
    // Discover Grid & Search State
    val discoverWallpapers: List<Wallpaper> = emptyList(),
    val discoverQuery: String = "nature",
    val discoverCategory: String = "all", // "all", "anime", "people"
    val discoverPurity: String = "both",  // "both", "sketchy", "nsfw"
    val isDiscoverLoading: Boolean = false,
    val isDiscoverLoadingMore: Boolean = false,
    val discoverCurrentPage: Int = 1,
    val discoverLastPage: Int = 1,
    val discoverTotal: Int = 0,
    val discoverHasReachedEnd: Boolean = false,
    val searchGeneration: Int = 0,
    val sfwFilters: ModeFilterSettings = ModeFilterSettings(),
    val nsfwFilters: ModeFilterSettings = ModeFilterSettings(),
    val apiKey: String = "",
    val intervalMinutes: Int = 60,
    val localFolderUri: String = "",
    val localFolderDisplayName: String = "",
    val localFolderHasPermission: Boolean = true,
    val otherModeFavoritesCount: Int = 0,
    val isScheduleEnabled: Boolean = true,
    val isSlideshowPaused: Boolean = false,
    val isFavoritesLoading: Boolean = false,
    val isModalDragging: Boolean = false
)

class WallEViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as WallEApplication
    private val repository = app.repository
    private val preferences = app.preferences

    val isNsfwMode = repository.isNsfwMode.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _pendingRemovedFavoriteIds = MutableStateFlow<Set<String>>(emptySet())

    val favorites: StateFlow<List<FavoriteWallpaper>> = combine(
        isNsfwMode.flatMapLatest { nsfw -> repository.getFavorites(nsfw) },
        _pendingRemovedFavoriteIds
    ) { favList, removedIds ->
        if (removedIds.isEmpty()) favList else favList.filter { it.id !in removedIds }
    // 30s keeps the DB observer warm across quick tab switches so returning
    // to Favorites doesn't re-query the whole library (looked like a reload).
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(30_000), emptyList())

    private val _uiState = MutableStateFlow(WallEUIState())
    val uiState: StateFlow<WallEUIState> = _uiState.asStateFlow()

    private var folderLoadJob: Job? = null
    private var folderLoadGeneration = 0

    fun loadFavoritesFromFolder(uri: String) {
        if (uri.isBlank()) return
        val generation = ++folderLoadGeneration
        folderLoadJob?.cancel()
        _uiState.value = _uiState.value.copy(
            localFolderUri = uri,
            isFavoritesLoading = true
        )
        folderLoadJob = viewModelScope.launch {
            // SAF metadata lookups hit the provider (network for cloud
            // folders), so never do them on the main thread.
            val displayName = withContext(Dispatchers.IO) {
                FolderUtils.formatFolderDisplayName(app, uri)
            }
            val canRead = withContext(Dispatchers.IO) { repository.canReadFolder(uri) }
            if (generation != folderLoadGeneration) return@launch
            _uiState.value = _uiState.value.copy(
                localFolderDisplayName = displayName,
                localFolderHasPermission = canRead,
                isFavoritesLoading = canRead
            )
            if (!canRead) return@launch
            try {
                val synced = repository.syncAndLoadFromSelectedFolder(uri)
                if (generation != folderLoadGeneration) return@launch
                _uiState.value = _uiState.value.copy(localFolderHasPermission = synced)
                if (synced) {
                    _pendingRemovedFavoriteIds.value = emptySet()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == folderLoadGeneration) {
                    _uiState.value = _uiState.value.copy(localFolderHasPermission = false)
                }
            } finally {
                if (generation == folderLoadGeneration) {
                    _uiState.value = _uiState.value.copy(isFavoritesLoading = false)
                }
            }
        }
    }

    init {
        viewModelScope.launch {
            combine(
                repository.isNsfwMode,
                repository.currentWallpaper,
                repository.sfwFilters,
                repository.nsfwFilters,
                repository.apiKey
            ) { nsfw, current, sfw, nsfwFilter, key ->
                Tuple5(nsfw, current, sfw, nsfwFilter, key)
            }.collect { (nsfw, current, sfw, nsfwFilter, key) ->
                _uiState.value = _uiState.value.copy(
                    isNsfwMode = nsfw,
                    currentWallpaper = current,
                    isLoading = if (current.url.isNotBlank()) false else _uiState.value.isLoading,
                    sfwFilters = sfw,
                    nsfwFilters = nsfwFilter,
                    apiKey = key
                )
            }
        }

        viewModelScope.launch {
            combine(
                repository.intervalMinutes,
                preferences.isScheduleEnabledFlow,
                preferences.isSlideshowPausedFlow,
                repository.currentWallpaper.flatMapLatest { repository.isFavorite(it.id) },
                isNsfwMode.flatMapLatest { repository.getOppositeModeFavoritesCount(it) }
            ) { interval, scheduleEnabled, paused, isFav, otherCount ->
                Tuple5(interval, scheduleEnabled, paused, isFav, otherCount)
            }.collect { (interval, scheduleEnabled, paused, isFav, otherCount) ->
                _uiState.value = _uiState.value.copy(
                    intervalMinutes = interval,
                    isScheduleEnabled = scheduleEnabled,
                    isSlideshowPaused = paused,
                    isCurrentFavorite = isFav,
                    otherModeFavoritesCount = otherCount
                )
            }
        }

        viewModelScope.launch {
            repository.localFolderUri.collect { uri ->
                _uiState.value = _uiState.value.copy(localFolderUri = uri)
                if (uri.isNotBlank()) {
                    loadFavoritesFromFolder(uri)
                }
            }
        }

        viewModelScope.launch {
            if (repository.currentWallpaper.first().url.isBlank()) {
                _uiState.value = _uiState.value.copy(isLoading = true)
                repository.ensureInitialWallpaperLoaded()
                _uiState.value = _uiState.value.copy(isLoading = false)
            }
            val isNsfw = preferences.isNsfwModeFlow.first()
            val initialCat = if (isNsfw) "people" else "all"
            val initialQuery = if (isNsfw) "model" else "nature"
            _uiState.value = _uiState.value.copy(
                isNsfwMode = isNsfw,
                discoverCategory = initialCat,
                discoverPurity = "both",
                discoverQuery = initialQuery
            )
            performSearch(initialQuery)
        }
    }

    private data class Tuple5<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E
    )

    fun onSearchQueryChange(query: String) {
        _uiState.value = _uiState.value.copy(discoverQuery = query)
    }

    fun performSearch(customQuery: String? = null) {
        val q = customQuery ?: _uiState.value.discoverQuery
        _uiState.value = _uiState.value.copy(
            discoverQuery = q,
            discoverCurrentPage = 1,
            discoverHasReachedEnd = false,
            searchGeneration = _uiState.value.searchGeneration + 1,
            isDiscoverLoading = true
        )
        viewModelScope.launch {
            val isNsfw = _uiState.value.isNsfwMode
            val cat = _uiState.value.discoverCategory
            val purity = _uiState.value.discoverPurity
            val res = repository.searchWallpapersPaged(
                query = q,
                category = cat,
                purity = purity,
                isNsfwMode = isNsfw,
                page = 1
            )
            res.onSuccess { searchRes ->
                val hasReachedEnd = searchRes.currentPage >= searchRes.lastPage || searchRes.wallpapers.isEmpty()
                _uiState.value = _uiState.value.copy(
                    discoverWallpapers = searchRes.wallpapers,
                    discoverCurrentPage = searchRes.currentPage,
                    discoverLastPage = searchRes.lastPage,
                    discoverTotal = searchRes.total,
                    discoverHasReachedEnd = hasReachedEnd,
                    isDiscoverLoading = false
                )
            }.onFailure {
                _uiState.value = _uiState.value.copy(
                    discoverWallpapers = emptyList(),
                    discoverHasReachedEnd = true,
                    isDiscoverLoading = false
                )
            }
        }
    }

    fun loadNextPage() {
        val state = _uiState.value
        if (state.isDiscoverLoading || state.isDiscoverLoadingMore || state.discoverHasReachedEnd) return
        val nextPage = state.discoverCurrentPage + 1
        if (nextPage > state.discoverLastPage) {
            _uiState.value = _uiState.value.copy(discoverHasReachedEnd = true)
            return
        }

        _uiState.value = _uiState.value.copy(isDiscoverLoadingMore = true)
        viewModelScope.launch {
            val res = repository.searchWallpapersPaged(
                query = state.discoverQuery,
                category = state.discoverCategory,
                purity = state.discoverPurity,
                isNsfwMode = state.isNsfwMode,
                page = nextPage
            )
            res.onSuccess { searchRes ->
                val combined = (state.discoverWallpapers + searchRes.wallpapers).distinctBy { it.id }
                val hasReachedEnd = searchRes.currentPage >= searchRes.lastPage || searchRes.wallpapers.isEmpty()
                _uiState.value = _uiState.value.copy(
                    discoverWallpapers = combined,
                    discoverCurrentPage = searchRes.currentPage,
                    discoverLastPage = searchRes.lastPage,
                    discoverTotal = searchRes.total,
                    discoverHasReachedEnd = hasReachedEnd,
                    isDiscoverLoadingMore = false
                )
            }.onFailure {
                _uiState.value = _uiState.value.copy(isDiscoverLoadingMore = false)
            }
        }
    }

    fun setDiscoverCategory(category: String) {
        _uiState.value = _uiState.value.copy(discoverCategory = category)
        performSearch()
    }

    fun setDiscoverPurity(purity: String) {
        _uiState.value = _uiState.value.copy(discoverPurity = purity)
        performSearch()
    }

    private var offsetPersistJob: Job? = null

    /**
     * Flags the Now Playing drag session so background work (Discover face
     * detection) pauses and never competes with the finger.
     */
    fun setModalDragging(dragging: Boolean) {
        if (_uiState.value.isModalDragging == dragging) return
        _uiState.value = _uiState.value.copy(isModalDragging = dragging)
    }

    /**
     * Internal helper keeping the Discover grid in sync with the canonical offset.
     * Grid views are read-only; the offset itself is only changed from Now Playing.
     */
    private fun syncDiscoverOffset(id: String, offset: Float) {
        val clamped = offset.coerceIn(0f, 1f)
        val currentList = _uiState.value.discoverWallpapers
        if (currentList.none { it.id == id }) return
        val updatedList = currentList.map { wp ->
            if (wp.id == id) wp.copy(horizontalOffset = clamped) else wp
        }
        _uiState.value = _uiState.value.copy(discoverWallpapers = updatedList)
    }

    /**
     * Single canonical entry point for manual positioning updates.
     * Called only from the Now Playing view drag handler, once on drag end.
     *
     * UI state updates immediately (cheap CoState copy); all I/O (cache,
     * Room, DataStore, SAF index, broadcast) is debounced and coalesced in
     * a single cancellable job so rapid drag-repeats never queue up behind
     * sync/background work nor block the next drag start.
     */
    fun updateCurrentWallpaperOffset(offset: Float) {
        val clamped = offset.coerceIn(0f, 1f)
        val current = _uiState.value.currentWallpaper
        if (current.id.isBlank()) return
        val id = current.id
        _uiState.value = _uiState.value.copy(
            currentWallpaper = current.copy(horizontalOffset = clamped)
        )
        syncDiscoverOffset(id, clamped)
        offsetPersistJob?.cancel()
        offsetPersistJob = viewModelScope.launch {
            delay(200)
            repository.setCachedOffset(id, clamped)
            repository.updateCropOffset(id, clamped)
            preferences.updateCurrentWallpaperOffset(clamped)
            repository.notifyWallpaperChanged()
        }
    }

    /**
     * Initiates a search in Discover for images similar to a wallpaper by ID using like:id.
     */
    fun searchSimilar(wallpaperId: String) {
        if (wallpaperId.isBlank()) return
        val cleanId = com.example.data.repository.WallpaperRepository.extractWallhavenId(wallpaperId)
        val targetQuery = if (cleanId.isNotBlank()) "like:$cleanId" else "nature"
        _uiState.value = _uiState.value.copy(discoverQuery = targetQuery)
        performSearch(targetQuery)
    }

    fun lazyDetectOffset(wallpaper: Wallpaper) {
        // Only Discover items that are not favorites get face detection.
        // Favorites already have their offset from the index/DB.
        // Never start detection while the Now Playing drag is active —
        // bitmap decode + ML Kit would steal the drag's frame budget.
        if (wallpaper.isFavorite || _uiState.value.isModalDragging) return
        viewModelScope.launch {
            val detected = repository.lazyDetectOffset(
                wallpaper.id,
                wallpaper.thumbUrl.ifBlank { wallpaper.fullUrl }
            )
            val currentList = _uiState.value.discoverWallpapers
            val updated = currentList.map { if (it.id == wallpaper.id) it.copy(horizontalOffset = detected) else it }
            _uiState.value = _uiState.value.copy(discoverWallpapers = updated)
        }
    }

    fun toggleFavoriteWallpaper(wallpaper: Wallpaper) {
        if (wallpaper.isFavorite) {
            _pendingRemovedFavoriteIds.value = _pendingRemovedFavoriteIds.value + wallpaper.id
        } else {
            _pendingRemovedFavoriteIds.value = _pendingRemovedFavoriteIds.value - wallpaper.id
        }
        viewModelScope.launch {
            val newFavStatus = repository.toggleFavorite(
                id = wallpaper.id,
                url = wallpaper.fullUrl,
                thumbUrl = wallpaper.thumbUrl,
                purity = wallpaper.purity,
                category = wallpaper.category,
                cropOffset = wallpaper.horizontalOffset,
                tags = wallpaper.tags
            )
            val currentList = _uiState.value.discoverWallpapers
            val updated = currentList.map { if (it.id == wallpaper.id) it.copy(isFavorite = newFavStatus) else it }
            _uiState.value = _uiState.value.copy(discoverWallpapers = updated)
        }
    }

    fun applyWallpaperAsCurrent(wallpaper: Wallpaper) {
        viewModelScope.launch {
            // Tapping a wallpaper applies it as the current wallpaper and pauses the schedule
            preferences.setScheduleEnabled(false)
            WallpaperIntervalWorker.cancel(app)
            val offset = repository.getCachedOffset(wallpaper.id) ?: wallpaper.horizontalOffset
            repository.setCachedOffset(wallpaper.id, offset)
            preferences.setCurrentWallpaper(
                id = wallpaper.id,
                url = wallpaper.fullUrl,
                thumbUrl = wallpaper.thumbUrl,
                purity = wallpaper.purity,
                category = wallpaper.category,
                offset = offset,
                tags = wallpaper.tags
            )
            repository.notifyWallpaperChanged()
        }
    }

    fun toggleMode() {
        val nextMode = !_uiState.value.isNsfwMode
        val nextCat = if (nextMode) "people" else "all"
        val nextPurity = "both"
        val nextQuery = if (nextMode) "model" else "nature"
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isNsfwMode = nextMode,
                discoverCategory = nextCat,
                discoverPurity = nextPurity,
                discoverQuery = nextQuery
            )
            // Immediately apply a wallpaper from the new category (same as
            // the Quick Settings tile), then refresh Discover results.
            _uiState.value = _uiState.value.copy(isLoading = true)
            try {
                repository.switchModeAndApply(nextMode)
            } finally {
                _uiState.value = _uiState.value.copy(isLoading = false)
            }
            performSearch(nextQuery)
        }
    }

    fun toggleCurrentFavorite() {
        val current = _uiState.value.currentWallpaper
        if (current.id.isBlank()) return
        if (_uiState.value.isCurrentFavorite) {
            _pendingRemovedFavoriteIds.value = _pendingRemovedFavoriteIds.value + current.id
        } else {
            _pendingRemovedFavoriteIds.value = _pendingRemovedFavoriteIds.value - current.id
        }
        viewModelScope.launch {
            repository.toggleFavorite(
                id = current.id,
                url = current.url,
                thumbUrl = current.thumbUrl,
                purity = current.purity,
                category = current.category,
                cropOffset = current.horizontalOffset,
                tags = current.tags
            )
        }
    }

    fun deleteFavorite(id: String) {
        if (id.isBlank()) return
        // Instantly drop from the in-memory favorites list so the grid updates in 0ms
        _pendingRemovedFavoriteIds.value = _pendingRemovedFavoriteIds.value + id
        viewModelScope.launch {
            repository.deleteFavorite(id)
        }
    }

    fun cachedFavoriteThumbnail(
        favorite: FavoriteWallpaper,
        aspectRatio: Float,
        horizontalOffset: Float
    ): String? = repository.cachedFavoriteThumbnailSource(
        favorite,
        aspectRatio,
        horizontalOffset
    )

    suspend fun prepareFavoriteThumbnail(
        favorite: FavoriteWallpaper,
        aspectRatio: Float,
        horizontalOffset: Float
    ): String? = repository.prepareFavoriteThumbnailSource(
        favorite,
        aspectRatio,
        horizontalOffset
    )

    fun applyFavoriteAsCurrent(fav: FavoriteWallpaper) {
        viewModelScope.launch {
            // Tapping a favorite applies it as the current wallpaper and disables the schedule until re-enabled
            preferences.setScheduleEnabled(false)
            WallpaperIntervalWorker.cancel(app)
            repository.applyFavorite(fav)
        }
    }

    fun setScheduleEnabled(enabled: Boolean, context: Context) {
        viewModelScope.launch {
            preferences.setScheduleEnabled(enabled)
            if (enabled) {
                val interval = _uiState.value.intervalMinutes.coerceAtLeast(1)
                WallpaperIntervalWorker.scheduleNext(context, interval)
            } else {
                WallpaperIntervalWorker.cancel(context)
            }
        }
    }

    private var indexRefreshJob: Job? = null

    /** Debounced index rewrite after settings-only changes (filters/slider ticks). */
    private fun scheduleIndexRefresh() {
        indexRefreshJob?.cancel()
        indexRefreshJob = viewModelScope.launch {
            delay(500)
            repository.refreshFolderIndex()
        }
    }

    fun updateFilters(grayscale: Float, blur: Float, brightness: Float, vignette: Float) {
        viewModelScope.launch {
            if (_uiState.value.isNsfwMode) {
                preferences.updateNsfwFilters(grayscale, blur, brightness, vignette)
            } else {
                preferences.updateSfwFilters(grayscale, blur, brightness, vignette)
            }
            repository.notifyWallpaperChanged()
            scheduleIndexRefresh()
        }
    }

    fun setApiKey(key: String) {
        viewModelScope.launch {
            preferences.setApiKey(key)
        }
    }

    fun setIntervalMinutes(context: Context, minutes: Int) {
        viewModelScope.launch {
            // Changing or setting an interval also re-enables the automatic schedule
            preferences.setScheduleEnabled(true)
            preferences.setIntervalMinutes(minutes)
            WallpaperIntervalWorker.scheduleNext(context, minutes)
            scheduleIndexRefresh()
        }
    }

    fun setLocalFolderUri(uri: String) {
        viewModelScope.launch {
            val storedUri = preferences.localFolderUriFlow.first()
            preferences.setLocalFolderUri(uri)
            if (uri.isNotBlank() && uri == storedUri) {
                // Re-picking the same folder does not emit a new value, so load
                // explicitly to refresh the library.
                loadFavoritesFromFolder(uri)
            }
        }
    }

    fun skipForward() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)
            repository.applyNextScheduledFavoriteWallpaper()
            _uiState.value = _uiState.value.copy(isLoading = false)
        }
    }

    fun skipBackward() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)
            repository.applyPreviousScheduledFavoriteWallpaper()
            _uiState.value = _uiState.value.copy(isLoading = false)
        }
    }

    fun togglePlayPause() {
        viewModelScope.launch {
            val currentlyPaused = _uiState.value.isSlideshowPaused
            preferences.setSlideshowPaused(!currentlyPaused)
            if (!currentlyPaused) {
                com.example.worker.WallpaperIntervalWorker.cancel(app)
            } else {
                val interval = preferences.intervalMinutesFlow.first().coerceAtLeast(1)
                com.example.worker.WallpaperIntervalWorker.scheduleNext(app, interval)
            }
        }
    }

}

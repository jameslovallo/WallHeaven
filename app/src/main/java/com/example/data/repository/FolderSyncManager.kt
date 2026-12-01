package com.example.data.repository

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.data.api.NetworkClient
import com.example.data.local.AppPreferences
import com.example.data.local.CurrentWallpaperInfo
import com.example.data.local.FavoriteDao
import com.example.data.local.FavoriteWallpaper
import com.example.util.FolderUtils
import com.example.util.ImageCompressionHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

class FolderSyncManager(
    private val context: Context,
    private val favoriteDao: FavoriteDao,
    private val preferences: AppPreferences
) {
    private val folderMutex = Mutex()

    data class IndexedWallpaperEntry(
        val id: String,
        val offset: Float? = null,
        val purity: String? = null,
        val category: String? = null,
        val url: String? = null,
        val timestamp: Long? = null
    )

    private data class LocalImageFile(
        val uri: Uri,
        val purity: String,
        val lastModified: Long
    )

    private data class LocalScanResult(
        val files: Map<String, LocalImageFile>,
        val indexUris: List<Uri>,
        val listingFailed: Boolean
    )

    companion object {
        private const val TAG = "FolderSyncManager"

        private val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "tif", "tiff"
        )

        fun normalizeWallpaperId(raw: String): String {
            if (raw.isBlank()) return ""
            var s = raw.trim()
            if (s.startsWith("like:", ignoreCase = true)) {
                s = s.substringAfter(':').trim()
            }
            if (s.contains('%')) {
                try {
                    s = URLDecoder.decode(s, "UTF-8")
                } catch (_: Exception) {
                }
            }
            s = s.substringAfterLast('/').substringAfterLast('\\').substringAfterLast(':')
            s = s.substringBefore('?').substringBefore('#')
            val dotIdx = s.lastIndexOf('.')
            if (dotIdx > 0 && s.substring(dotIdx + 1).trim().lowercase() in IMAGE_EXTENSIONS) {
                s = s.substring(0, dotIdx)
            }
            s = s.trim().lowercase()
            if (s.startsWith("wallhaven-")) {
                s = s.removePrefix("wallhaven-")
            }
            return s.trim()
        }

        fun imageIdFromFileName(name: String): String? {
            if (name.startsWith(".") || name.equals("index.json", ignoreCase = true)) return null
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in IMAGE_EXTENSIONS) return null
            return normalizeWallpaperId(name).takeIf { it.isNotBlank() }
        }

        fun extractOffsetFromJson(item: Any?): Float? {
            if (item == null || item == JSONObject.NULL) return null
            return when (item) {
                is Number -> {
                    val d = item.toDouble()
                    if (d.isNaN()) null
                    else when {
                        d in 0.0..1.0 -> d.toFloat()
                        d in 1.0..100.0 -> (d / 100.0).toFloat().coerceIn(0f, 1f)
                        else -> null
                    }
                }
                is String -> {
                    val parsed = item.trim().removeSuffix("%").trim().toDoubleOrNull() ?: return null
                    when {
                        parsed in 0.0..1.0 -> parsed.toFloat()
                        parsed in 1.0..100.0 -> (parsed / 100.0).toFloat().coerceIn(0f, 1f)
                        else -> null
                    }
                }
                is JSONObject -> {
                    val candidateKeys = listOf(
                        "horizontalOffset", "horizontal_offset",
                        "horizontalPosition", "horizontal_position",
                        "cropOffset", "crop_offset",
                        "cropPosition", "crop_position",
                        "offsetX", "offset_x",
                        "xOffset", "x_offset",
                        "cropX", "crop_x",
                        "focusX", "focus_x",
                        "offset", "position", "x", "crop"
                    )
                    for (key in candidateKeys) {
                        if (item.has(key) && !item.isNull(key)) {
                            extractOffsetFromJson(item.opt(key))?.let { return it }
                        }
                    }
                    for (biasKey in listOf("biasX", "bias_x")) {
                        if (item.has(biasKey) && !item.isNull(biasKey)) {
                            val rawBias = (item.opt(biasKey) as? Number)?.toDouble()
                                ?: item.optString(biasKey).toDoubleOrNull()
                            if (rawBias != null && !rawBias.isNaN() && rawBias in -1.0..1.0) {
                                return ((rawBias + 1.0) / 2.0).toFloat().coerceIn(0f, 1f)
                            }
                        }
                    }
                    null
                }
                else -> null
            }
        }

        private fun JSONObject.optCleanString(key: String): String? {
            if (!has(key) || isNull(key)) return null
            val value = optString(key, "").trim()
            if (value.isBlank() || value.equals("null", ignoreCase = true)) return null
            return value
        }

        fun parseIndexJsonText(
            jsonString: String,
            targetMap: MutableMap<String, IndexedWallpaperEntry>,
            onRootObject: ((JSONObject) -> Unit)? = null
        ) {
            val trimmed = jsonString.trimStart('\uFEFF').trim()
            if (trimmed.isBlank()) return

            val fileEntries = mutableMapOf<String, IndexedWallpaperEntry>()

            fun putFileEntry(normIds: List<String>, parsed: IndexedWallpaperEntry) {
                for (normId in normIds) {
                    val prev = fileEntries[normId]
                    fileEntries[normId] = IndexedWallpaperEntry(
                        id = normId,
                        offset = parsed.offset ?: prev?.offset,
                        purity = parsed.purity ?: prev?.purity,
                        category = parsed.category ?: prev?.category,
                        url = parsed.url ?: prev?.url,
                        timestamp = parsed.timestamp ?: prev?.timestamp
                    )
                }
            }

            fun recordObject(entry: JSONObject, fallbackKey: String? = null) {
                val idKeys = listOf(
                    "id", "wallpaperId", "wallpaper_id", "imageId", "image_id",
                    "filename", "fileName", "file_name", "file", "name",
                    "path", "localFilePath", "local_file_path", "uri", "url"
                )
                val normIds = idKeys
                    .mapNotNull { entry.optCleanString(it) }
                    .plus(listOfNotNull(fallbackKey?.takeIf { it.isNotBlank() }))
                    .map { normalizeWallpaperId(it) }
                    .filter { it.isNotBlank() }
                    .distinct()
                if (normIds.isEmpty()) return

                putFileEntry(
                    normIds,
                    IndexedWallpaperEntry(
                        id = normIds.first(),
                        offset = extractOffsetFromJson(entry),
                        purity = entry.optCleanString("purity")?.lowercase(),
                        category = entry.optCleanString("category"),
                        url = entry.optCleanString("url"),
                        timestamp = if (entry.has("timestamp") && !entry.isNull("timestamp")) {
                            entry.optLong("timestamp").takeIf { it > 0L }
                        } else {
                            null
                        }
                    )
                )
            }

            fun recordMap(mapObj: JSONObject, skipMetadataKeys: Boolean) {
                val metadataKeys = setOf(
                    "updatedat", "count", "scheduleintervalminutes",
                    "sfwfilters", "nsfwfilters", "version"
                )
                val keys = mapObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (skipMetadataKeys && key.lowercase() in metadataKeys) continue
                    when (val value = mapObj.opt(key)) {
                        is JSONObject -> recordObject(value, fallbackKey = key)
                        is Number, is String -> {
                            val normId = normalizeWallpaperId(key)
                            val offset = extractOffsetFromJson(value)
                            if (normId.isNotBlank() && offset != null) {
                                putFileEntry(listOf(normId), IndexedWallpaperEntry(id = normId, offset = offset))
                            }
                        }
                    }
                }
            }

            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { recordObject(it) }
                }
            } else if (trimmed.startsWith("{")) {
                val rootJson = JSONObject(trimmed)
                onRootObject?.invoke(rootJson)
                val containerKeys = listOf(
                    "wallpapers", "favorites", "items", "images", "data", "list",
                    "entries", "offsets", "positions", "crops"
                )
                var foundContainer = false
                for (key in containerKeys) {
                    val arr = rootJson.optJSONArray(key)
                    if (arr != null) {
                        foundContainer = true
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { recordObject(it) }
                        }
                        continue
                    }
                    rootJson.optJSONObject(key)?.let { objMap ->
                        foundContainer = true
                        recordMap(objMap, skipMetadataKeys = false)
                    }
                }
                if (!foundContainer) {
                    recordMap(rootJson, skipMetadataKeys = true)
                }
            }

            for ((normId, parsed) in fileEntries) {
                val existing = targetMap[normId]
                if (existing == null || existing.offset == null) {
                    targetMap[normId] = IndexedWallpaperEntry(
                        id = normId,
                        offset = parsed.offset ?: existing?.offset,
                        purity = parsed.purity ?: existing?.purity,
                        category = parsed.category ?: existing?.category,
                        url = parsed.url ?: existing?.url,
                        timestamp = parsed.timestamp ?: existing?.timestamp
                    )
                }
            }
        }
    }

    suspend fun syncAndLoadFromSelectedFolder(
        folderUriString: String,
        memoryOffsetCache: ConcurrentHashMap<String, Float>,
        onWallpaperChanged: () -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val rootUri = FolderUtils.treeRootUri(folderUriString) ?: return@withContext false
        if (!FolderUtils.canReadFolder(context, folderUriString)) {
            Log.w(TAG, "Folder not readable: $folderUriString")
            return@withContext false
        }

        try {
            folderMutex.withLock {
                val rootChildren = FolderUtils.listChildrenOrNull(context, rootUri) ?: run {
                    Log.w(TAG, "Could not list folder children, keeping existing favorites: $folderUriString")
                    return@withLock false
                }

                val canWriteRoot = FolderUtils.canWriteDirectory(context, rootUri)
                if (canWriteRoot) {
                    FolderUtils.ensureNomedia(context, rootUri, rootChildren)
                }

                val scanResult = walkSafFolder(rootUri, rootChildren)
                val indexedByNormId = mutableMapOf<String, IndexedWallpaperEntry>()
                var foundAnyIndexFile = false
                var indexReadOrParseFailed = false

                for (indexUri in scanResult.indexUris) {
                    try {
                        val jsonString = FolderUtils.readText(context, indexUri)
                        if (jsonString == null) {
                            indexReadOrParseFailed = true
                        } else if (jsonString.isNotBlank()) {
                            var parsedRoot: JSONObject? = null
                            parseIndexJsonText(jsonString, indexedByNormId) { parsedRoot = it }
                            foundAnyIndexFile = true
                            parsedRoot?.let { applyIndexMetadata(it) }
                        }
                    } catch (e: Exception) {
                        indexReadOrParseFailed = true
                        Log.e(TAG, "Error parsing SAF index.json $indexUri", e)
                    }
                }

                val currentWallpaper = try {
                    preferences.currentWallpaperFlow.first()
                } catch (_: Exception) {
                    CurrentWallpaperInfo()
                }
                val existingAll = favoriteDao.getAllFavoritesDirect()
                val existingById = existingAll.associateBy { it.id }
                val existingByNormId = existingAll.associateBy { normalizeWallpaperId(it.id) }

                val toUpsert = mutableListOf<FavoriteWallpaper>()
                val offsetPuts = mutableMapOf<String, Float>()
                val survivingIds = mutableSetOf<String>()
                var addedUnindexedFile = false

                for ((normId, local) in scanResult.files) {
                    val entry = indexedByNormId[normId]
                    if (entry == null) addedUnindexedFile = true
                    val existing = existingById[normId] ?: existingByNormId[normId]
                    survivingIds.add(normId)

                    // Sacred saved positioning hierarchy: index.json -> existing DB -> session cache -> 0.5f.
                    val offset = entry?.offset?.takeIf { it in 0f..1f }
                        ?: existing?.horizontalOffset?.takeIf { it in 0f..1f }
                        ?: memoryOffsetCache[normId]?.takeIf { it in 0f..1f }
                        ?: 0.5f
                    offsetPuts[normId] = offset

                    val localUriString = local.uri.toString()
                    val candidate = FavoriteWallpaper(
                        id = normId,
                        url = entry?.url ?: existing?.url ?: localUriString,
                        thumbUrl = localUriString,
                        purity = entry?.purity ?: existing?.purity?.takeIf { it.isNotBlank() } ?: local.purity,
                        category = entry?.category ?: existing?.category?.takeIf { it.isNotBlank() } ?: "all",
                        horizontalOffset = offset,
                        addedTimestamp = entry?.timestamp
                            ?: existing?.addedTimestamp
                            ?: (local.lastModified.takeIf { it > 0L } ?: System.currentTimeMillis()),
                        localFilePath = localUriString,
                        tags = existing?.tags ?: ""
                    )

                    if (existing == null ||
                        existing.id != candidate.id ||
                        existing.url != candidate.url ||
                        existing.purity != candidate.purity ||
                        existing.category != candidate.category ||
                        existing.horizontalOffset != candidate.horizontalOffset ||
                        existing.addedTimestamp != candidate.addedTimestamp ||
                        existing.localFilePath != candidate.localFilePath
                    ) {
                        toUpsert.add(candidate)
                    }
                }

                val toDelete = if (scanResult.listingFailed) {
                    emptyList()
                } else {
                    existingById.keys.filter { it !in survivingIds }
                }
                val removedAny = !scanResult.listingFailed &&
                    (toDelete.isNotEmpty() || indexedByNormId.keys.any { it !in survivingIds })

                favoriteDao.syncFavorites(toUpsert, toDelete)

                memoryOffsetCache.putAll(offsetPuts)
                toDelete.forEach { memoryOffsetCache.remove(it) }

                val currentId = currentWallpaper.id
                if (currentId.isNotBlank()) {
                    val normCurrentId = normalizeWallpaperId(currentId)
                    val restoredOffset = offsetPuts[normCurrentId] ?: offsetPuts[currentId]
                    if (restoredOffset != null && restoredOffset != currentWallpaper.horizontalOffset) {
                        preferences.updateCurrentWallpaperOffset(restoredOffset)
                        onWallpaperChanged()
                    } else if (currentId in toDelete) {
                        onWallpaperChanged()
                    }
                }

                if (canWriteRoot &&
                    !scanResult.listingFailed &&
                    !indexReadOrParseFailed &&
                    (removedAny || addedUnindexedFile || (!foundAnyIndexFile && survivingIds.isNotEmpty()))
                ) {
                    writeIndexJson(rootUri)
                }

                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing selected folder", e)
            false
        }
    }

    suspend fun saveWallpaperToLocalFolder(fav: FavoriteWallpaper) = withContext(Dispatchers.IO) {
        val folderUriString = preferences.localFolderUriFlow.first()
        val rootUri = FolderUtils.treeRootUri(folderUriString) ?: return@withContext
        if (!FolderUtils.canWriteDirectory(context, rootUri)) return@withContext

        try {
            val rootChildren = FolderUtils.listChildren(context, rootUri)
            FolderUtils.ensureNomedia(context, rootUri, rootChildren)

            val subfolderName = if (fav.purity == "sfw") "sfw" else "nsfw"
            val subDirUri = FolderUtils.getOrCreateDirectory(context, rootUri, subfolderName)
                ?: return@withContext
            val subChildren = FolderUtils.listChildren(context, subDirUri)
            FolderUtils.ensureNomedia(context, subDirUri, subChildren)

            var savedUri = subChildren
                .firstOrNull { !it.isDirectory && imageIdFromFileName(it.name) == fav.id }
                ?.uri

            if (savedUri == null) {
                val rawBytes = NetworkClient.okHttpClient
                    .newCall(Request.Builder().url(fav.url).build())
                    .execute()
                    .use { resp -> resp.body?.bytes() }

                if (rawBytes != null && rawBytes.isNotEmpty()) {
                    // Encode directly to 4K WebP in memory before writing to SAF once.
                    val webpBytes = ImageCompressionHelper.encodeToWebpBytes(rawBytes)
                    val bytesToWrite = webpBytes ?: rawBytes
                    val isWebp = webpBytes != null
                    val isPng = !isWebp && fav.url.endsWith(".png", ignoreCase = true)
                    val (mime, ext) = when {
                        isWebp -> "image/webp" to ".webp"
                        isPng -> "image/png" to ".png"
                        else -> "image/jpeg" to ".jpg"
                    }
                    val targetUri = FolderUtils.createFile(context, subDirUri, mime, "${fav.id}$ext")
                    if (targetUri != null && FolderUtils.writeBytes(context, targetUri, bytesToWrite)) {
                        savedUri = targetUri
                    }
                }
            }

            if (savedUri != null) {
                favoriteDao.updateLocalFilePath(fav.id, savedUri.toString())
            }

            folderMutex.withLock {
                writeIndexJson(rootUri)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving wallpaper ${fav.id} to local folder", e)
        }
    }

    suspend fun deleteFavoriteFiles(id: String) = withContext(Dispatchers.IO) {
        val folderUriString = preferences.localFolderUriFlow.first()
        val rootUri = FolderUtils.treeRootUri(folderUriString) ?: return@withContext
        if (!FolderUtils.canWriteDirectory(context, rootUri)) return@withContext

        folderMutex.withLock {
            try {
                val rootChildren = FolderUtils.listChildren(context, rootUri)
                val dirUris = listOfNotNull(
                    rootChildren.firstOrNull { it.isDirectory && it.name.equals("sfw", ignoreCase = true) }?.uri,
                    rootChildren.firstOrNull { it.isDirectory && it.name.equals("nsfw", ignoreCase = true) }?.uri,
                    rootUri
                ).distinct()

                for (dirUri in dirUris) {
                    val children = if (dirUri == rootUri) rootChildren else FolderUtils.listChildren(context, dirUri)
                    val match = children.firstOrNull {
                        !it.isDirectory && imageIdFromFileName(it.name)?.equals(id, ignoreCase = true) == true
                    } ?: continue
                    FolderUtils.deleteDocument(context, match.uri)
                }
                writeIndexJson(rootUri)
            } catch (e: Exception) {
                Log.e(TAG, "Error deleting files for $id", e)
            }
        }
    }

    suspend fun updateIndexOnOffsetChange() = withContext(Dispatchers.IO) {
        val folderUriString = preferences.localFolderUriFlow.first()
        val rootUri = FolderUtils.treeRootUri(folderUriString) ?: return@withContext
        if (!FolderUtils.canWriteDirectory(context, rootUri)) return@withContext

        if (folderMutex.tryLock()) {
            try {
                writeIndexJson(rootUri)
            } finally {
                folderMutex.unlock()
            }
        }
    }

    suspend fun refreshFolderIndex() = withContext(Dispatchers.IO) {
        val folderUriString = try {
            preferences.localFolderUriFlow.first()
        } catch (_: Exception) {
            return@withContext
        }
        val rootUri = FolderUtils.treeRootUri(folderUriString) ?: return@withContext
        if (!FolderUtils.canWriteDirectory(context, rootUri)) return@withContext

        folderMutex.withLock {
            try {
                val allFavs = favoriteDao.getAllFavoritesDirect()
                if (allFavs.isEmpty() && FolderUtils.findChild(context, rootUri, "index.json") != null) {
                    return@withLock
                }
                writeIndexJson(rootUri, allFavs)
            } catch (e: Exception) {
                Log.e(TAG, "Error refreshing index.json", e)
            }
        }
    }

    private suspend fun walkSafFolder(
        rootUri: Uri,
        rootChildren: List<FolderUtils.SafDocument>
    ): LocalScanResult {
        val files = mutableMapOf<String, LocalImageFile>()
        val rootIndexUris = mutableListOf<Uri>()
        val subIndexUris = mutableListOf<Uri>()
        var listingFailed = false

        suspend fun walk(
            dirUri: Uri,
            inheritedPurity: String,
            depth: Int,
            preloaded: List<FolderUtils.SafDocument>? = null
        ) {
            currentCoroutineContext().ensureActive()
            val children = preloaded ?: FolderUtils.listChildrenOrNull(context, dirUri)
            if (children == null) {
                listingFailed = true
                return
            }
            for (entry in children) {
                currentCoroutineContext().ensureActive()
                val name = entry.name
                if (name.startsWith(".")) continue
                if (entry.isDirectory) {
                    if (depth < 3) {
                        walk(entry.uri, purityForFolder(name, inheritedPurity), depth + 1)
                    }
                } else if (name.equals("index.json", ignoreCase = true)) {
                    if (depth == 0) rootIndexUris.add(entry.uri) else subIndexUris.add(entry.uri)
                } else {
                    val id = imageIdFromFileName(name) ?: continue
                    files.putIfAbsent(id, LocalImageFile(entry.uri, inheritedPurity, entry.lastModified))
                }
            }
        }

        walk(rootUri, "sfw", 0, rootChildren)
        return LocalScanResult(
            files = files,
            indexUris = (rootIndexUris + subIndexUris).distinct(),
            listingFailed = listingFailed
        )
    }

    private fun purityForFolder(name: String, inheritedPurity: String): String = when {
        name.equals("nsfw", ignoreCase = true) -> "nsfw"
        name.equals("sketchy", ignoreCase = true) -> "sketchy"
        name.equals("sfw", ignoreCase = true) -> "sfw"
        else -> inheritedPurity
    }

    private suspend fun applyIndexMetadata(rootJson: JSONObject) {
        try {
            if (rootJson.has("scheduleIntervalMinutes")) {
                val interval = rootJson.optInt("scheduleIntervalMinutes", -1)
                if (interval in 1..1440) {
                    preferences.setIntervalMinutes(interval)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error applying index metadata", e)
        }
    }

    private suspend fun writeIndexJson(
        rootUri: Uri,
        prefetchedFavs: List<FavoriteWallpaper>? = null
    ) {
        try {
            val indexUri = FolderUtils.findChild(context, rootUri, "index.json")
                ?.takeIf { !it.isDirectory }
                ?.uri
                ?: FolderUtils.createFile(context, rootUri, "application/json", "index.json")
                ?: return

            val allFavs = prefetchedFavs ?: favoriteDao.getAllFavoritesDirect()
            val intervalMinutes = preferences.intervalMinutesFlow.first()
            val sfwFilters = preferences.sfwFilterFlow.first()
            val nsfwFilters = preferences.nsfwFilterFlow.first()

            val jsonArray = JSONArray()
            for (fav in allFavs) {
                jsonArray.put(JSONObject().apply {
                    put("id", fav.id)
                    put("purity", fav.purity)
                    put("category", fav.category)
                    put("horizontalOffset", fav.horizontalOffset.toDouble())
                    put("url", fav.url)
                    put("timestamp", fav.addedTimestamp)
                })
            }

            val rootJson = JSONObject().apply {
                put("updatedAt", System.currentTimeMillis())
                put("count", jsonArray.length())
                put("scheduleIntervalMinutes", intervalMinutes)
                put("sfwFilters", JSONObject().apply {
                    put("grayscale", sfwFilters.grayscale.toDouble())
                    put("blur", sfwFilters.blur.toDouble())
                    put("brightness", sfwFilters.brightness.toDouble())
                    put("vignette", sfwFilters.vignette.toDouble())
                })
                put("nsfwFilters", JSONObject().apply {
                    put("grayscale", nsfwFilters.grayscale.toDouble())
                    put("blur", nsfwFilters.blur.toDouble())
                    put("brightness", nsfwFilters.brightness.toDouble())
                    put("vignette", nsfwFilters.vignette.toDouble())
                })
                put("wallpapers", jsonArray)
            }

            FolderUtils.writeText(context, indexUri, rootJson.toString(2))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update index.json", e)
        }
    }
}

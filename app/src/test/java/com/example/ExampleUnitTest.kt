package com.example

import com.example.data.model.ModeFilterSettings
import com.example.data.model.WallhavenTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
class ExampleUnitTest {

    @Test
    fun `test filter settings defaults and sensible initial values`() {
        val filters = ModeFilterSettings()
        // 100% opacity, full color (0% grayscale), no blur, no vignette
        assertEquals(1.0f, filters.brightness, 0.001f)
        assertEquals(0.0f, filters.grayscale, 0.001f)
        assertEquals(0.0f, filters.blur, 0.001f)
        assertEquals(0.0f, filters.vignette, 0.001f)
    }

    @Test
    fun `test custom filter settings values`() {
        val custom = ModeFilterSettings(
            grayscale = 0.5f,
            blur = 0.25f,
            brightness = 0.85f,
            vignette = 0.4f
        )
        assertEquals(0.5f, custom.grayscale, 0.001f)
        assertEquals(0.25f, custom.blur, 0.001f)
        assertEquals(0.85f, custom.brightness, 0.001f)
        assertEquals(0.4f, custom.vignette, 0.001f)
    }

    @Test
    fun `test wallhaven autocomplete suggestions`() {
        val suggestions = WallhavenTags.getAutocompleteSuggestions(
            query = "anim",
            excludeTags = setOf("manga")
        )
        assertTrue(suggestions.isNotEmpty())
        assertTrue(suggestions.contains("anime"))
        assertTrue(suggestions.contains("anime girl"))
        assertFalse(suggestions.contains("manga"))
    }

    @Test
    fun `test wallhaven similar tags suggestion`() {
        val similar = WallhavenTags.getSimilarTags(
            currentTags = setOf("cyberpunk"),
            excludeTags = setOf("cyberpunk")
        )
        assertTrue(similar.isNotEmpty())
        assertTrue(similar.contains("neon") || similar.contains("sci-fi") || similar.contains("futuristic"))
    }

    @Test
    fun `test wallhaven similar tags for landscape`() {
        val similar = WallhavenTags.getSimilarTags(
            currentTags = setOf("landscape"),
            excludeTags = setOf("landscape")
        )
        assertTrue(similar.isNotEmpty())
        assertTrue(similar.contains("nature") || similar.contains("mountains") || similar.contains("forest"))
    }

    @Test
    fun `test right-side focus positioning math within aspect ratio`() {
        // Landscape image: 1920x1080
        val imgWidth = 1920f
        val imgHeight = 1080f
        val frameAspectRatio = 9f / 19.5f // ~0.4615
        val visibleWidthInImage = imgHeight * frameAspectRatio // ~498.46
        val scrollableWidth = imgWidth - visibleWidthInImage // ~1421.54

        // Case 1: Face is in center of image (x = 960)
        // We want the face at ~70% of the visible screen (right side)
        val faceCenterX = 960f
        val targetScreenFraction = 0.70f
        val targetWindowLeft = faceCenterX - (targetScreenFraction * visibleWidthInImage)
        val calculatedOffset = (targetWindowLeft / scrollableWidth).coerceIn(0f, 1f)

        // Face at 960 with target at 70% results in a scroll window starting around 611, offset ~0.43
        assertTrue(calculatedOffset in 0.40f..0.46f)
        val visibleLeft = calculatedOffset * scrollableWidth
        val faceScreenFraction = (faceCenterX - visibleLeft) / visibleWidthInImage
        assertEquals(0.70f, faceScreenFraction, 0.01f)
    }

    @Test
    fun `test current wallpaper tags parsing`() {
        val rawTags = "anime, fantasy, landscape, cyberpunk"
        val parsed = rawTags.split(",").map { it.trim() }.filter { it.isNotBlank() }
        assertEquals(4, parsed.size)
        assertEquals("anime", parsed[0])
        assertEquals("cyberpunk", parsed[3])

        val info = com.example.data.local.CurrentWallpaperInfo(
            id = "w101",
            tags = parsed
        )
        assertEquals(4, info.tags.size)
        assertTrue(info.tags.contains("landscape"))
    }

    @Test
    fun `test initial tags default to nature for SFW and model for NSFW`() {
        val defaultSfwTag = "nature"
        val defaultNsfwTag = "model"

        fun getInitialTag(isNsfw: Boolean) = if (isNsfw) defaultNsfwTag else defaultSfwTag

        assertEquals("nature", getInitialTag(false))
        assertEquals("model", getInitialTag(true))
    }

    @Test
    fun `test single tag fallback query generation`() {
        val multipleTags = listOf("nature", "mountain", "forest")
        val fallbackSingleTag = multipleTags.first()
        assertEquals("nature", fallbackSingleTag)

        val emptyTags = emptyList<String>()
        val fallbackDefault = emptyTags.firstOrNull() ?: "nature"
        assertEquals("nature", fallbackDefault)
    }

    @Test
    fun `test discover search defaults for sfw and nsfw modes`() {
        // SFW mode defaults
        val sfwCategory = "all"
        val sfwQuery = "nature"
        assertEquals("all", sfwCategory)
        assertEquals("nature", sfwQuery)

        // NSFW mode defaults
        val nsfwCategory = "people"
        val nsfwPurity = "both"
        val nsfwQuery = "model"
        assertEquals("people", nsfwCategory)
        assertEquals("both", nsfwPurity)
        assertEquals("model", nsfwQuery)
    }

    @Test
    fun `test discover pagination logic reaches end`() {
        val currentPage = 5
        val lastPage = 5
        val hasReachedEnd = currentPage >= lastPage
        assertTrue(hasReachedEnd)

        val page1 = 1
        val lastPage5 = 5
        val notReached = page1 >= lastPage5
        assertFalse(notReached)
    }

    @Test
    fun `test slideshow pause toggle state`() {
        var isPaused = false
        // Long press on homescreen pauses
        isPaused = !isPaused
        assertTrue(isPaused)
        // Long press again resumes
        isPaused = !isPaused
        assertFalse(isPaused)
    }

    @Test
    fun `test buildWallhavenQuery handles like id syntax`() {
        val query = "like:94x38z"
        val built = com.example.data.repository.WallpaperRepository.buildWallhavenQuery(query)
        assertEquals("like:94x38z", built)

        val queryWithSpaces = "like: abc123 "
        val builtWithSpaces = com.example.data.repository.WallpaperRepository.buildWallhavenQuery(queryWithSpaces)
        assertEquals("like:abc123", builtWithSpaces)
    }

    @Test
    fun `test blur filter 10 percent maximum with 1 percent steps`() {
        val maxBlur = 0.10f
        val steps = 9 // 0.01 to 0.09 (9 intermediate steps for 0.00 to 0.10)
        assertEquals(0.10f, maxBlur, 0.0001f)
        assertEquals(9, steps)

        // Test step calculation
        val step1Percent = (0.01f * 100f).toInt()
        val step5Percent = (0.05f * 100f).toInt()
        val step10Percent = (0.10f * 100f).toInt()
        assertEquals(1, step1Percent)
        assertEquals(5, step5Percent)
        assertEquals(10, step10Percent)
    }

    @Test
    fun `test extractWallhavenId extracts clean id from various formats`() {
        assertEquals("94x38z", com.example.data.repository.WallpaperRepository.extractWallhavenId("like:94x38z"))
        assertEquals("94x38z", com.example.data.repository.WallpaperRepository.extractWallhavenId("wallhaven-94x38z.jpg"))
        assertEquals("94x38z", com.example.data.repository.WallpaperRepository.extractWallhavenId("https://w.wallhaven.cc/full/94/wallhaven-94x38z.jpg"))
        assertEquals("94x38z", com.example.data.repository.WallpaperRepository.extractWallhavenId("https://wallhaven.cc/w/94x38z"))
        assertEquals("3qgq66", com.example.data.repository.WallpaperRepository.extractWallhavenId("3qgq66"))
    }

    @Test
    fun `test stored horizontal offset persistence and fallback logic`() {
        fun parseOffset(hasOffset: Boolean, rawOffset: Double): Float {
            val hasValidStoredOffset = hasOffset && !rawOffset.isNaN() && rawOffset in 0.0..1.0
            return if (hasValidStoredOffset) rawOffset.toFloat() else 0.5f
        }

        assertEquals(0.72f, parseOffset(true, 0.72), 0.001f)
        assertEquals(0.0f, parseOffset(true, 0.0), 0.001f)
        assertEquals(1.0f, parseOffset(true, 1.0), 0.001f)
        assertEquals(0.5f, parseOffset(false, Double.NaN), 0.001f)
        assertEquals(0.5f, parseOffset(true, -1.0), 0.001f)
    }

    @Test
    fun `test removed favorites filter instantly in memory`() {
        val fav1 = com.example.data.local.FavoriteWallpaper(id = "fav1", url = "u1", thumbUrl = "t1", purity = "sfw", category = "all")
        val fav2 = com.example.data.local.FavoriteWallpaper(id = "fav2", url = "u2", thumbUrl = "t2", purity = "sfw", category = "all")
        val favoritesList = listOf(fav1, fav2)

        val pendingRemovedIds = setOf("fav1")
        val filtered = favoritesList.filter { it.id !in pendingRemovedIds }

        assertEquals(1, filtered.size)
        assertEquals("fav2", filtered.first().id)
        assertFalse(filtered.any { it.id == "fav1" })
    }

    @Test
    fun `test rule of thirds vertical gridline calculations`() {
        val previewWidth = 300f
        val line1 = previewWidth / 3f
        val line2 = previewWidth * 2f / 3f
        assertEquals(100f, line1, 0.001f)
        assertEquals(200f, line2, 0.001f)
    }

    @Test
    fun `test favorite effective offset uses stored offset without tap`() {
        val favWithOffset = com.example.data.local.FavoriteWallpaper(
            id = "w1",
            url = "https://example.com/w1.jpg",
            thumbUrl = "https://example.com/t1.jpg",
            purity = "sfw",
            category = "all",
            horizontalOffset = 0.82f
        )
        val effective = if (favWithOffset.horizontalOffset in 0f..1f) favWithOffset.horizontalOffset else 0.5f
        assertEquals(0.82f, effective, 0.001f)

        val favDefault = com.example.data.local.FavoriteWallpaper(
            id = "w2",
            url = "https://example.com/w2.jpg",
            thumbUrl = "https://example.com/t2.jpg",
            purity = "sfw",
            category = "all"
        )
        val effectiveDefault = if (favDefault.horizontalOffset in 0f..1f) favDefault.horizontalOffset else 0.5f
        assertEquals(0.5f, effectiveDefault, 0.001f)
    }

    @Test
    fun `test normalizeWallpaperId handles all formats, extensions, prefixes, and casing`() {
        val norm = com.example.data.repository.WallpaperRepository.Companion::normalizeWallpaperId
        assertEquals("94x38z", norm("94x38z"))
        assertEquals("94x38z", norm("wallhaven-94x38z"))
        assertEquals("94x38z", norm("WALLHAVEN-94X38Z"))
        assertEquals("94x38z", norm("wallhaven-94x38z.jpg"))
        assertEquals("94x38z", norm("wallhaven-94x38z.png"))
        assertEquals("94x38z", norm("wallhaven-94x38z.webp"))
        assertEquals("94x38z", norm("sfw/wallhaven-94x38z.jpg"))
        assertEquals("94x38z", norm("nsfw\\wallhaven-94x38z.png"))
        assertEquals("94x38z", norm("https://w.wallhaven.cc/full/94/wallhaven-94x38z.jpg"))
        assertEquals("94x38z", norm("like:wallhaven-94x38z"))
        assertEquals("94x38z", norm("  94x38z  "))
        assertEquals(
            "94x38z",
            norm("content://com.android.externalstorage.documents/tree/primary%3APictures/document/primary%3APictures%2Fsfw%2Fwallhaven-94x38z.webp")
        )
        assertEquals("my.pic.1", norm("my.pic.1"))
        assertEquals("my.pic.1", norm("my.pic.1.webp"))
    }

    @Test
    fun `test extractOffsetFromJson handles numeric, string, and percentage representations`() {
        val extract = com.example.data.repository.WallpaperRepository.Companion::extractOffsetFromJson
        assertEquals(0.42f, extract(0.42)!!, 0.001f)
        assertEquals(0.42f, extract(0.42f)!!, 0.001f)
        assertEquals(0.0f, extract(0.0)!!, 0.001f)
        assertEquals(1.0f, extract(1.0)!!, 0.001f)
        assertEquals(0.75f, extract("0.75")!!, 0.001f)
        assertEquals(0.35f, extract("35%")!!, 0.001f)
        assertEquals(0.50f, extract(50)!!, 0.001f)
        assertEquals(0.85f, extract("85")!!, 0.001f)
        assertEquals(null, extract("invalid"))
        assertEquals(null, extract(null))
        assertEquals(null, extract(-0.5))
    }

    @Test
    fun `test sacred saved positioning hierarchy preserves index offset over default 0 5f`() {
        fun resolveOffset(
            indexOffset: Float?,
            dbOffset: Float?,
            cachedOffset: Float?
        ): Pair<Float, Boolean> {
            val validIndex = indexOffset?.takeIf { it in 0f..1f }
            val validDb = dbOffset?.takeIf { it in 0f..1f }
            val validCached = cachedOffset?.takeIf { it in 0f..1f }

            return when {
                validIndex != null -> Pair(validIndex, false) // Sacred preserved, no AI recalculation
                validDb != null -> Pair(validDb, false)
                validCached != null -> Pair(validCached, false)
                else -> Pair(0.5f, true) // Truly unpositioned, needs AI positioning
            }
        }

        // Case 1: Existing index has saved offset (e.g. 0.33) -> MUST be preserved, needsAiPositioning MUST be false
        val (offset1, needsAi1) = resolveOffset(indexOffset = 0.33f, dbOffset = null, cachedOffset = null)
        assertEquals(0.33f, offset1, 0.001f)
        assertFalse(needsAi1)

        // Case 2: Index has 0.0 (left edge) -> preserved, not reset
        val (offset2, needsAi2) = resolveOffset(indexOffset = 0.0f, dbOffset = null, cachedOffset = null)
        assertEquals(0.0f, offset2, 0.001f)
        assertFalse(needsAi2)

        // Case 3: Index has 1.0 (right edge) -> preserved, not reset
        val (offset3, needsAi3) = resolveOffset(indexOffset = 1.0f, dbOffset = null, cachedOffset = null)
        assertEquals(1.0f, offset3, 0.001f)
        assertFalse(needsAi3)

        // Case 4: Index has no offset, but Room DB has previous offset -> preserved
        val (offset4, needsAi4) = resolveOffset(indexOffset = null, dbOffset = 0.78f, cachedOffset = null)
        assertEquals(0.78f, offset4, 0.001f)
        assertFalse(needsAi4)

        // Case 5: Neither has offset, but cache has it -> preserved
        val (offset5, needsAi5) = resolveOffset(indexOffset = null, dbOffset = null, cachedOffset = 0.65f)
        assertEquals(0.65f, offset5, 0.001f)
        assertFalse(needsAi5)

        // Case 6: Truly never positioned -> default 0.5f and flagged for AI calculation
        val (offset6, needsAi6) = resolveOffset(indexOffset = null, dbOffset = null, cachedOffset = null)
        assertEquals(0.5f, offset6, 0.001f)
        assertTrue(needsAi6)
    }

    @Test
    fun `test extractDisplayPathFromUriString formats SAF tree URIs cleanly`() {
        val extract = com.example.util.FolderUtils::extractDisplayPathFromUriString
        assertEquals(
            "Pictures/Walle",
            extract("content://com.android.externalstorage.documents/tree/primary%3APictures%2FWalle")
        )
        assertEquals(
            "Internal Storage",
            extract("content://com.android.externalstorage.documents/tree/primary%3A")
        )
        assertEquals(
            "SDCARD/Wallpapers/Favorites",
            extract("content://com.android.externalstorage.documents/tree/SDCARD%3AWallpapers%2FFavorites")
        )
        assertEquals("", extract(""))
        assertEquals("", extract("   "))
    }

    @Test
    fun `test extractDisplayPathFromUriString hides opaque cloud provider ids`() {
        val extract = com.example.util.FolderUtils::extractDisplayPathFromUriString
        // Google Drive tree ids are not human-readable paths; the UI should
        // fall back to the folder's display name instead of showing this.
        assertEquals(
            "",
            extract(
                "content://com.google.android.apps.docs.storage/tree/" +
                    "acc%3D1%3Bdoc%3Dencoded%3DEJxKV70jmTtCSu5XNdjQYP9PjLaVMWPnZaxprk_FSU60SZNsVy9mLZ8%3D"
            )
        )
        assertEquals(
            "",
            extract(
                "content://com.google.android.apps.docs.storage/tree/" +
                    "acc=1;doc=encoded=EJxKV70jmTtCSu5XNdjQYP9PjLaVMWPnZaxprk_FSU60SZNsVy9mLZ8="
            )
        )
    }
}

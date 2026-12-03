package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.data.local.FavoriteWallpaper
import com.example.ui.WallEUIState
import com.example.ui.WallEViewModel
import com.example.ui.components.PositionedWallpaperImage
import com.example.ui.components.rememberFolderPickerLauncher

@Composable
fun FavoritesScreen(
    viewModel: WallEViewModel,
    uiState: WallEUIState,
    onOpenNowPlaying: () -> Unit,
    onFindSimilar: (String) -> Unit = { viewModel.searchSimilar(it) },
    modifier: Modifier = Modifier
) {
    val favorites by viewModel.favorites.collectAsState()
    val context = LocalContext.current
    val displayMetrics = context.resources.displayMetrics
    val deviceAspect = if (displayMetrics.heightPixels > 0) {
        displayMetrics.widthPixels.toFloat() / displayMetrics.heightPixels.toFloat()
    } else {
        9f / 20f
    }

    val launchFolderPicker = rememberFolderPickerLauncher { uri ->
        viewModel.setLocalFolderUri(uri)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("favorites_screen_container"),
        contentAlignment = Alignment.Center
    ) {
        if (favorites.isEmpty()) {
            val folderSelected = uiState.localFolderUri.isNotBlank()
            val folderLabel = uiState.localFolderDisplayName.ifBlank { "Selected Folder" }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .padding(32.dp)
                    .testTag("favorites_empty_state")
            ) {
                when {
                    uiState.isFavoritesLoading -> {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("favorites_loading_indicator")
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Loading favorites...",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (folderSelected) {
                            Text(
                                text = "Scanning \"$folderLabel\"",
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    !folderSelected -> {
                        Icon(
                            imageVector = Icons.Default.FavoriteBorder,
                            contentDescription = null,
                            modifier = Modifier.size(56.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        )
                        Text(
                            text = "No favorites yet",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Find some from Discover or select a saved folder to load.",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Button(
                            onClick = launchFolderPicker,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .testTag("empty_select_folder_button"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(Icons.Default.Folder, contentDescription = null)
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Select Save Folder",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    !uiState.localFolderHasPermission -> {
                        Icon(
                            imageVector = Icons.Default.Folder,
                            contentDescription = null,
                            modifier = Modifier.size(56.dp),
                            tint = MaterialTheme.colorScheme.error
                        )
                        Text(
                            text = "Folder access needed",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Re-select \"$folderLabel\" to restore access and load your saved favorites.",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Button(
                            onClick = launchFolderPicker,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .testTag("empty_select_folder_button"),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Icon(Icons.Default.Folder, contentDescription = null)
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Re-select Save Folder",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    else -> {
                        val currentModeLabel = if (uiState.isNsfwMode) "NSFW" else "SFW"
                        val otherModeLabel = if (uiState.isNsfwMode) "SFW" else "NSFW"

                        Icon(
                            imageVector = Icons.Default.Folder,
                            contentDescription = null,
                            modifier = Modifier.size(56.dp),
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)
                        )
                        Text(
                            text = "No $currentModeLabel favorites in folder",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = "Selected folder: $folderLabel",
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.testTag("favorites_selected_folder_name")
                        )
                        Text(
                            text = if (uiState.otherModeFavoritesCount > 0) {
                                "${uiState.otherModeFavoritesCount} $otherModeLabel favorite${if (uiState.otherModeFavoritesCount == 1) "" else "s"} available in this folder."
                            } else {
                                "No wallpaper images found for $currentModeLabel mode. Add favorites from Discover or reload."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        if (uiState.otherModeFavoritesCount > 0) {
                            Button(
                                onClick = { viewModel.toggleMode() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .testTag("switch_mode_favorites_button"),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Icon(Icons.Default.SwapHoriz, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Switch to $otherModeLabel")
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.loadFavoritesFromFolder(uiState.localFolderUri) },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("empty_reload_folder_button"),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Reload")
                            }
                            TextButton(
                                onClick = launchFolderPicker,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("empty_select_folder_button"),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Change Folder")
                            }
                        }
                    }
                }
            }
        } else {
            LazyVerticalGrid(
                // Fixed 3 columns guarantees the requested minimum on phones
                // instead of Adaptive collapsing to 2 on narrow screens.
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("favorites_grid")
            ) {
                items(
                    items = favorites,
                    key = { it.id }
                ) { fav ->
                    FavoriteCard(
                        favorite = fav,
                        deviceAspect = deviceAspect,
                        cachedThumbnail = viewModel::cachedFavoriteThumbnail,
                        prepareThumbnail = viewModel::prepareFavoriteThumbnail,
                        onDeleteClick = { viewModel.deleteFavorite(fav.id) },
                        onItemClick = {
                            viewModel.applyFavoriteAsCurrent(fav)
                            onOpenNowPlaying()
                        },
                        onFindSimilar = {
                            onFindSimilar(fav.id)
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun FavoriteCard(
    favorite: FavoriteWallpaper,
    deviceAspect: Float,
    onDeleteClick: () -> Unit,
    onItemClick: () -> Unit,
    onFindSimilar: () -> Unit,
    cachedThumbnail: (FavoriteWallpaper) -> String? = { null },
    prepareThumbnail: suspend (FavoriteWallpaper) -> String? = { null }
) {
    val effectiveOffset = if (favorite.horizontalOffset in 0f..1f) favorite.horizontalOffset else 0.5f
    val localFilePath = favorite.localFilePath?.takeIf { it.isNotBlank() }
    val localContentSource = when {
        localFilePath?.startsWith("content://") == true -> localFilePath
        favorite.thumbUrl.startsWith("content://") -> favorite.thumbUrl
        else -> null
    }
    val needsLocalThumbnail = localContentSource != null
    // Small provider thumbnails are ideal for grid cards. Local SAF images are
    // handled by the disk-backed ThumbnailCache instead of decoding the original.
    val remoteThumbnail = favorite.thumbUrl
        .takeIf { it.isNotBlank() && !it.startsWith("content://") && it != localFilePath }

    val initialImageUrl = remember(favorite.id, localFilePath, remoteThumbnail) {
        when {
            needsLocalThumbnail -> cachedThumbnail(favorite).orEmpty()
            remoteThumbnail != null -> remoteThumbnail
            else -> favorite.url
        }
    }
    val imageUrl by produceState(
        initialValue = initialImageUrl,
        favorite.id,
        localFilePath,
        remoteThumbnail
    ) {
        if (needsLocalThumbnail) {
            val prepared = prepareThumbnail(favorite)
            value = prepared ?: localContentSource ?: favorite.url
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(deviceAspect)
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable { onItemClick() }
            .testTag("favorite_card_${favorite.id}")
    ) {
        // Grid-sized thumbnail (cache-backed for local SAF images) instead of
        // decoding the full-resolution original for every card.
        PositionedWallpaperImage(
            url = imageUrl,
            // Don't fall back to the full-resolution SAF image while its
            // thumbnail is still being generated; that would duplicate the
            // slow provider read the cache is meant to avoid.
            fallbackUrl = if (needsLocalThumbnail && imageUrl.isBlank()) null else favorite.url,
            horizontalOffset = effectiveOffset,
            modifier = Modifier.fillMaxSize()
        )

        // Bottom-Left: Find similar in Discover
        IconButton(
            onClick = onFindSimilar,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(6.dp)
                .size(34.dp)
                .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                .testTag("fav_find_similar_${favorite.id}"),
            colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White)
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = "Find Similar in Discover",
                modifier = Modifier.size(18.dp)
            )
        }

        // Bottom-Right: Remove favorite (filled heart — already a favorite)
        IconButton(
            onClick = onDeleteClick,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(6.dp)
                .size(34.dp)
                .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                .testTag("fav_delete_button_${favorite.id}"),
            colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White)
        ) {
            Icon(
                imageVector = Icons.Default.Favorite,
                contentDescription = "Remove Favorite",
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.HdrOn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.R
import com.example.data.CapturedPhotoEntity
import com.example.data.LumenRawRepository
import com.example.ui.LumenRawViewModel
import com.example.ui.components.GlassPill
import com.example.ui.theme.GlassBorderSubtle
import com.example.ui.theme.InkPrimary
import com.example.ui.theme.InkSecondary
import com.example.ui.theme.LavenderDeep
import com.example.ui.theme.LavenderPrimary
import com.example.ui.theme.ObsidianBlack
import com.example.ui.theme.ObsidianGlass
import com.example.ui.theme.ObsidianSurface
import java.io.File
import java.util.Locale

@Composable
fun GalleryScreen(
    viewModel: LumenRawViewModel,
    onBack: () -> Unit,
    onSelectPhoto: (String) -> Unit
) {
    val photos by viewModel.photos.collectAsStateWithLifecycle()
    val cachedCurveCount by viewModel.cachedCurveCount.collectAsStateWithLifecycle()

    var isSelectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmBatchDelete by remember { mutableStateOf(false) }

    BackHandler(enabled = isSelectionMode) {
        isSelectionMode = false
        selectedIds = emptySet()
    }

    LaunchedEffect(photos) {
        val validIds = photos.mapTo(HashSet(photos.size)) { it.id }
        val filtered = selectedIds.intersect(validIds)
        if (filtered != selectedIds) {
            selectedIds = filtered
        }
        if (photos.isEmpty() && isSelectionMode) {
            isSelectionMode = false
            selectedIds = emptySet()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Top Glassmorphic Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isSelectionMode) {
                    IconButton(
                        onClick = {
                            isSelectionMode = false
                            selectedIds = emptySet()
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(ObsidianGlass)
                            .testTag("gallery_exit_select_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Exit Group Selection",
                            tint = InkPrimary
                        )
                    }
                    Column {
                        Text(
                            text = "${selectedIds.size} selected",
                            style = MaterialTheme.typography.titleMedium,
                            color = InkPrimary
                        )
                        Text(
                            text = "Tap captures to include",
                            style = MaterialTheme.typography.labelSmall,
                            color = InkSecondary
                        )
                    }
                } else {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(ObsidianGlass)
                            .testTag("gallery_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Back to Viewfinder",
                            tint = InkPrimary
                        )
                    }
                    Column {
                        Text(
                            text = "HDR Radiance Vault",
                            style = MaterialTheme.typography.titleMedium,
                            color = InkPrimary
                        )
                        Text(
                            text = "${photos.size}/${LumenRawRepository.MAX_IN_APP_PHOTOS} in-app · Auto Ultra HDR",
                            style = MaterialTheme.typography.labelSmall,
                            color = InkSecondary
                        )
                    }
                }
            }

            if (isSelectionMode) {
                val allSelected = photos.isNotEmpty() && selectedIds.size == photos.size
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    GlassPill(
                        highlighted = allSelected,
                        onClick = {
                            selectedIds = if (allSelected) emptySet() else photos.mapTo(HashSet()) { it.id }
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("gallery_select_all_button")
                    ) {
                        Text(
                            text = if (allSelected) "None" else "All",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (allSelected) LavenderPrimary else InkPrimary
                        )
                    }

                    IconButton(
                        onClick = { confirmBatchDelete = true },
                        enabled = selectedIds.isNotEmpty(),
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(
                                if (selectedIds.isNotEmpty()) {
                                    MaterialTheme.colorScheme.error.copy(alpha = 0.22f)
                                } else {
                                    ObsidianGlass
                                }
                            )
                            .testTag("gallery_delete_selected_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete Selected Photos",
                            tint = if (selectedIds.isNotEmpty()) {
                                MaterialTheme.colorScheme.error
                            } else {
                                InkSecondary.copy(alpha = 0.45f)
                            }
                        )
                    }
                }
            } else if (photos.isNotEmpty()) {
                GlassPill(
                    onClick = {
                        isSelectionMode = true
                        selectedIds = emptySet()
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("gallery_select_mode_button")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Checklist,
                            contentDescription = "Select Photos to Delete",
                            tint = LavenderPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Select",
                            style = MaterialTheme.typography.labelMedium,
                            color = InkPrimary
                        )
                    }
                }
            } else {
                GlassPill(highlighted = cachedCurveCount > 0) {
                    Text(
                        text = "$cachedCurveCount CACHED CURVES",
                        style = MaterialTheme.typography.labelSmall,
                        color = LavenderPrimary
                    )
                }
            }
        }

        if (photos.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier.widthIn(max = 380.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.empty_gallery_lens_1796889180429),
                        contentDescription = "Empty HDR Gallery Illustration",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                            .clip(RoundedCornerShape(24.dp))
                    )
                    Text(
                        text = stringResource(R.string.gallery_empty_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = InkPrimary,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = stringResource(R.string.gallery_empty_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = InkSecondary,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 160.dp),
                contentPadding = PaddingValues(14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(photos, key = { it.id }) { photo ->
                    val selected = photo.id in selectedIds
                    GalleryPhotoTile(
                        photo = photo,
                        isSelectionMode = isSelectionMode,
                        isSelected = selected,
                        onClick = {
                            if (isSelectionMode) {
                                selectedIds = if (selected) selectedIds - photo.id else selectedIds + photo.id
                            } else {
                                onSelectPhoto(photo.id)
                            }
                        },
                        onLongClick = {
                            if (!isSelectionMode) {
                                isSelectionMode = true
                                selectedIds = setOf(photo.id)
                            } else {
                                selectedIds = if (selected) selectedIds - photo.id else selectedIds + photo.id
                            }
                        }
                    )
                }
            }
        }
    }

    if (confirmBatchDelete && selectedIds.isNotEmpty()) {
        val count = selectedIds.size
        AlertDialog(
            onDismissRequest = { confirmBatchDelete = false },
            containerColor = ObsidianSurface,
            title = {
                Text(
                    text = "Delete $count Selected Capture${if (count == 1) "" else "s"}?",
                    color = InkPrimary
                )
            },
            text = {
                Text(
                    text = "This removes the selected previews and linear radiance bundles from the in-app vault. Photos already auto-saved to your phone gallery stay intact.",
                    color = InkSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmBatchDelete = false
                        val targets = photos.filter { it.id in selectedIds }
                        viewModel.deletePhotos(targets) {
                            isSelectionMode = false
                            selectedIds = emptySet()
                        }
                    },
                    modifier = Modifier.testTag("confirm_batch_delete_button")
                ) {
                    Text("Delete ($count)", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmBatchDelete = false },
                    modifier = Modifier.testTag("cancel_batch_delete_button")
                ) {
                    Text("Cancel", color = LavenderPrimary)
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryPhotoTile(
    photo: CapturedPhotoEntity,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.82f)
            .clip(RoundedCornerShape(18.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .testTag("gallery_photo_${photo.id}"),
        shape = RoundedCornerShape(18.dp),
        color = ObsidianSurface,
        border = BorderStroke(
            width = if (isSelected) 2.5.dp else 1.dp,
            color = if (isSelected) LavenderPrimary else GlassBorderSubtle
        )
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            AsyncImage(
                model = File(photo.jpegPath),
                contentDescription = "Captured HDR Photo",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )

            if (isSelected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(LavenderDeep.copy(alpha = 0.24f))
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, ObsidianBlack.copy(alpha = 0.85f))
                        )
                    )
            )

            // Top badge
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ObsidianGlass)
                    .padding(horizontal = 7.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = if (photo.usedSmartCache) Icons.Outlined.Bolt else Icons.Outlined.HdrOn,
                    contentDescription = null,
                    tint = LavenderPrimary,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = if (photo.usedSmartCache) "SMART" else "BRACKET",
                    style = MaterialTheme.typography.labelSmall,
                    color = InkPrimary
                )
            }

            // Selection checkmark indicator in selection mode
            if (isSelectionMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) ObsidianBlack else ObsidianGlass)
                        .border(
                            width = 1.5.dp,
                            color = if (isSelected) LavenderPrimary else Color.White.copy(alpha = 0.75f),
                            shape = CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = "Selected",
                            tint = LavenderPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }

            // Bottom telemetry
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val mp = (photo.fullWidth.toLong() * photo.fullHeight.toLong()) / 1_000_000.0
                Text(
                    text = String.format(Locale.US, "%.1fMP", mp),
                    style = MaterialTheme.typography.labelSmall,
                    color = InkPrimary
                )
                Text(
                    text = String.format(Locale.US, "%+.1f EV", photo.appliedEvOffset),
                    style = MaterialTheme.typography.labelSmall,
                    color = LavenderPrimary
                )
            }
        }
    }
}

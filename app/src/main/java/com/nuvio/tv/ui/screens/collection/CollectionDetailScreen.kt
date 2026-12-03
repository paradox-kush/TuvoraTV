@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.collection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.components.EmptyScreenState
import com.nuvio.tv.ui.components.FolderCard
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.PosterCardDefaults
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.contentTextDirection
import com.nuvio.tv.ui.util.dpadRepeatThrottle

@Composable
fun CollectionDetailScreen(
    onFolderClick: (collectionId: String, folderId: String) -> Unit,
    viewModel: CollectionDetailViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val collectionId = viewModel.collectionId

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(vertical = NuvioTheme.spacing.xl)
    ) {
        when (val s = state) {
            CollectionDetailUiState.Loading -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) { LoadingIndicator() }

            CollectionDetailUiState.NotFound -> EmptyScreenState(
                title = stringResource(R.string.collection_detail_not_found),
                modifier = Modifier.fillMaxSize()
            )

            is CollectionDetailUiState.Loaded -> {
                Text(
                    text = s.collection.title,
                    modifier = Modifier.padding(horizontal = NuvioTheme.spacing.xxxl),
                    style = MaterialTheme.typography.headlineLarge.copy(
                        textDirection = s.collection.title.contentTextDirection()
                    ),
                    color = NuvioTheme.colors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(NuvioTheme.spacing.xl))

                val posterCardStyle = PosterCardDefaults.Style
                val hasLandscape = s.folders.any { it.tileShape == PosterShape.LANDSCAPE }
                val minCell = if (hasLandscape) posterCardStyle.width * (16f / 9f) else posterCardStyle.width
                val gridState = rememberLazyGridState()
                val focusRequester = remember { FocusRequester() }
                // Remembered by folder id so returning from a folder re-focuses the same card.
                var focusedFolderId by rememberSaveable(collectionId) { mutableStateOf<String?>(null) }
                val targetIndex = s.folders.indexOfFirst { it.id == focusedFolderId }.coerceAtLeast(0)

                LaunchedEffect(s.folders.size) {
                    if (!gridState.layoutInfo.visibleItemsInfo.any { it.index == targetIndex }) {
                        gridState.scrollToItem(targetIndex)
                    }
                    repeat(2) { withFrameNanos { } }
                    runCatching { focusRequester.requestFocus() }
                }

                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Adaptive(minSize = minCell),
                    modifier = Modifier.fillMaxSize().dpadRepeatThrottle(),
                    contentPadding = PaddingValues(
                        start = NuvioTheme.spacing.xxxl,
                        end = NuvioTheme.spacing.xl,
                        top = NuvioTheme.spacing.md,
                        bottom = NuvioTheme.spacing.xxl
                    ),
                    horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.lg)
                ) {
                    itemsIndexed(
                        items = s.folders,
                        key = { _, folder -> "collection_${collectionId}_folder_${folder.id}" }
                    ) { index, folder ->
                        FolderCard(
                            folder = folder,
                            collection = s.collection,
                            posterCardStyle = posterCardStyle,
                            onClick = {
                                focusedFolderId = folder.id
                                onFolderClick(collectionId, folder.id)
                            },
                            onFocused = { focusedFolderId = folder.id },
                            modifier = if (index == targetIndex) Modifier.focusRequester(focusRequester) else Modifier
                        )
                    }
                }
            }
        }
    }
}

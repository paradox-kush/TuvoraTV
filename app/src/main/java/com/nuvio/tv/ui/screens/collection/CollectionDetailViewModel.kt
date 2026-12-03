package com.nuvio.tv.ui.screens.collection

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.ui.components.CollectionRowPolicy
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

sealed interface CollectionDetailUiState {
    data object Loading : CollectionDetailUiState
    data object NotFound : CollectionDetailUiState
    data class Loaded(val collection: Collection, val folders: List<CollectionFolder>) : CollectionDetailUiState
}

/** Backs the "See all" grid of a Home collection row; reads the same store Home reads. */
@HiltViewModel
class CollectionDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    collectionsDataStore: CollectionsDataStore
) : ViewModel() {

    val collectionId: String = savedStateHandle["collectionId"] ?: ""

    val uiState: StateFlow<CollectionDetailUiState> = collectionsDataStore.collections
        .map { collections ->
            val collection = CollectionRowPolicy.find(collections, collectionId)
            val folders = CollectionRowPolicy.gridFolders(collections, collectionId)
            if (collection == null || folders.isEmpty()) {
                CollectionDetailUiState.NotFound
            } else {
                CollectionDetailUiState.Loaded(collection, folders)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CollectionDetailUiState.Loading)
}

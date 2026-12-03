package com.nuvio.tv.ui.components

import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder

/**
 * One decision point for a Home collection row and its "See all" grid, so the grid can never
 * show different folders (or a different order) than the row it was opened from.
 */
object CollectionRowPolicy {

    /** Folders the Home row renders, in row order. */
    fun rowFolders(collection: Collection): List<CollectionFolder> = collection.folders

    /** The row ends with a "See all" tile only when there is more than one folder to browse. */
    fun showSeeAll(collection: Collection): Boolean = rowFolders(collection).size > 1

    /** Same dedupe-by-id (last wins) as the Home pipeline; null when the collection is gone. */
    fun find(collections: List<Collection>, collectionId: String): Collection? =
        collections.lastOrNull { it.id == collectionId }

    /** Folders the See all grid shows: exactly the row's folders; empty for an unknown collection. */
    fun gridFolders(collections: List<Collection>, collectionId: String): List<CollectionFolder> =
        find(collections, collectionId)?.let(::rowFolders).orEmpty()
}

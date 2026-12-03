package com.nuvio.tv.ui.components

import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CollectionRowPolicyTest {

    private fun folder(id: String) = CollectionFolder(id = id, title = id)
    private fun collection(id: String, vararg folderIds: String) =
        Collection(id = id, title = id, folders = folderIds.map(::folder))

    @Test
    fun seeAllHiddenForEmptyCollection() {
        assertEquals("no folders: no See all", false, CollectionRowPolicy.showSeeAll(collection("c")))
    }

    @Test
    fun seeAllHiddenForSingleFolder() {
        assertEquals("one folder: no See all", false, CollectionRowPolicy.showSeeAll(collection("c", "a")))
    }

    @Test
    fun seeAllShownForMoreThanOneFolder() {
        assertEquals("two folders: See all", true, CollectionRowPolicy.showSeeAll(collection("c", "a", "b")))
        assertEquals("fourteen folders: See all", true,
            CollectionRowPolicy.showSeeAll(collection("c", *Array(14) { "f$it" })))
    }

    @Test
    fun gridListEqualsRowListInOrder() {
        val c = collection("c", "z", "a", "m")
        val grid = CollectionRowPolicy.gridFolders(listOf(collection("other", "x"), c), "c")
        assertEquals("grid must match the row folders and order", CollectionRowPolicy.rowFolders(c), grid)
        assertEquals("order preserved", listOf("z", "a", "m"), grid.map { it.id })
    }

    @Test
    fun unknownCollectionGivesEmpty() {
        val grid = CollectionRowPolicy.gridFolders(listOf(collection("c", "a", "b")), "gone")
        assertEquals("unknown collection: empty grid", emptyList<CollectionFolder>(), grid)
        assertNull("unknown collection: not found", CollectionRowPolicy.find(emptyList(), "gone"))
    }

    @Test
    fun duplicateIdsResolveToLastLikeHome() {
        val grid = CollectionRowPolicy.gridFolders(
            listOf(collection("c", "old1", "old2"), collection("c", "new1", "new2")), "c"
        )
        assertEquals("last duplicate wins, as Home dedupes", listOf("new1", "new2"), grid.map { it.id })
    }
}

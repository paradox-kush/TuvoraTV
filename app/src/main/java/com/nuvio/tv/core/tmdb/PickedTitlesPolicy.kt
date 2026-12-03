package com.nuvio.tv.core.tmdb

import com.nuvio.tv.domain.model.PickedTitle
import com.nuvio.tv.domain.model.TmdbCollectionMediaType

/**
 * Pure decisions for the "picked titles" row (provider "titles"): which items make up a page,
 * which TMDB endpoint loads one, and how the per-item results fold back into the row. Kept free of
 * network and Android so it tests without either.
 */
object PickedTitlesPolicy {
    const val PAGE_SIZE = 20
    const val MAX_CONCURRENCY = 6

    enum class Endpoint { MOVIE_DETAILS, TV_DETAILS }

    fun endpointFor(mediaType: TmdbCollectionMediaType): Endpoint = when (mediaType) {
        TmdbCollectionMediaType.MOVIE -> Endpoint.MOVIE_DETAILS
        TmdbCollectionMediaType.TV -> Endpoint.TV_DETAILS
    }

    /** Same type + id shown once; the first occurrence (and so the author's order) wins. */
    fun dedupe(items: List<PickedTitle>): List<PickedTitle> =
        items.distinctBy { it.mediaType to it.tmdbId }

    /** Items of 1-based [page] after de-duplication; empty when the page is past the end. */
    fun pageItems(items: List<PickedTitle>, page: Int): List<PickedTitle> {
        val safePage = page.coerceAtLeast(1)
        return dedupe(items).drop((safePage - 1) * PAGE_SIZE).take(PAGE_SIZE)
    }

    fun hasMore(items: List<PickedTitle>, page: Int): Boolean =
        dedupe(items).size > page.coerceAtLeast(1) * PAGE_SIZE

    /** Keeps request order and drops ids TMDB did not know (null) or that failed. */
    fun <T : Any> keepResolved(results: List<T?>): List<T> = results.filterNotNull()
}

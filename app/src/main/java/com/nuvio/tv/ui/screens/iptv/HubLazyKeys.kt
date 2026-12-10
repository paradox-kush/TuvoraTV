package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.XtreamCategory

/**
 * B288: the hub's LazyColumn keys a category row by its provider id and its LazyRow/Grid keys a card by its
 * id. A provider (or a stored match index built from one) that lists the same category id twice is a
 * duplicate Compose key, which crashes the screen ("Key ... was already used"). Same class as B282.
 * Dedupe at the data layer, first occurrence wins, so the keys the screen uses are unique by construction.
 */
internal fun List<XtreamCategory>.uniqueCategories(): List<XtreamCategory> = distinctBy { it.id }

internal fun List<XtreamHubItem>.uniqueCards(): List<XtreamHubItem> = distinctBy { it.cardId }

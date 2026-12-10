package com.nuvio.tv.ui.components

/**
 * B288: a Lazy list key must be unique or Compose throws "Key ... was already used" and the screen crashes.
 * Provider, add-on and TMDB lists repeat entries (a filmography credits one title per role, an add-on lists a
 * stream or subtitle twice), so a list whose id is its key goes through this first. First occurrence wins and
 * the order is kept. Prefer fixing the data layer; use this where the list is rendered straight from a payload.
 */
internal fun <T, K> List<T>.uniqueForLazyKey(key: (T) -> K): List<T> = distinctBy(key)

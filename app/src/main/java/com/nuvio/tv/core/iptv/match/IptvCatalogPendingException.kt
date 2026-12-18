package com.nuvio.tv.core.iptv.match

/**
 * A playlist could not answer a title lookup because its catalog has not landed on this device yet
 * (still downloading, or the panel cut it off). Shown as "still loading", never as "no streams":
 * a failure is never "empty" (bounded-load rule). Twin of Mobile's IptvCatalogPendingException.
 */
class IptvCatalogPendingException(val playlistName: String) :
    IllegalStateException("$playlistName is still loading its catalog")

/**
 * B336: the catalog download FAILED and is held off by its backoff, so it will not land on its own.
 * Shown as a failed playlist (Retry tries again), never as "still loading". Twin of Mobile's.
 */
class IptvCatalogFailedException(val playlistName: String) :
    IllegalStateException("$playlistName couldn't load its catalog")

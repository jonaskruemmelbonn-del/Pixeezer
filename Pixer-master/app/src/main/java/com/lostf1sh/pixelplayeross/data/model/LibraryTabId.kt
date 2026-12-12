package com.lostf1sh.pixelplayeross.data.model

import androidx.compose.runtime.Immutable

@Immutable
enum class LibraryTabId(
    val storageKey: String,
    val title: String,
    val defaultSort: SortOption
) {
    ALBUMS("ALBUMS", "ALBUMS", SortOption.AlbumTitleAZ),
    ARTISTS("ARTIST", "ARTIST", SortOption.ArtistNameAZ),
    PLAYLISTS("PLAYLISTS", "PLAYLISTS", SortOption.PlaylistNameAZ),
    LIKED("LIKED", "LIKED", SortOption.LikedSongDateLiked),
    PODCASTS("PODCASTS", "PODCASTS", SortOption.PodcastTitleAZ);

    companion object {
        fun fromStorageKey(key: String): LibraryTabId =
            entries.firstOrNull { it.storageKey == key } ?: PLAYLISTS
    }
}

@androidx.annotation.StringRes
fun LibraryTabId.titleRes(): Int = when (this) {
    LibraryTabId.ALBUMS -> com.lostf1sh.pixelplayeross.R.string.lib_tab_albums
    LibraryTabId.ARTISTS -> com.lostf1sh.pixelplayeross.R.string.lib_tab_artists
    LibraryTabId.PLAYLISTS -> com.lostf1sh.pixelplayeross.R.string.lib_tab_playlists
    LibraryTabId.LIKED -> com.lostf1sh.pixelplayeross.R.string.lib_tab_liked
    LibraryTabId.PODCASTS -> com.lostf1sh.pixelplayeross.R.string.lib_tab_podcasts
}

fun String.toLibraryTabIdOrNull(): LibraryTabId? =
    LibraryTabId.entries.firstOrNull { it.storageKey == this }
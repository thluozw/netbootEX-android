package com.thluozw.netbootEX.lan

/** One remote directory listing, owned by the view model so rotation keeps the browser in place. */
data class LanBrowseState(
    val target: LanTarget? = null,
    val directory: String = "",
    val entries: List<RemoteEntry> = emptyList(),
    val loading: Boolean = false,
    val errorCode: String? = null,
)

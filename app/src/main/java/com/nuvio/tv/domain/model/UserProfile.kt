package com.nuvio.tv.domain.model

data class UserProfile(
    val id: Int,
    val name: String,
    val avatarColorHex: String,
    val usesPrimaryAddons: Boolean = false,
    val usesPrimaryPlugins: Boolean = false,
    val avatarId: String? = null,
    val avatarUrl: String? = null,
    val profileBackgroundId: String? = null,
    val profileBackgroundUrl: String? = null,
    /**
     * Kids-profile marker (wire `is_kids`). Today it only turns the Tuvora Assistant off for this
     * profile (design D52); it does NOT filter what can be watched.
     */
    val isKids: Boolean = false
) {
    val isPrimary: Boolean get() = id == 1
}

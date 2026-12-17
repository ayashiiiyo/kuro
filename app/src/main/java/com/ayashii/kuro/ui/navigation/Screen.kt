package com.ayashii.kuro.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import com.ayashii.kuro.R
import com.ayashii.kuro.ui.theme.KuroIcons

/**
 * Tiga tab utama. Vibe bukan tab lagi: ia dibuka sebagai section dari
 * Library (lihat LibraryScreen), jadi tidak ada route "vibe" di sini.
 * Ikon satu gaya: outlined saat tidak aktif, filled saat aktif.
 */
sealed class Screen(
    val route: String,
    @StringRes val titleRes: Int,
    val icon: ImageVector,
    val selectedIcon: ImageVector
) {
    object Home : Screen("home", R.string.tab_home, KuroIcons.Home, KuroIcons.HomeActive)
    object Search : Screen("search", R.string.tab_search, KuroIcons.Search, KuroIcons.SearchActive)
    object Library : Screen("library", R.string.tab_library, KuroIcons.Library, KuroIcons.LibraryActive)

    companion object {
        val bottomNavItems = listOf(Home, Search, Library)
    }
}

package com.ayashii.kuro.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import com.ayashii.kuro.R
import com.ayashii.kuro.ui.icons.KuroIcons

/**
 * Tiga tab utama. Vibe bukan tab lagi: ia dibuka sebagai section dari
 * Library (lihat LibraryScreen), jadi tidak ada route "vibe" di sini.
 * Ikon satu gaya KuroIcons rounded outline; tab aktif memakai varian
 * terisi/tebal subtle dari keluarga yang sama.
 */
sealed class Screen(
    val route: String,
    @StringRes val titleRes: Int,
    val icon: ImageVector,
    val selectedIcon: ImageVector
) {
    object Home : Screen("home", R.string.tab_home, KuroIcons.Home, KuroIcons.HomeFilled)
    object Search : Screen("search", R.string.tab_search, KuroIcons.Search, KuroIcons.SearchSelected)
    object Library : Screen("library", R.string.tab_library, KuroIcons.Library, KuroIcons.LibrarySelected)

    companion object {
        val bottomNavItems = listOf(Home, Search, Library)
    }
}

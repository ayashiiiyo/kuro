package com.ayashii.kuro.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.QueueMusic
import androidx.compose.material.icons.outlined.Search
import androidx.compose.ui.graphics.vector.ImageVector
import com.ayashii.kuro.R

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
    object Home : Screen("home", R.string.tab_home, Icons.Outlined.Home, Icons.Default.Home)
    object Search : Screen("search", R.string.tab_search, Icons.Outlined.Search, Icons.Default.Search)
    object Library : Screen("library", R.string.tab_library, Icons.Outlined.QueueMusic, Icons.Default.QueueMusic)

    companion object {
        val bottomNavItems = listOf(Home, Search, Library)
    }
}

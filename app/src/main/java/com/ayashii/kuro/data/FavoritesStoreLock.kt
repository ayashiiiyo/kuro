package com.ayashii.kuro.data

/**
 * The one lock serializing every writer of the `kuro_favorites`
 * SharedPreferences (`fav_list` / `fav_account_fp`): the ViewModel's
 * favorites persistence and logout/account-switch clear, the widget
 * favorite toggle, and the notification favorite toggle in the
 * playback service.
 *
 * Writers must hold [lock] across their final account
 * generation/fingerprint recheck and the `commit()`/`apply()` that
 * lands the write. That makes check-and-write atomic against the
 * logout clear (which removes `fav_list` under the same lock): a
 * toggle prepared under the previous account either lands before the
 * clear, which then removes it, or observes the new generation
 * inside the lock and writes nothing. Without a shared lock, a
 * toggle that passed its generation check could `apply()` the old
 * account's list after the clear had already removed it.
 */
object FavoritesStoreLock {
    val lock: Any = Any()
}

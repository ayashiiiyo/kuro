package com.ayashii.kuro.data

import android.content.SharedPreferences

/* Self-healing SharedPreferences reads (batch 4, poison-key finding).
   A key stored under the wrong type (older build, OEM restore,
   hand-edit) makes the typed getter throw ClassCastException. On a
   load path that crash repeats on every cold start and the key is
   never removed, because the crash happens first -- the only way out
   was clearing all app data. These getters remove the poisoned key
   and return the caller's default instead, so one bad key costs that
   one value, not the whole store. [onPoison] lets a caller whose
   default is ambiguous (an absent account tag also reads as the
   default) tell "was poisoned" apart from "was absent" and fail
   closed instead of treating the value as unattributed-but-local. */

inline fun SharedPreferences.safeGetString(
    key: String,
    default: String?,
    onPoison: () -> Unit = {}
): String? = try {
    getString(key, default)
} catch (_: ClassCastException) {
    removePoisonedKey(key)
    onPoison()
    default
}

inline fun SharedPreferences.safeGetBoolean(
    key: String,
    default: Boolean,
    onPoison: () -> Unit = {}
): Boolean = try {
    getBoolean(key, default)
} catch (_: ClassCastException) {
    removePoisonedKey(key)
    onPoison()
    default
}

inline fun SharedPreferences.safeGetLong(
    key: String,
    default: Long,
    onPoison: () -> Unit = {}
): Long = try {
    getLong(key, default)
} catch (_: ClassCastException) {
    removePoisonedKey(key)
    onPoison()
    default
}

inline fun SharedPreferences.safeGetInt(
    key: String,
    default: Int,
    onPoison: () -> Unit = {}
): Int = try {
    getInt(key, default)
} catch (_: ClassCastException) {
    removePoisonedKey(key)
    onPoison()
    default
}

inline fun SharedPreferences.safeGetFloat(
    key: String,
    default: Float,
    onPoison: () -> Unit = {}
): Float = try {
    getFloat(key, default)
} catch (_: ClassCastException) {
    removePoisonedKey(key)
    onPoison()
    default
}

inline fun SharedPreferences.safeGetStringSet(
    key: String,
    default: Set<String>?,
    onPoison: () -> Unit = {}
): Set<String>? = try {
    getStringSet(key, default)
} catch (_: ClassCastException) {
    removePoisonedKey(key)
    onPoison()
    default
}

fun SharedPreferences.removePoisonedKey(key: String) {
    runCatching { edit().remove(key).apply() }
}

/* Corrupt-value quarantine, shared by the collection stores. The raw
   unparseable value is preserved under [backupKey] before any later
   save overwrites the main key, so the data stays recoverable instead
   of being silently replaced by an empty collection. Two bounded
   slots: the first corrupt copy is kept in the primary slot and a
   later, different corrupt value rotates into "<backupKey>_2"
   (replacing the older secondary), so a second corruption is not
   silently overwritten either, while the backup can never grow past
   two capped copies. [scrub] runs before anything is stored (callers
   strip signed googlevideo URLs, which must not sit in a permanent
   backup) and also re-scrubs a backup an older build wrote verbatim.
   A backup slot itself stored under the wrong type is removed by the
   safe getter, so quarantine can write again instead of failing
   forever. Values are capped: a multi-megabyte corrupt blob is kept
   as a prefix, enough to recover the ids in it, instead of doubling
   the prefs file without bound. */
fun SharedPreferences.quarantineCorruptValue(
    backupKey: String,
    raw: String,
    scrub: (String) -> String = { it },
    commit: Boolean = false
) {
    runCatching {
        val scrubbed = scrub(raw).take(MAX_QUARANTINE_CHARS)
        val primary = scrubbedBackupValue(backupKey, scrub, commit)
        if (primary == scrubbed) return@runCatching
        if (primary == null) {
            writeBackupValue(backupKey, scrubbed, commit)
            return@runCatching
        }
        val secondaryKey = backupKey + QUARANTINE_SECONDARY_SUFFIX
        val secondary = scrubbedBackupValue(secondaryKey, scrub, commit)
        if (secondary != scrubbed) {
            writeBackupValue(secondaryKey, scrubbed, commit)
        }
    }
}

/* Scrub pre-existing quarantine backups (both slots) in place, for
   stores that scrub proactively at init: a backup written verbatim by
   an older build must not keep a signed URL until some future corrupt
   value happens to quarantine again. A poisoned slot is removed. */
fun SharedPreferences.scrubQuarantinedValues(
    backupKey: String,
    scrub: (String) -> String,
    commit: Boolean = false
) {
    runCatching { scrubbedBackupValue(backupKey, scrub, commit) }
    runCatching {
        scrubbedBackupValue(backupKey + QUARANTINE_SECONDARY_SUFFIX, scrub, commit)
    }
}

private fun SharedPreferences.scrubbedBackupValue(
    backupKey: String,
    scrub: (String) -> String,
    commit: Boolean
): String? {
    val existing = safeGetString(backupKey, null) ?: return null
    val scrubbed = scrub(existing).take(MAX_QUARANTINE_CHARS)
    if (scrubbed != existing) {
        writeBackupValue(backupKey, scrubbed, commit)
    }
    return scrubbed
}

private fun SharedPreferences.writeBackupValue(
    backupKey: String,
    value: String,
    commit: Boolean
) {
    val editor = edit().putString(backupKey, value)
    if (commit) editor.commit() else editor.apply()
}

private const val QUARANTINE_SECONDARY_SUFFIX = "_2"
private const val MAX_QUARANTINE_CHARS = 4 * 1024 * 1024

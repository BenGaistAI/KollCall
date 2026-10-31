package com.example.kollcall.missedcalls

import android.content.Context
import androidx.core.content.edit

/**
 * Stores the call-log IDs the user has already acted on (✓ or ✗ on a card),
 * so they never resurface. Keyed by ID -> the call's own timestamp, so
 * pruneable entries (calls that have aged out of the lookback window anyway)
 * can be dropped without needing to re-query the real call log.
 */
object MissedCallsPrefs {

    private const val PREFS_NAME = "missed_calls_prefs"
    private const val KEY_HANDLED = "handled_entries"

    fun markHandled(context: Context, entries: List<MissedCallEntry>, lookbackMillis: Long) {
        val current = loadHandled(context).toMutableMap()
        for (entry in entries) current[entry.id] = entry.timestampMillis
        saveHandled(context, pruneOld(current, lookbackMillis))
    }

    /** Also opportunistically prunes and persists the pruned result. */
    fun handledIds(context: Context, lookbackMillis: Long): Set<Long> {
        val handled = loadHandled(context)
        val pruned = pruneOld(handled, lookbackMillis)
        if (pruned.size != handled.size) saveHandled(context, pruned)
        return pruned.keys
    }

    private fun pruneOld(entries: Map<Long, Long>, lookbackMillis: Long): Map<Long, Long> {
        val cutoff = System.currentTimeMillis() - lookbackMillis
        return entries.filterValues { it >= cutoff }
    }

    private fun loadHandled(context: Context): Map<Long, Long> {
        val raw = prefs(context).getString(KEY_HANDLED, "") ?: ""
        if (raw.isBlank()) return emptyMap()
        return raw.split(",").mapNotNull { pair ->
            val parts = pair.split(":")
            if (parts.size != 2) return@mapNotNull null
            val id = parts[0].toLongOrNull() ?: return@mapNotNull null
            val timestamp = parts[1].toLongOrNull() ?: return@mapNotNull null
            id to timestamp
        }.toMap()
    }

    private fun saveHandled(context: Context, map: Map<Long, Long>) {
        val raw = map.entries.joinToString(",") { "${it.key}:${it.value}" }
        prefs(context).edit { putString(KEY_HANDLED, raw) }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

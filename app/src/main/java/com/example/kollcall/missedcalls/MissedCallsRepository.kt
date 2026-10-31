package com.example.kollcall.missedcalls

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.util.concurrent.TimeUnit

/** One missed call within a group - the pieces needed to mark it handled and prune it later. */
data class MissedCallEntry(val id: Long, val timestampMillis: Long)

/** One card: all missed calls from the same caller since the last time they were resolved. */
data class MissedCallGroup(
    val phoneNumber: String,
    val contactName: String?,
    val calls: List<MissedCallEntry>
) {
    val count: Int get() = calls.size
    val mostRecentMillis: Long get() = calls.maxOf { it.timestampMillis }
    val callLogIds: List<Long> get() = calls.map { it.id }
}

/**
 * Everything that touches CallLog.Calls lives in this package so the whole
 * missed-calls feature can be dropped for a Google Play build (which
 * restricts call log access) by deleting this package plus its handful of
 * call sites in MainActivity.
 */
object MissedCallsRepository {

    val LOOKBACK_MILLIS: Long = TimeUnit.DAYS.toMillis(7)

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Missed calls from the last [LOOKBACK_MILLIS], excluding ones already
     * marked handled and ones resolved by a later answered/outgoing call to
     * the same number, grouped by caller and sorted newest-first.
     */
    fun loadMissedCallGroups(context: Context): List<MissedCallGroup> {
        if (!hasPermission(context)) return emptyList()

        val now = System.currentTimeMillis()
        val cutoff = now - LOOKBACK_MILLIS

        val missedCalls = queryMissedCalls(context, cutoff)
        if (missedCalls.isEmpty()) return emptyList()

        val handledIds = MissedCallsPrefs.handledIds(context, LOOKBACK_MILLIS)
        val unhandled = missedCalls.filterNot { handledIds.contains(it.id) }
        if (unhandled.isEmpty()) return emptyList()

        val latestResolvingCallByNumber = queryLatestResolvingCallByNumber(context, cutoff)
        val unresolved = unhandled.filterNot { call ->
            val latest = latestResolvingCallByNumber[normalizePhoneNumber(call.number)]
            latest != null && latest > call.timestampMillis
        }
        if (unresolved.isEmpty()) return emptyList()

        return unresolved
            .groupBy { normalizePhoneNumber(it.number) }
            .map { (_, calls) ->
                val displayNumber = calls.first().number
                MissedCallGroup(
                    phoneNumber = displayNumber,
                    contactName = lookupContactName(context, displayNumber),
                    calls = calls.map { MissedCallEntry(it.id, it.timestampMillis) }
                )
            }
            .sortedByDescending { it.mostRecentMillis }
    }

    private data class RawCall(val id: Long, val number: String, val timestampMillis: Long)

    private fun queryMissedCalls(context: Context, cutoffMillis: Long): List<RawCall> {
        val results = mutableListOf<RawCall>()
        val cursor = context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.DATE),
            "${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.DATE} >= ?",
            arrayOf(CallLog.Calls.MISSED_TYPE.toString(), cutoffMillis.toString()),
            "${CallLog.Calls.DATE} DESC"
        )
        cursor?.use {
            val idIdx = it.getColumnIndex(CallLog.Calls._ID)
            val numberIdx = it.getColumnIndex(CallLog.Calls.NUMBER)
            val dateIdx = it.getColumnIndex(CallLog.Calls.DATE)
            if (idIdx < 0 || numberIdx < 0 || dateIdx < 0) return@use
            while (it.moveToNext()) {
                val number = it.getString(numberIdx)?.trim().orEmpty()
                if (number.isEmpty()) continue
                results.add(RawCall(it.getLong(idIdx), number, it.getLong(dateIdx)))
            }
        }
        return results
    }

    /**
     * normalized number -> latest DATE among answered-incoming/outgoing
     * calls since [cutoffMillis]. A missed call older than this (for its own
     * number) has since been resolved by a real call.
     */
    private fun queryLatestResolvingCallByNumber(context: Context, cutoffMillis: Long): Map<String, Long> {
        val latest = HashMap<String, Long>()
        val cursor = context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE),
            "${CallLog.Calls.TYPE} IN (?, ?) AND ${CallLog.Calls.DATE} >= ?",
            arrayOf(
                CallLog.Calls.INCOMING_TYPE.toString(),
                CallLog.Calls.OUTGOING_TYPE.toString(),
                cutoffMillis.toString()
            ),
            null
        )
        cursor?.use {
            val numberIdx = it.getColumnIndex(CallLog.Calls.NUMBER)
            val dateIdx = it.getColumnIndex(CallLog.Calls.DATE)
            if (numberIdx < 0 || dateIdx < 0) return@use
            while (it.moveToNext()) {
                val number = it.getString(numberIdx)?.trim().orEmpty()
                if (number.isEmpty()) continue
                val key = normalizePhoneNumber(number)
                val date = it.getLong(dateIdx)
                val previous = latest[key]
                if (previous == null || date > previous) latest[key] = date
            }
        }
        return latest
    }

    private fun lookupContactName(context: Context, phoneNumber: String): String? {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return null

        val uri: Uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(phoneNumber)
        )
        val cursor = context.contentResolver.query(
            uri,
            arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
            null,
            null,
            null
        )
        return cursor?.use {
            val nameIdx = it.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
            if (nameIdx < 0 || !it.moveToFirst()) null else it.getString(nameIdx)?.trim()
        }
    }

    /**
     * Strips formatting and unifies Israeli country-code prefixes
     * (+972 / 00972 / 972) to a local 0-prefixed number, so "+972501234567"
     * and "0501234567" group together and compare as the same caller.
     */
    fun normalizePhoneNumber(number: String): String {
        var digits = number.filter { it.isDigit() }
        digits = when {
            digits.startsWith("00972") -> "0" + digits.removePrefix("00972")
            digits.startsWith("972") && digits.length > 9 -> "0" + digits.removePrefix("972")
            else -> digits
        }
        return digits
    }
}

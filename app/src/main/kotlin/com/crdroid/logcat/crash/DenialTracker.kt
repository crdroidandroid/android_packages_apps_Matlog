/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.crdroid.logcat.crash

import android.content.Context
import androidx.preference.PreferenceManager
import com.crdroid.logcat.R
import com.crdroid.logcat.data.LogLine

// counts SELinux denials in memory and writes them out in batches
class DenialTracker(context: Context) {

    class Pending(
        var event: DenialEvent,
        val permissions: MutableSet<String>,
        val lines: MutableList<String>,
        var count: Int,
        val firstSeen: Long,
        var lastSeen: Long,
    )

    private val repository = CrashRepository.get(context.applicationContext)
    private val pending = LinkedHashMap<String, Pending>()

    // last counted timestamp per fingerprint, so lines replayed after a restart are not counted again
    private val lastTimestamps = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > MAX_CACHED
    }
    private val muted = HashSet<String>()
    private var lastFlush = 0L

    fun process(line: LogLine) {
        val event = DenialParser.parse(line) ?: return
        val fingerprint = event.fingerprint
        if (fingerprint in muted) return
        val last = lastTimestamps[fingerprint] ?: repository.denialState(fingerprint)?.let { (timestamp, isMuted) ->
            if (isMuted) {
                muted += fingerprint
                return
            }
            timestamp
        }
        if (last != null && event.timestamp.isNotEmpty() && event.timestamp < last) return
        if (event.timestamp.isNotEmpty()) lastTimestamps[fingerprint] = event.timestamp

        val now = System.currentTimeMillis()
        val entry = pending[fingerprint]
        if (entry == null) {
            pending[fingerprint] = Pending(event, event.permissions.toMutableSet(), mutableListOf(event.line), 1, now, now)
        } else {
            entry.event = event
            entry.permissions += event.permissions
            if (event.line !in entry.lines && entry.lines.size < CrashRepository.MAX_DENIAL_LINES) entry.lines += event.line
            entry.count++
            entry.lastSeen = now
        }
    }

    fun onIdle(now: Long) {
        if (pending.isNotEmpty() && now - lastFlush >= FLUSH_INTERVAL_MS) flush(now)
    }

    private fun flush(now: Long) {
        lastFlush = now
        val batch = pending.values.toList()
        pending.clear()
        batch.forEach { repository.recordDenial(it) }
        repository.notifyDenialsChanged()
    }

    companion object {
        private const val FLUSH_INTERVAL_MS = 3000L
        private const val MAX_CACHED = 1024

        fun isBackgroundEnabled(context: Context): Boolean =
            PreferenceManager.getDefaultSharedPreferences(context).getBoolean(
                context.getString(R.string.matlog_pref_denial_monitor), false
            )
    }
}

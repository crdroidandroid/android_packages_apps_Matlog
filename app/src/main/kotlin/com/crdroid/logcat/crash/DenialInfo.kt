/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.crdroid.logcat.crash

import com.crdroid.logcat.data.LogLine

data class DenialInfo(
    val id: Long,
    val owner: String,
    val isApp: Boolean,
    val process: String,
    val scontext: String,
    val tcontext: String,
    val tclass: String,
    val permissions: List<String>,
    val permissive: Boolean,
    val count: Int,
    val firstSeen: Long,
    val lastSeen: Long,
    val muted: Boolean,
    val log: String = "",
) {
    val sourceType: String
        get() = contextType(scontext)

    val targetType: String
        get() = contextType(tcontext)

    val rule: String
        get() = allowRule(sourceType, targetType, tclass, permissions)
}

class DenialEvent(
    val fingerprint: String,
    val owner: String,
    val isApp: Boolean,
    val process: String,
    val scontext: String,
    val tcontext: String,
    val tclass: String,
    val permissions: Set<String>,
    val permissive: Boolean,
    val timestamp: String,
    val line: String,
)

object DenialParser {

    private val AVC = Regex("avc:\\s+denied\\s+\\{([^}]*)\\}")
    private val FIELD = Regex("(\\w+)=(\"[^\"]*\"|\\S+)")

    fun parse(line: LogLine): DenialEvent? {
        if (line.logLevel == -1 || line.isKernel) return null
        val output = line.logOutput ?: return null
        val avc = AVC.find(output) ?: return null
        val fields = FIELD.findAll(output, avc.range.last).associate {
            it.groupValues[1] to it.groupValues[2].removeSurrounding("\"")
        }
        val scontext = fields["scontext"] ?: return null
        val tcontext = fields["tcontext"] ?: return null
        val tclass = fields["tclass"] ?: return null
        val permissions = avc.groupValues[1].trim().split(WHITESPACE).filter { it.isNotEmpty() }.toSortedSet()
        if (permissions.isEmpty()) return null

        val process = fields["comm"] ?: line.tag?.trim().orEmpty()
        // logd tags app processes with app=, system apps fall back to the log uid
        val app = fields["app"] ?: line.packageName?.takeIf { contextType(scontext).endsWith("_app") }
        val owner = app ?: process.ifEmpty { contextType(scontext) }
        val sourceType = contextType(scontext)
        val targetType = contextType(tcontext)
        return DenialEvent(
            fingerprint = listOf(owner, sourceType, targetType, tclass).joinToString("|"),
            owner = owner,
            isApp = app != null,
            process = process,
            scontext = scontext,
            tcontext = tcontext,
            tclass = tclass,
            permissions = permissions,
            permissive = fields["permissive"] == "1",
            timestamp = line.timestamp.orEmpty(),
            line = line.originalLine.orEmpty(),
        )
    }

    private val WHITESPACE = Regex("\\s+")
}

// u:r:untrusted_app:s0:c12,c257 -> untrusted_app
fun contextType(context: String): String = context.split(':').getOrNull(2) ?: context

fun allowRule(source: String, target: String, tclass: String, permissions: Collection<String>): String {
    val perms = if (permissions.size == 1) permissions.first() else permissions.joinToString(" ", "{ ", " }")
    return "allow $source ${if (target == source) "self" else target}:$tclass $perms;"
}

package com.easysavevideo.commons.rules

import com.easysavevideo.commons.isWellFormedUnicode

/**
 * Linear-time, allocation-bounded parser for source-reported duration text.
 * Supports "HH:MM:SS", "MM:SS", seconds (with optional trailing "s"), and ISO-8601 "PT#H#M#S".
 * No regular expressions or unbounded recursion are used.
 */
internal object DeclarativeDurationParser {
    private const val MAX_LENGTH = 64
    private const val MAX_DURATION_MS = 86_400_000L * 365L // 1 year cap prevents Long overflow.

    fun parseMillis(raw: String): Long? {
        if (raw.length > MAX_LENGTH * 2 || !isWellFormedUnicode(raw)) return null
        val text = raw.trim()
        if (text.isEmpty() || text.length > MAX_LENGTH || text.any { it.isISOControl() }) return null
        return when {
            text.startsWith("PT", ignoreCase = true) -> parseIso8601(text)
            ':' in text -> parseColonSeparated(text)
            else -> parseSeconds(text)
        }?.takeIf { it in 1L..MAX_DURATION_MS }
    }

    private fun parseIso8601(text: String): Long? {
        if (text.length < 4) return null
        var index = 2
        var seenH = false
        var seenM = false
        var seenS = false
        var totalMs = 0L
        while (index < text.length) {
            val numberStart = index
            while (index < text.length && text[index] in '0'..'9') index++
            if (index == numberStart || index - numberStart > 9 || index >= text.length) return null
            val whole = parseDigits(text, numberStart, index) ?: return null
            var fracMs = 0L
            var hasFraction = false
            if (text[index] == '.' || text[index] == ',') {
                hasFraction = true
                index++
                val fracStart = index
                while (index < text.length && text[index] in '0'..'9') index++
                if (index == fracStart || index - fracStart > 6 || index >= text.length) return null
                fracMs = parseFractionMillis(text, fracStart, index)
            }
            when (text[index++]) {
                'H', 'h' -> {
                    if (seenH || seenM || seenS || hasFraction) return null
                    seenH = true
                    totalMs = addScaled(totalMs, whole, 3_600_000L) ?: return null
                }
                'M', 'm' -> {
                    if (seenM || seenS || hasFraction) return null
                    seenM = true
                    totalMs = addScaled(totalMs, whole, 60_000L) ?: return null
                }
                'S', 's' -> {
                    if (seenS) return null
                    seenS = true
                    totalMs = addScaled(totalMs, whole, 1_000L) ?: return null
                    totalMs = safeAdd(totalMs, fracMs) ?: return null
                }
                else -> return null
            }
        }
        return if (seenH || seenM || seenS) totalMs else null
    }

    private fun parseColonSeparated(text: String): Long? {
        val parts = text.split(':')
        if (parts.size !in 2..3 || parts.any { it.isEmpty() || it.length > 10 }) return null
        val hours: Long
        val minutes: Long
        val secondsPart: String
        if (parts.size == 3) {
            hours = parseDigits(parts[0], 0, parts[0].length)?.takeIf { parts[0].length <= 6 && it <= 9999L } ?: return null
            minutes = parseDigits(parts[1], 0, parts[1].length)?.takeIf { parts[1].length in 1..2 && it in 0L..59L } ?: return null
            secondsPart = parts[2]
        } else {
            hours = 0L
            minutes = parseDigits(parts[0], 0, parts[0].length)?.takeIf { parts[0].length <= 6 && it <= 999_999L } ?: return null
            secondsPart = parts[1]
        }
        val (seconds, fracMs) = parseSecondsAndFraction(secondsPart, maxWhole = 59L, maxWholeDigits = 2) ?: return null
        var total = addScaled(0L, hours, 3_600_000L) ?: return null
        total = addScaled(total, minutes, 60_000L) ?: return null
        total = addScaled(total, seconds, 1_000L) ?: return null
        return safeAdd(total, fracMs)
    }

    private fun parseSeconds(text: String): Long? {
        val core = if (text.endsWith('s') || text.endsWith('S')) text.dropLast(1) else text
        if (core.isEmpty()) return null
        val (seconds, fracMs) = parseSecondsAndFraction(core, maxWhole = MAX_DURATION_MS / 1_000L, maxWholeDigits = 10) ?: return null
        val total = addScaled(0L, seconds, 1_000L) ?: return null
        return safeAdd(total, fracMs)
    }

    private fun parseSecondsAndFraction(value: String, maxWhole: Long, maxWholeDigits: Int): Pair<Long, Long>? {
        val dot = value.indexOf('.')
        val wholeEnd = if (dot >= 0) dot else value.length
        if (wholeEnd !in 1..maxWholeDigits) return null
        val whole = parseDigits(value, 0, wholeEnd)?.takeIf { it <= maxWhole } ?: return null
        val fracMs = if (dot >= 0) {
            val fracStart = dot + 1
            if (value.length - fracStart !in 1..6) return null
            for (i in fracStart until value.length) if (value[i] !in '0'..'9') return null
            parseFractionMillis(value, fracStart, value.length)
        } else 0L
        return whole to fracMs
    }

    private fun parseDigits(text: String, start: Int, end: Int): Long? {
        if (start >= end) return null
        var acc = 0L
        for (i in start until end) {
            val digit = text[i] - '0'
            if (digit !in 0..9) return null
            if (acc > (MAX_DURATION_MS - digit) / 10L) return null
            acc = acc * 10L + digit
        }
        return acc
    }

    private fun parseFractionMillis(text: String, start: Int, end: Int): Long {
        var ms = 0L
        var weight = 100L
        for (i in start until minOf(end, start + 3)) {
            ms += (text[i] - '0') * weight
            weight /= 10L
        }
        return ms
    }

    private fun addScaled(base: Long, count: Long, scale: Long): Long? {
        if (count > MAX_DURATION_MS / scale) return null
        return safeAdd(base, count * scale)
    }

    private fun safeAdd(a: Long, b: Long): Long? =
        if (a > MAX_DURATION_MS - b) null else a + b
}

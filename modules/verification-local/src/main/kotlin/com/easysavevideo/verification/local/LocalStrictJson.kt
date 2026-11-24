package com.easysavevideo.verification.local

/** Bounded recursive-descent JSON reader for static JSON-LD inspection. Never throws out. */
internal sealed interface LocalJson {
    data class Obj(val fields: Map<String, LocalJson>) : LocalJson
    data class Arr(val values: List<LocalJson>) : LocalJson
    data class Str(val value: String) : LocalJson
    data class Num(val raw: String) : LocalJson
    data class Bool(val value: Boolean) : LocalJson
    data object Nil : LocalJson
}

internal class LocalStrictJson private constructor(private val input: String) {
    private class InvalidJson : RuntimeException()
    private var offset = 0
    private var nodes = 0

    private fun read(): LocalJson {
        val result = value(0)
        whitespace()
        if (offset != input.length) throw InvalidJson()
        return result
    }

    private fun value(depth: Int): LocalJson {
        if (depth > MAX_DEPTH || ++nodes > MAX_NODES) throw InvalidJson()
        whitespace()
        if (offset == input.length) throw InvalidJson()
        return when (input[offset]) {
            '{' -> {
                offset++
                whitespace()
                val fields = linkedMapOf<String, LocalJson>()
                if (take('}')) LocalJson.Obj(fields) else {
                    do {
                        whitespace()
                        val key = string()
                        if (key.length > MAX_KEY_LEN || fields.size >= MAX_OBJECT_FIELDS) throw InvalidJson()
                        whitespace()
                        expect(':')
                        fields[key] = value(depth + 1)
                        whitespace()
                    } while (take(','))
                    expect('}')
                    LocalJson.Obj(fields)
                }
            }
            '[' -> {
                offset++
                whitespace()
                val values = mutableListOf<LocalJson>()
                if (take(']')) LocalJson.Arr(values) else {
                    do {
                        values += value(depth + 1)
                        whitespace()
                    } while (take(','))
                    expect(']')
                    LocalJson.Arr(values)
                }
            }
            '"' -> LocalJson.Str(string())
            't' -> { literal("true"); LocalJson.Bool(true) }
            'f' -> { literal("false"); LocalJson.Bool(false) }
            'n' -> { literal("null"); LocalJson.Nil }
            '-', in '0'..'9' -> number()
            else -> throw InvalidJson()
        }
    }

    private fun string(): String {
        expect('"')
        val out = StringBuilder()
        while (offset < input.length) {
            val char = input[offset++]
            when {
                char == '"' -> return out.toString()
                char == '\\' -> {
                    if (offset == input.length) throw InvalidJson()
                    when (val escaped = input[offset++]) {
                        '"', '\\', '/' -> out.append(escaped)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            val unit = unicode()
                            when {
                                unit.isHighSurrogate() -> {
                                    expect('\\')
                                    expect('u')
                                    val low = unicode()
                                    if (!low.isLowSurrogate()) throw InvalidJson()
                                    out.append(unit).append(low)
                                }
                                unit.isLowSurrogate() -> throw InvalidJson()
                                else -> out.append(unit)
                            }
                        }
                        else -> throw InvalidJson()
                    }
                }
                char.code < 32 -> throw InvalidJson()
                char.isHighSurrogate() -> {
                    if (offset == input.length || !input[offset].isLowSurrogate()) throw InvalidJson()
                    out.append(char).append(input[offset++])
                }
                char.isLowSurrogate() -> throw InvalidJson()
                else -> out.append(char)
            }
            if (out.length > MAX_STRING_LEN) throw InvalidJson()
        }
        throw InvalidJson()
    }

    private fun unicode(): Char {
        if (input.length - offset < 4) throw InvalidJson()
        val digits = input.substring(offset, offset + 4)
        if (digits.any { it !in "0123456789abcdefABCDEF" }) throw InvalidJson()
        val number = digits.toIntOrNull(16) ?: throw InvalidJson()
        offset += 4
        return number.toChar()
    }

    private fun number(): LocalJson.Num {
        val start = offset
        take('-')
        if (!take('0')) {
            if (offset == input.length || input[offset] !in '1'..'9') throw InvalidJson()
            while (offset < input.length && input[offset] in '0'..'9') {
                if (offset - start > 64) throw InvalidJson()
                offset++
            }
        }
        if (take('.')) {
            val digits = offset
            while (offset < input.length && input[offset] in '0'..'9') {
                if (offset - start > 64) throw InvalidJson()
                offset++
            }
            if (digits == offset) throw InvalidJson()
        }
        if (offset < input.length && input[offset] in "eE") {
            offset++
            if (offset < input.length && input[offset] in "+-") offset++
            val digits = offset
            while (offset < input.length && input[offset] in '0'..'9') {
                if (offset - start > 64) throw InvalidJson()
                offset++
            }
            if (digits == offset) throw InvalidJson()
        }
        if (offset - start > 64) throw InvalidJson()
        return LocalJson.Num(input.substring(start, offset))
    }

    private fun whitespace() {
        while (offset < input.length && input[offset] in " \r\n\t") offset++
    }

    private fun literal(text: String) {
        if (!input.startsWith(text, offset)) throw InvalidJson()
        offset += text.length
    }

    private fun take(char: Char): Boolean =
        if (offset < input.length && input[offset] == char) { offset++; true } else false

    private fun expect(char: Char) {
        if (!take(char)) throw InvalidJson()
    }

    companion object {
        const val MAX_SCRIPT_CHARS = 131_072
        private const val MAX_DEPTH = 16
        private const val MAX_NODES = 20_000
        private const val MAX_STRING_LEN = 65_536
        private const val MAX_KEY_LEN = 128
        private const val MAX_OBJECT_FIELDS = 1024

        fun parseOrNull(raw: String): LocalJson? {
            if (raw.length > MAX_SCRIPT_CHARS) return null
            return try {
                LocalStrictJson(raw).read()
            } catch (_: InvalidJson) {
                null
            }
        }
    }
}

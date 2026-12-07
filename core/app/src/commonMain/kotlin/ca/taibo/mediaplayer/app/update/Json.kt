package ca.taibo.mediaplayer.app.update

/**
 * Just enough JSON to read GitHub's release answers: objects become maps, arrays lists, numbers
 * doubles, and the rest strings, booleans or null. Throws [IllegalArgumentException] on bad input.
 */
internal object Json {
    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value()
        reader.skipSpace()
        require(reader.done) { "Unexpected text after JSON at ${reader.pos}" }
        return value
    }

    private class Reader(val s: String) {
        var pos = 0
        val done get() = pos >= s.length

        fun skipSpace() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun value(): Any? {
            skipSpace()
            require(!done) { "JSON ended early" }
            return when (val ch = s[pos]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (ch == '-' || ch.isDigit()) number() else throw IllegalArgumentException("Unexpected '$ch' at $pos")
            }
        }

        private fun literal(word: String, value: Any?): Any? {
            require(s.startsWith(word, pos)) { "Unexpected text at $pos" }
            pos += word.length
            return value
        }

        private fun obj(): Map<String, Any?> {
            pos++
            val map = LinkedHashMap<String, Any?>()
            skipSpace()
            if (s.getOrNull(pos) == '}') return map.also { pos++ }
            while (true) {
                skipSpace()
                require(s.getOrNull(pos) == '"') { "Expected a key at $pos" }
                val key = string()
                skipSpace()
                require(s.getOrNull(pos) == ':') { "Expected ':' at $pos" }
                pos++
                map[key] = value()
                skipSpace()
                when (s.getOrNull(pos)) {
                    ',' -> pos++
                    '}' -> return map.also { pos++ }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun array(): List<Any?> {
            pos++
            val list = ArrayList<Any?>()
            skipSpace()
            if (s.getOrNull(pos) == ']') return list.also { pos++ }
            while (true) {
                list += value()
                skipSpace()
                when (s.getOrNull(pos)) {
                    ',' -> pos++
                    ']' -> return list.also { pos++ }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun string(): String {
            pos++
            val out = StringBuilder()
            while (true) {
                require(!done) { "Unterminated string" }
                when (val ch = s[pos++]) {
                    '"' -> return out.toString()
                    '\\' -> {
                        require(!done) { "Unterminated string" }
                        when (val e = s[pos++]) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                require(pos + 4 <= s.length) { "Bad \\u escape" }
                                out.append(s.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Bad escape '\\$e'")
                        }
                    }
                    else -> out.append(ch)
                }
            }
        }

        private fun number(): Double {
            val start = pos
            while (pos < s.length && (s[pos].isDigit() || s[pos] in "+-.eE")) pos++
            return s.substring(start, pos).toDoubleOrNull() ?: throw IllegalArgumentException("Bad number at $start")
        }
    }
}

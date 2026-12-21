package com.tuhin118.morvax.capability.validation

import java.security.MessageDigest
import java.util.TreeMap

sealed interface CanonicalJsonValue {
    data class Obj(val entries: Map<String, CanonicalJsonValue>) : CanonicalJsonValue
    data class Arr(val items: List<CanonicalJsonValue>) : CanonicalJsonValue
    data class Str(val value: String) : CanonicalJsonValue
    data class Num(val canonicalText: String) : CanonicalJsonValue
    data class Bool(val value: Boolean) : CanonicalJsonValue
    data object NullVal : CanonicalJsonValue
}

object JsonCanonicalizer {

    const val INTEGRITY_FIELD_NAME = "integritySha256"

    /**
     * Produces a deterministic canonical JSON string:
     * - Strips top-level `integritySha256` before hashing
     * - Sorts all JSON object keys lexicographically by UTF-16 code unit order
     * - Preserves JSON array order
     * - Uses compact formatting with zero insignificant whitespace
     * - Normalizes string escaping strictly per RFC 8259
     */
    fun canonicalizeWithoutIntegrityField(root: CanonicalJsonValue.Obj): String {
        val filteredRoot = CanonicalJsonValue.Obj(
            root.entries.filterKeys { it != INTEGRITY_FIELD_NAME }
        )
        val sb = StringBuilder(512)
        appendCanonical(filteredRoot, sb)
        return sb.toString()
    }

    /**
     * Computes SHA-256 over the canonical JSON UTF-8 bytes.
     * Note: This provides storage integrity / tampering detection ONLY,
     * NOT publisher authenticity or digital signature verification.
     */
    fun computeSha256Hex(canonicalJson: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonicalJson.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            hex.append(HEX_CHARS[v ushr 4])
            hex.append(HEX_CHARS[v and 0x0F])
        }
        return hex.toString()
    }

    fun digestsMatchConstantTime(expectedHex: String, actualHex: String): Boolean {
        val a = expectedHex.toByteArray(Charsets.US_ASCII)
        val b = actualHex.toByteArray(Charsets.US_ASCII)
        return MessageDigest.isEqual(a, b)
    }

    private fun appendCanonical(value: CanonicalJsonValue, out: StringBuilder) {
        when (value) {
            is CanonicalJsonValue.Obj -> {
                val sorted = TreeMap<String, CanonicalJsonValue>(value.entries)
                out.append('{')
                var first = true
                for ((k, v) in sorted) {
                    if (!first) out.append(',')
                    first = false
                    appendEscapedString(k, out)
                    out.append(':')
                    appendCanonical(v, out)
                }
                out.append('}')
            }
            is CanonicalJsonValue.Arr -> {
                out.append('[')
                for (i in value.items.indices) {
                    if (i > 0) out.append(',')
                    appendCanonical(value.items[i], out)
                }
                out.append(']')
            }
            is CanonicalJsonValue.Str -> appendEscapedString(value.value, out)
            is CanonicalJsonValue.Num -> out.append(value.canonicalText)
            is CanonicalJsonValue.Bool -> out.append(if (value.value) "true" else "false")
            CanonicalJsonValue.NullVal -> out.append("null")
        }
    }

    private fun appendEscapedString(text: String, out: StringBuilder) {
        out.append('"')
        for (ch in text) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (ch < '\u0020') {
                        val code = ch.code
                        out.append("\\u00")
                        out.append(HEX_CHARS[(code ushr 4) and 0x0F])
                        out.append(HEX_CHARS[code and 0x0F])
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )
}

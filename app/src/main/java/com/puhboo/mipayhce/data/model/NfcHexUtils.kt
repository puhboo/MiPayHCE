package com.puhboo.mipayhce.data.model

object NfcHexUtils {
    private const val ZERO_HEADER_ATS_PREFIX_BYTES = 4
    private const val MAX_ATS_HISTORICAL_BYTES = 15
    private const val MAX_ATS_PAYLOAD_BYTES = 19 // T0 + TA1 + TB1 + TC1 + 15 historical bytes

    fun normalizeHex(raw: String): String {
        return raw.replace(Regex("[^0-9A-Fa-f]"), "").uppercase()
    }

    fun formatHex(normalizedHex: String): String {
        return normalizedHex.chunked(2).joinToString(" ")
    }

    fun parseHexBytes(hex: String?): ByteArray? {
        if (hex.isNullOrEmpty() || hex.length % 2 != 0) return null
        if (!hex.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) return null
        return try {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun isValidUidHex(hex: String): Boolean {
        return (hex.length == 8 || hex.length == 14 || hex.length == 20) &&
            hex.all { it in '0'..'9' || it in 'A'..'F' }
    }

    /**
     * Validates an ISO 14443-4 ATS hex payload starting at T0 (excluding TL length byte).
     * Supported modes:
     * 1. Omitted/empty/invalid (rejected here) -> Android default ATS.
     * 2. Default header + custom historical bytes (`T0 == 0x00`) -> MUST start with the fixed
     *    4-byte zero placeholder `00 00 00 00` followed by `1..15` non-zero historical bytes
     *    (total 5..19 bytes). Any shorter zero prefix (e.g. `00 <hist>`, `00 00 <hist>`,
     *    `00 00 00 <hist>`), bare `00 00 00 00`, or all-zero historical bytes are rejected.
     *    Keeps Android default header (T0/TA1/TB1/TC1) and overrides only LA_HIST_BY.
     * 3. Full ISO 14443-4 ATS (non-zero T0, 1..19 bytes, T0 bit7 == 0, valid TA1/TB1/TC1 length,
     *    and 0..15 historical bytes) -> apply custom TB1/TC1 and historical bytes.
     */
    fun isValidAtsHex(hex: String): Boolean {
        if (hex.isEmpty() || hex.length % 2 != 0) return false
        if (!hex.all { it in '0'..'9' || it in 'A'..'F' }) return false
        val byteLen = hex.length / 2
        if (byteLen !in 1..MAX_ATS_PAYLOAD_BYTES) return false
        val bytes = parseHexBytes(hex) ?: return false

        val t0 = bytes[0].toInt() and 0xFF

        // Mode 2: Strict fixed 4-byte zero placeholder header: 00 00 00 00 <historical bytes>
        if (t0 == 0) {
            return bytes.size > ZERO_HEADER_ATS_PREFIX_BYTES &&
                (0 until ZERO_HEADER_ATS_PREFIX_BYTES).all { bytes[it] == 0.toByte() } &&
                (bytes.size - ZERO_HEADER_ATS_PREFIX_BYTES) in 1..MAX_ATS_HISTORICAL_BYTES &&
                (ZERO_HEADER_ATS_PREFIX_BYTES until bytes.size).any { bytes[it] != 0.toByte() }
        }

        if ((t0 and 0x80) != 0) return false
        val headerLen = 1 +
            (if ((t0 and 0x10) != 0) 1 else 0) +
            (if ((t0 and 0x20) != 0) 1 else 0) +
            (if ((t0 and 0x40) != 0) 1 else 0)
        if (bytes.size < headerLen) return false
        val histLen = bytes.size - headerLen
        return histLen in 0..MAX_ATS_HISTORICAL_BYTES
    }
}

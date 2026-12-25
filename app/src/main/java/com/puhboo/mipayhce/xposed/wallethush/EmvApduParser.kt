package com.puhboo.mipayhce.xposed.wallethush

import java.math.BigDecimal
import java.util.Locale

/**
 * Parses the ISO 7816 / EMV contactless APDU exchange seen while MiPayHCE forwards
 * APDUs to the target HCE service.
 */
internal class EmvApduParser(
    private val logger: (String) -> Unit = {},
    private val onStage: (Stage) -> Unit = {},
    private val onOutcome: (Outcome, String?) -> Unit = { _, _ -> },
    private val decodeLogger: (String) -> Unit = {}
) {

    enum class Outcome { APPROVED, ONLINE_REQUEST, DECLINED, INCOMPLETE, UNKNOWN }
    enum class Stage { READING, PROCESSING, AUTHORIZING }
    data class TapSummary(val summary: String, val outcome: Outcome)

    private var selectedAid: ByteArray? = null
    private var pdol: ByteArray? = null
    private var cdol1: ByteArray? = null
    private var cdol2: ByteArray? = null
    private var amountMinor: Long? = null
    private var currencyNumeric: Int? = null
    private var currencyExponent: Int = 2
    private var currencyExponentFromTerminal: Boolean = false
    private var lastCid: Int? = null
    private var lastAtc: Int? = null
    private var lastAc: ByteArray? = null
    private var lastAuthCode: ByteArray? = null
    private var gacCount = 0
    private var sawGpo = false
    private var sawGac = false
    private var finalStatus: String? = null
    private var outcome: Outcome = Outcome.UNKNOWN
    private var forcedTestOutcome: Outcome? = null
    private var feedbackSent = false
    private var lastGacSw: Int? = null
    private var lastGacResponseHex: String? = null
    private var lastGpoSw: Int? = null
    private var lastStage: Stage? = null
    private var stageDemo: Boolean = false
    private val exchangeTrace = ArrayList<String>()
    private var diagnosticsSent = 0

    fun reset() {
        resetState(clearTrace = true)
    }

    private fun resetState(clearTrace: Boolean) {
        selectedAid = null
        pdol = null
        cdol1 = null
        cdol2 = null
        amountMinor = null
        currencyNumeric = null
        currencyExponent = 2
        currencyExponentFromTerminal = false
        lastCid = null
        lastAtc = null
        lastAc = null
        lastAuthCode = null
        gacCount = 0
        sawGpo = false
        sawGac = false
        finalStatus = null
        outcome = Outcome.UNKNOWN
        forcedTestOutcome = null
        feedbackSent = false
        lastGacSw = null
        lastGacResponseHex = null
        lastGpoSw = null
        lastStage = null
        stageDemo = false
        if (clearTrace) {
            exchangeTrace.clear()
            diagnosticsSent = 0
        }
    }

    private fun reportUndecoded(reason: String) {
        if (diagnosticsSent >= MAX_DIAGNOSTICS_PER_SESSION) return
        diagnosticsSent++
        val sb = StringBuilder()
        sb.append("reason: ").append(reason).append('\n')
        sb.append("selectedAid: ").append(selectedAid?.let { hex(it) } ?: "(none)").append('\n')
        sb.append("stage: ").append(lastStage?.name ?: "(none)").append('\n')
        sb.append("pdol: ").append(pdol?.let { hex(it) } ?: "(none)").append('\n')
        sb.append("cdol1: ").append(cdol1?.let { hex(it) } ?: "(none)").append('\n')
        sb.append("cdol2: ").append(cdol2?.let { hex(it) } ?: "(none)").append('\n')
        sb.append("amountMinor: ").append(amountMinor?.toString() ?: "(none)").append('\n')
        sb.append("currencyNumeric: ").append(currencyNumeric?.toString() ?: "(none)").append('\n')
        sb.append("currencyExponent: ").append(currencyExponent)
            .append(" fromTerminal=").append(currencyExponentFromTerminal).append('\n')
        sb.append("lastCid: ").append(lastCid?.let { hexByte(it) } ?: "(none)").append('\n')
        sb.append("lastGpoSw: ").append(lastGpoSw?.let { hexIt(it) } ?: "(none)").append('\n')
        sb.append("lastGacSw: ").append(lastGacSw?.let { hexIt(it) } ?: "(none)").append('\n')
        sb.append("outcome: ").append(outcome).append(" finalStatus=").append(finalStatus ?: "(none)").append('\n')
        sb.append("exchanges(").append(exchangeTrace.size).append("):\n")
        for (line in exchangeTrace) {
            sb.append("  ").append(line).append('\n')
        }
        decodeLogger(sb.toString())
    }

    private fun emitStage(stage: Stage) {
        if (lastStage == stage) return
        lastStage = stage
        onStage(stage)
    }

    fun onExchange(request: ByteArray, response: ByteArray) {
        if (request.size < 4) {
            reportUndecoded("APDU too short: req=${hex(request)} rsp=${hex(response)}")
            return
        }
        val ins = request[1].toInt() and 0xFF
        val p1 = request[2].toInt() and 0xFF
        val isReaderKeepalive = ins == 0x84 && p1 == 0 && request.size <= 5
        if (!isReaderKeepalive && exchangeTrace.size < MAX_TRACE_EXCHANGES) {
            exchangeTrace.add(
                "INS=${hexByte(ins)} P1=${hexByte(p1)} req=${hex(request)} rsp=${hex(response)}"
            )
        }

        try {
            when (ins) {
                0xA4 -> handleSelect(request, response, p1)
                0xA8 -> handleGpo(request, response)
                0xB2 -> handleReadRecord(response)
                0xAE -> handleGenerateAc(request, response)
                0x84 -> handleStageBeat(request)
                else -> reportUndecoded(
                    "unsupported APDU INS=${hexByte(ins)} req=${hex(request)} rsp=${hex(response)}"
                )
            }
        } catch (t: Throwable) {
            reportUndecoded(
                "parser exception on INS=${hexByte(ins)}: ${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    // Stage demo beats are sent by the HCE reader as GET CHALLENGE variants (P1=1/2) when
    // the HCE target already returned its cryptogram in GPO and rejects READ/GENERATE AC.
    private fun handleStageBeat(request: ByteArray) {
        if (!stageDemo) return
        val p1 = request[2].toInt() and 0xFF
        when (p1) {
            STAGE_BEAT_AUTHORIZING -> {
                logger("Stage demo beat: authorizing")
                emitStage(Stage.AUTHORIZING)
            }
            STAGE_BEAT_APPROVED -> {
                val current = lastCid
                val approvedCid = if (current == 0x80) 0x40 else current
                logger("Stage demo beat: approved (cid=${approvedCid?.let { hexByte(it) } ?: "none"})")
                if (approvedCid != null) {
                    applyCid(approvedCid)
                } else {
                    emitStage(Stage.AUTHORIZING)
                    outcome = Outcome.APPROVED
                    finalStatus = "APPROVED (TC)"
                    if (!feedbackSent) {
                        feedbackSent = true
                        onOutcome(outcome, currentAmountText())
                    }
                }
            }
            STAGE_BEAT_KEEPALIVE -> Unit
            else -> reportUndecoded("unsupported GET CHALLENGE P1=${hexByte(p1)}")
        }
    }

    fun currentAmountText(): String? {
        val minor = amountMinor ?: return null
        val value = BigDecimal.valueOf(minor, effectiveCurrencyExponent())
        val symbolSuffix = resolveCurrency().second?.let { " ($it)" } ?: ""
        return "${value.toPlainString()} ${resolveCurrency().first}$symbolSuffix"
    }

    fun finishAndReset(cardName: String): TapSummary? {
        if (selectedAid == null && !sawGpo && !sawGac) {
            reset()
            return null
        }
        val currency = resolveCurrency()
        val amountText = amountMinor?.let { minor ->
            val value = BigDecimal.valueOf(minor, effectiveCurrencyExponent())
            val symbolSuffix = currency.second?.let { " ($it)" } ?: ""
            "${value.toPlainString()} ${currency.first}$symbolSuffix"
        } ?: "(unknown amount)"

        val status = when {
            finalStatus != null -> finalStatus!!
            sawGac -> "UNKNOWN (GENERATE AC without CID)"
            sawGpo -> "INCOMPLETE (no GENERATE AC)"
            else -> "INCOMPLETE (no GPO)"
        }

        val summaryOutcome = if (finalStatus != null) outcome else Outcome.INCOMPLETE
        val missing = ArrayList<String>()
        if (finalStatus == null) missing.add("status")
        else if (outcome == Outcome.UNKNOWN) missing.add("outcome")
        if (amountMinor == null) missing.add("amount")
        if (currencyNumeric == null) missing.add("currency")
        if (summaryOutcome == Outcome.INCOMPLETE || summaryOutcome == Outcome.UNKNOWN || missing.isNotEmpty()) {
            reportUndecoded(
                "session undecoded: outcome=$summaryOutcome missing=${missing.joinToString(",")} status=$status"
            )
        }
        val parts = ArrayList<String>()
        parts.add("card=$cardName")
        parts.add("amount=$amountText")
        parts.add("status=$status")
        selectedAid?.let { parts.add("aid=${hex(it)}") }
        lastCid?.let { parts.add("cid=${hexByte(it)}") }
        lastAtc?.let { parts.add("atc=${hexIt(it)}") }
        lastAc?.let { parts.add("ac=${hex(it)}") }
        lastAuthCode?.let { parts.add("authCode=${asciiOrHex(it)}") }
        lastGacSw?.let { parts.add("gacSw=${hexIt(it)}") }
        lastGpoSw?.let { parts.add("gpoSw=${hexIt(it)}") }
        if (gacCount > 0) parts.add("gacCount=$gacCount")
        lastGacResponseHex?.let { parts.add("gacResponse=$it") }
        val summary = "HCE tap summary: " + parts.joinToString(", ")
        val result = TapSummary(summary, summaryOutcome)
        if (!feedbackSent) {
            feedbackSent = true
            onOutcome(summaryOutcome, amountMinor?.let { amountText })
        }
        reset()
        return result
    }

    private fun handleSelect(request: ByteArray, response: ByteArray, p1: Int) {
        if (p1 != 0x04) {
            reportUndecoded("SELECT with unsupported P1=${hexByte(p1)} req=${hex(request)}")
            return
        }
        val lc = if (request.size >= 5) request[4].toInt() and 0xFF else 0
        if (request.size < 5 + lc) {
            reportUndecoded("SELECT request truncated: req=${hex(request)}")
            return
        }
        val name = request.copyOfRange(5, 5 + lc)
        if (name.contentEquals(PPSE_NAME)) return

        // New AID selection starts a new transaction context.
        resetState(clearTrace = false)
        selectedAid = name
        if (isSuccess(response)) {
            pdol = findTlv(response, 0, response.size, 0x9F38)
            logger("SELECT AID ${hex(name)} PDOL=${pdol?.let { hex(it) } ?: "(none)"}")
            emitStage(Stage.READING)
        } else {
            reportUndecoded("SELECT AID ${hex(name)} failed sw=${statusWord(response)?.let { hexIt(it) } ?: "none"}")
        }
    }

    private fun handleGpo(request: ByteArray, response: ByteArray) {
        sawGpo = true
        emitStage(Stage.PROCESSING)
        lastGpoSw = statusWord(response)
        logger("GPO rspLen=${response.size} sw=${lastGpoSw?.let { hexIt(it) }} rsp=${hex(response)}")
        if (!isSuccess(response)) {
            reportUndecoded("GPO failed sw=${lastGpoSw?.let { hexIt(it) } ?: "none"} rsp=${hex(response)}")
        }
        val lc = if (request.size >= 5) request[4].toInt() and 0xFF else 0
        if (request.size < 5 + lc) {
            reportUndecoded("GPO request truncated: req=${hex(request)}")
            return
        }
        val data = request.copyOfRange(5, 5 + lc)
        val gpoValue = findTlv(data, 0, data.size, 0x83)
        if (gpoValue == null) {
            reportUndecoded("GPO missing 83 template: req=${hex(request)}")
            return
        }
        val values = parseDolData(pdol, gpoValue)
        if (values.isEmpty() && gpoValue.isNotEmpty()) {
            reportUndecoded("GPO PDOL data could not be decoded: pdol=${pdol?.let { hex(it) } ?: "(none)"}")
        }
        applyTransactionTags(values)

        // Google's TpHceService returns the cryptogram (AC/CID/ATC/IAD) in the GPO response.
        val cidBytes = findTlv(response, 0, response.size, 0x9F27)
        if (cidBytes != null && cidBytes.isNotEmpty()) {
            applyCid(cidBytes[0].toInt() and 0xFF, emitFeedback = !stageDemo)
            findTlv(response, 0, response.size, 0x9F26)?.let { lastAc = it }
            findTlv(response, 0, response.size, 0x9F36)?.let { atcBytes ->
                bcdToLong(atcBytes)?.let { lastAtc = it.toInt() }
            }
        }
    }

    private fun handleReadRecord(response: ByteArray) {
        val sw = statusWord(response)
        logger("READ RECORD rspLen=${response.size} sw=${sw?.let { hexIt(it) }} rsp=${hex(response)}")
        if (!isSuccess(response)) {
            reportUndecoded("READ RECORD failed sw=${sw?.let { hexIt(it) } ?: "none"} rsp=${hex(response)}")
            return
        }
        emitStage(Stage.PROCESSING)
        if (cdol1 == null) findTlv(response, 0, response.size, 0x8C)?.let {
            cdol1 = it
            logger("CDOL1 len=${it.size} ${hex(it)}")
        }
        if (cdol2 == null) findTlv(response, 0, response.size, 0x8D)?.let {
            cdol2 = it
            logger("CDOL2 len=${it.size} ${hex(it)}")
        }
    }

    private fun handleGenerateAc(request: ByteArray, response: ByteArray) {
        sawGac = true
        gacCount++
        lastGacSw = statusWord(response)
        lastGacResponseHex = hex(response)
        val p1Byte = if (request.size >= 3) request[2].toInt() and 0xFF else -1
        val p1 = if (p1Byte >= 0) hexByte(p1Byte) else "??"
        emitStage(Stage.AUTHORIZING)
        logger("GAC #$gacCount P1=$p1 reqLen=${request.size} rspLen=${response.size} sw=${lastGacSw?.let { hexIt(it) }} rsp=${hex(response)}")
        if (!isSuccess(response)) {
            reportUndecoded("GENERATE AC #$gacCount failed sw=${lastGacSw?.let { hexIt(it) } ?: "none"}")
        }
        val lc = if (request.size >= 5) request[4].toInt() and 0xFF else 0
        if (request.size >= 5 + lc) {
            val data = request.copyOfRange(5, 5 + lc)
            val dol = if (gacCount >= 2) (cdol2 ?: cdol1) else cdol1
            val values = parseDolData(dol, data)
            if (values.isEmpty() && data.isNotEmpty() && dol != null) {
                reportUndecoded("GENERATE AC #$gacCount DOL data could not be decoded: dol=${hex(dol)}")
            }
            applyTransactionTags(values)
            values[0x8A]?.let { lastAuthCode = it }
        } else {
            reportUndecoded("GENERATE AC #$gacCount request truncated: req=${hex(request)}")
        }

        val cidBytes = findTlv(response, 0, response.size, 0x9F27)
        val cid = cidBytes?.takeIf { it.isNotEmpty() }?.let { it[0].toInt() and 0xFF }
        if (cid == null && isSuccess(response)) {
            reportUndecoded("GENERATE AC #$gacCount response missing CID 9F27: rsp=${hex(response)}")
        }
        if (cid != null) {
            val deferForStageDemo = stageDemo && gacCount == 1 && p1Byte == 0x80
            applyCid(cid, emitFeedback = !deferForStageDemo)
        }
        findTlv(response, 0, response.size, 0x9F36)?.let { atcBytes ->
            bcdToLong(atcBytes)?.let { lastAtc = it.toInt() }
        }
    }

    private fun applyCid(cid: Int, emitFeedback: Boolean = true) {
        lastCid = cid
        val detected = when (cid and 0xC0) {
            0x40 -> Outcome.APPROVED
            0x00 -> Outcome.DECLINED
            0x80 -> Outcome.ONLINE_REQUEST
            else -> {
                reportUndecoded("unknown CID 0x${hexByte(cid)} (top bits 0xC0)")
                Outcome.UNKNOWN
            }
        }
        outcome = forcedTestOutcome ?: detected
        finalStatus = when (outcome) {
            Outcome.APPROVED -> "APPROVED (TC)"
            Outcome.DECLINED -> "DECLINED (AAC)"
            Outcome.ONLINE_REQUEST -> "ONLINE REQUEST (ARQC)"
            else -> "CID 0x" + String.format(Locale.US, "%02X", cid)
        }
        if (emitFeedback && !feedbackSent) {
            feedbackSent = true
            onOutcome(outcome, currentAmountText())
        }
    }

    private fun applyTransactionTags(values: Map<Int, ByteArray>) {
        values[0x9F02]?.let { amountMinor = bcdToLong(it) }
        values[0x5F2A]?.let { v -> bcdToLong(v)?.let { currencyNumeric = it.toInt() } }
        values[0x5F36]?.let { v ->
            bcdToLong(v)?.let {
                currencyExponent = it.toInt()
                currencyExponentFromTerminal = true
            }
        }
        values[0x9F1E]?.let { v ->
            when (String(v, Charsets.US_ASCII).trim()) {
                TEST_MARKER_DECLINE -> forcedTestOutcome = Outcome.DECLINED
                TEST_MARKER_STAGE -> stageDemo = true
            }
        }
    }

    private fun effectiveCurrencyExponent(): Int {
        if (currencyExponentFromTerminal) return currencyExponent.coerceIn(0, 6)
        val code = currencyNumeric?.let { CURRENCY_CODES[it] }
        return (code?.let { CURRENCY_EXPONENTS[it] } ?: currencyExponent).coerceIn(0, 6)
    }

    private fun resolveCurrency(): Pair<String, String?> {
        val numeric = currencyNumeric
        if (numeric != null) {
            val code = CURRENCY_CODES[numeric]
            if (code != null) return code to CURRENCY_SYMBOLS[code]
            return String.format(Locale.US, "%03d", numeric) to null
        }
        return DEFAULT_CURRENCY to CURRENCY_SYMBOLS[DEFAULT_CURRENCY]
    }

    private fun parseDolData(dol: ByteArray?, data: ByteArray): Map<Int, ByteArray> {
        val result = LinkedHashMap<Int, ByteArray>()
        if (dol == null) return result
        var i = 0
        var di = 0
        while (i < dol.size) {
            val b = dol[i++].toInt() and 0xFF
            val tag = if ((b and 0x1F) == 0x1F) {
                if (i >= dol.size) break
                (b shl 8) or (dol[i++].toInt() and 0xFF)
            } else {
                b
            }
            if (i >= dol.size) break
            val len = dol[i++].toInt() and 0xFF
            if (di + len > data.size) break
            result[tag] = data.copyOfRange(di, di + len)
            di += len
        }
        return result
    }

    private fun findTlv(data: ByteArray, offset: Int, length: Int, wantedTag: Int): ByteArray? {
        var i = offset
        val end = minOf(data.size, offset + length)
        while (i < end) {
            var tag = data[i++].toInt() and 0xFF
            if ((tag and 0x1F) == 0x1F) {
                if (i >= end) return null
                tag = (tag shl 8) or (data[i++].toInt() and 0xFF)
            }
            if (i >= end) return null
            val l = data[i++].toInt() and 0xFF
            val vlen: Int
            if ((l and 0x80) == 0) {
                vlen = l
            } else {
                val n = l and 0x7F
                if (n == 0 || n > 3 || i + n > end) return null
                var lenVal = 0
                for (k in 0 until n) {
                    lenVal = (lenVal shl 8) or (data[i++].toInt() and 0xFF)
                }
                vlen = lenVal
            }
            if (vlen < 0 || i + vlen > end) return null
            if (tag == wantedTag) {
                return data.copyOfRange(i, i + vlen)
            }
            if ((tag and 0x20) != 0) {
                val nested = findTlv(data, i, vlen, wantedTag)
                if (nested != null) return nested
            }
            i += vlen
        }
        return null
    }

    private fun isSuccess(response: ByteArray): Boolean {
        if (response.size < 2) return false
        return (response[response.size - 2].toInt() and 0xFF) == 0x90 &&
                (response[response.size - 1].toInt() and 0xFF) == 0x00
    }

    private fun statusWord(response: ByteArray): Int? {
        if (response.size < 2) return null
        return ((response[response.size - 2].toInt() and 0xFF) shl 8) or
                (response[response.size - 1].toInt() and 0xFF)
    }

    private fun bcdToLong(bytes: ByteArray): Long? {
        var value = 0L
        for (b in bytes) {
            val hi = (b.toInt() shr 4) and 0x0F
            val lo = b.toInt() and 0x0F
            if (hi > 9 || lo > 9) return null
            value = value * 100 + hi * 10 + lo
        }
        return value
    }

    private fun hex(bytes: ByteArray): String {
        if (bytes.isEmpty()) return "(empty)"
        return bytes.joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
    }

    private fun hexByte(value: Int): String = String.format(Locale.US, "%02X", value and 0xFF)

    private fun hexIt(value: Int): String = String.format(Locale.US, "%04X", value and 0xFFFF)

    private fun asciiOrHex(bytes: ByteArray): String {
        val isAscii = bytes.isNotEmpty() && bytes.all { b ->
            val c = b.toInt() and 0xFF
            c in 0x20..0x7E
        }
        return if (isAscii) String(bytes, Charsets.US_ASCII) else hex(bytes)
    }

    companion object {
        private const val DEFAULT_CURRENCY = "EUR"
        private const val TEST_MARKER_DECLINE = "WHTESTD1"
        private const val TEST_MARKER_STAGE = "WHTESTD2"
        private const val STAGE_BEAT_KEEPALIVE = 0x00
        private const val STAGE_BEAT_AUTHORIZING = 0x01
        private const val STAGE_BEAT_APPROVED = 0x02
        private const val MAX_TRACE_EXCHANGES = 64
        private const val MAX_DIAGNOSTICS_PER_SESSION = 8

        private val PPSE_NAME = "2PAY.SYS.DDF01".toByteArray(Charsets.US_ASCII)

        private val CURRENCY_CODES = mapOf(
            978 to "EUR", 840 to "USD", 826 to "GBP", 946 to "RON", 756 to "CHF",
            985 to "PLN", 348 to "HUF", 203 to "CZK", 392 to "JPY", 156 to "CNY",
            124 to "CAD", 36 to "AUD", 554 to "NZD", 752 to "SEK", 578 to "NOK",
            208 to "DKK", 352 to "ISK", 949 to "TRY", 980 to "UAH", 975 to "BGN",
            941 to "RSD", 977 to "BAM", 807 to "MKD", 498 to "MDL", 981 to "GEL",
            643 to "RUB", 356 to "INR", 986 to "BRL", 484 to "MXN", 32 to "ARS",
            152 to "CLP", 170 to "COP", 604 to "PEN", 710 to "ZAR", 784 to "AED",
            682 to "SAR", 634 to "QAR", 414 to "KWD", 48 to "BHD", 512 to "OMR",
            400 to "JOD", 376 to "ILS", 818 to "EGP", 566 to "NGN", 404 to "KES",
            504 to "MAD", 788 to "TND", 410 to "KRW", 901 to "TWD", 344 to "HKD",
            702 to "SGD", 458 to "MYR", 764 to "THB", 360 to "IDR", 608 to "PHP",
            704 to "VND", 398 to "KZT", 144 to "LKR", 586 to "PKR", 50 to "BDT",
            524 to "NPR"
        )

        private val CURRENCY_EXPONENTS = mapOf(
            "EUR" to 2, "USD" to 2, "GBP" to 2, "RON" to 2, "CHF" to 2,
            "PLN" to 2, "HUF" to 2, "CZK" to 2, "JPY" to 0, "CNY" to 2,
            "CAD" to 2, "AUD" to 2, "NZD" to 2, "SEK" to 2, "NOK" to 2,
            "DKK" to 2, "ISK" to 0, "TRY" to 2, "UAH" to 2, "BGN" to 2,
            "RSD" to 2, "BAM" to 2, "MKD" to 2, "MDL" to 2, "GEL" to 2,
            "RUB" to 2, "INR" to 2, "BRL" to 2, "MXN" to 2, "ARS" to 2,
            "CLP" to 0, "COP" to 2, "PEN" to 2, "ZAR" to 2, "AED" to 2,
            "SAR" to 2, "QAR" to 2, "KWD" to 3, "BHD" to 3, "OMR" to 3,
            "JOD" to 3, "ILS" to 2, "EGP" to 2, "NGN" to 2, "KES" to 2,
            "MAD" to 2, "TND" to 3, "KRW" to 0, "TWD" to 2, "HKD" to 2,
            "SGD" to 2, "MYR" to 2, "THB" to 2, "IDR" to 2, "PHP" to 2,
            "VND" to 0, "KZT" to 2, "LKR" to 2, "PKR" to 2, "BDT" to 2,
            "NPR" to 2
        )

        private val CURRENCY_SYMBOLS = mapOf(
            "EUR" to "€", "USD" to "$", "GBP" to "£", "RON" to "lei",
            "CHF" to "CHF", "PLN" to "zł", "HUF" to "Ft", "CZK" to "Kč",
            "JPY" to "¥", "CNY" to "¥", "CAD" to "CA$", "AUD" to "A$",
            "NZD" to "NZ$", "SEK" to "kr", "NOK" to "kr", "DKK" to "kr",
            "ISK" to "kr", "TRY" to "₺", "UAH" to "₴", "BGN" to "лв",
            "RSD" to "din", "BAM" to "KM", "MKD" to "ден", "MDL" to "L",
            "GEL" to "₾", "RUB" to "₽", "INR" to "₹", "BRL" to "R$",
            "MXN" to "MX$", "ARS" to "$", "CLP" to "$", "COP" to "$",
            "PEN" to "S/", "ZAR" to "R", "AED" to "د.إ", "SAR" to "﷼",
            "QAR" to "ر.ق", "KWD" to "د.ك", "BHD" to "BD", "OMR" to "ر.ع.",
            "JOD" to "JD", "ILS" to "₪", "EGP" to "E£", "NGN" to "₦",
            "KES" to "KSh", "MAD" to "DH", "TND" to "DT", "KRW" to "₩",
            "TWD" to "NT$", "HKD" to "HK$", "SGD" to "S$", "MYR" to "RM",
            "THB" to "฿", "IDR" to "Rp", "PHP" to "₱", "VND" to "₫",
            "KZT" to "₸", "LKR" to "Rs", "PKR" to "Rs", "BDT" to "Tk",
            "NPR" to "Rs"
        )
    }
}

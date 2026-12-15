package com.dokkerhealth.obd.domain

import java.util.Locale

/**
 * Pure read-only OBD-II / UDS / KWP response parsers for Dacia Dokker 1.5 dCi (K9K 612).
 */
object ObdParsers {

    fun parseAtRvVoltage(rawResponse: String): Double? {
        val clean = rawResponse.replace(",", ".")
        val match = Regex("([0-9]+\\.?[0-9]*)\\s*V", RegexOption.IGNORE_CASE).find(clean)
            ?: Regex("\\b([0-9]{1,2}\\.[0-9]{1,2})\\b").find(clean)
        return match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
    }

    /**
     * Extracts payload bytes [A, B, C, D...] following positive response prefix for a Mode 01/02/22 request.
     */
    fun extractPayloadBytes(rawResponse: String, modeAndPid: String): List<Int>? {
        val cleanPid = modeAndPid.replace(" ", "").uppercase(Locale.ROOT)
        if (cleanPid.length < 2) return null

        val reqMode = cleanPid.substring(0, 2).toIntOrNull(16) ?: return null
        val positiveMode = String.format(Locale.ROOT, "%02X", (reqMode + 0x40) and 0xFF)
        val expectedPrefix = positiveMode + cleanPid.substring(2)

        val fullHex = cleanHexPayload(rawResponse)
        if (fullHex.isEmpty()) return null

        val matchIdx = fullHex.indexOf(expectedPrefix)
        if (matchIdx == -1) return null

        val payloadHex = fullHex.substring(matchIdx + expectedPrefix.length)
        if (payloadHex.length < 2) return null

        val bytes = mutableListOf<Int>()
        var i = 0
        while (i + 1 < payloadHex.length && bytes.size < 16) {
            val b = payloadHex.substring(i, i + 2).toIntOrNull(16) ?: break
            bytes.add(b)
            i += 2
        }
        return bytes.ifEmpty { null }
    }

    /**
     * Parses OBD-II Mode 01 supported PID bitmaps (0100, 0120, 0140, 0160).
     * Returns the set of supported PID numbers (e.g., 0x05, 0x0C, 0x0D, 0x23).
     */
    fun parseSupportedPidBitmap(rawResponse: String, basePid: Int): Set<Int> {
        val reqHex = String.format(Locale.ROOT, "01%02X", basePid)
        val bytes = extractPayloadBytes(rawResponse, reqHex) ?: return emptySet()
        if (bytes.size < 4) return emptySet()

        val mask = ((bytes[0].toLong() and 0xFF) shl 24) or
            ((bytes[1].toLong() and 0xFF) shl 16) or
            ((bytes[2].toLong() and 0xFF) shl 8) or
            (bytes[3].toLong() and 0xFF)

        val supported = mutableSetOf<Int>()
        for (bit in 0 until 32) {
            if (((mask ushr (31 - bit)) and 1L) == 1L) {
                supported.add(basePid + bit + 1)
            }
        }
        return supported
    }

    /**
     * Parses Mode 01 PID 01 (Monitor status since DTCs cleared) for compression-ignition (diesel) vehicles.
     * Returns Triple(milOn, dtcCount, humanReadableSummary).
     */
    fun parseMode0101Readiness(rawResponse: String): Triple<Boolean, Int, String> {
        val bytes = extractPayloadBytes(rawResponse, "0101")
            ?: return Triple(false, 0, "Not available")
        if (bytes.size < 4) return Triple(false, 0, "Incomplete (${bytes.size} bytes)")

        val a = bytes[0]
        val b = bytes[1]
        val c = bytes[2]
        val d = bytes[3]

        val milOn = (a and 0x80) != 0
        val dtcCount = a and 0x7F
        val isCompressionIgnition = (b and 0x08) != 0

        val monitors = mutableListOf<String>()
        fun checkCommon(name: String, availBit: Int, incompBit: Int) {
            if ((b and (1 shl availBit)) != 0) {
                val ready = (b and (1 shl incompBit)) == 0
                monitors.add("$name=${if (ready) "OK" else "INC"}")
            }
        }
        checkCommon("Misfire", 0, 4)
        checkCommon("FuelSys", 1, 5)
        checkCommon("Components", 2, 6)

        val dieselLabels = listOf(
            0 to "NMHC_Cat",
            1 to "NOx_SCR",
            3 to "BoostPress",
            5 to "ExhaustGasSens",
            6 to "DPF_PM_Filter",
            7 to "EGR_VVT"
        )
        for ((bit, label) in dieselLabels) {
            if ((c and (1 shl bit)) != 0) {
                val ready = (d and (1 shl bit)) == 0
                monitors.add("$label=${if (ready) "OK" else "INC"}")
            }
        }

        val engineType = if (isCompressionIgnition) "Diesel/CI" else "Spark/SI"
        val summary = "$engineType | MIL=${if (milOn) "ON" else "OFF"} (DTCs:$dtcCount) | ${monitors.joinToString(", ")}"
        return Triple(milOn, dtcCount, summary)
    }

    /**
     * Parses VIN from Mode 09 PID 02 (49 02 01 <17 ASCII bytes>).
     */
    fun parseVin0902(rawResponse: String): String? {
        val hex = cleanHexPayload(rawResponse)
        val idx = hex.indexOf("4902")
        if (idx == -1) return null

        var payload = hex.substring(idx + 4)
        // Skip message count byte (e.g. 01) if present
        if (payload.startsWith("01") && payload.length >= 36) {
            payload = payload.substring(2)
        }
        val ascii = hexToPrintableAscii(payload).filter { it.isLetterOrDigit() }
        return if (ascii.length >= 17) ascii.take(17) else ascii.ifBlank { null }
    }

    /**
     * Parses Calibration ID from Mode 09 PID 04 (49 04 ...).
     */
    fun parseCalId0904(rawResponse: String): String? {
        val hex = cleanHexPayload(rawResponse)
        val idx = hex.indexOf("4904")
        if (idx == -1) return null
        var payload = hex.substring(idx + 4)
        if (payload.length > 2) payload = payload.substring(2) // skip count byte
        val ascii = hexToPrintableAscii(payload).trim()
        return ascii.ifBlank { null }
    }

    fun parseStandardObdDtcs(rawResponse: String, expectedModeHex: String): List<String> {
        val hex = cleanHexPayload(rawResponse)
        if (hex.isEmpty()) return emptyList()

        val idx = hex.indexOf(expectedModeHex.uppercase(Locale.ROOT))
        if (idx == -1) return emptyList()

        var data = hex.substring(idx + 2)
        if (data.length < 4) return emptyList()

        val byteCount = data.length / 2
        if (byteCount >= 1) {
            val firstByte = data.substring(0, 2).toIntOrNull(16) ?: 0
            if (byteCount % 2 == 1 && firstByte * 2 == byteCount - 1) {
                data = data.substring(2)
            } else if (byteCount == 1 && firstByte == 0) {
                return emptyList()
            }
        }

        val codes = mutableListOf<String>()
        var i = 0
        while (i + 3 < data.length) {
            val word = data.substring(i, i + 4)
            if (word != "0000") {
                decodeTwoByteDtc(word)?.let { codes.add(it) }
            }
            i += 4
        }
        return codes.distinct()
    }

    fun parseUds1902Dtcs(rawResponse: String): List<String> {
        val hex = cleanHexPayload(rawResponse)
        if (hex.isEmpty()) return emptyList()

        val idx = hex.indexOf("5902")
        if (idx == -1 || hex.length <= idx + 6) return emptyList()

        val recordsHex = hex.substring(idx + 6)
        val codes = mutableListOf<String>()
        var i = 0
        while (i + 7 < recordsHex.length) {
            val dtcHiMid = recordsHex.substring(i, i + 4)
            val dtcFtb = recordsHex.substring(i + 4, i + 6)
            val statusByte = recordsHex.substring(i + 6, i + 8)
            if (dtcHiMid != "0000" || dtcFtb != "00") {
                val base = decodeTwoByteDtc(dtcHiMid) ?: dtcHiMid
                codes.add("$base-$dtcFtb(st:$statusByte)")
            }
            i += 8
        }
        return codes.distinct()
    }

    fun parseKwp17Dtcs(rawResponse: String): List<String> {
        val hex = cleanHexPayload(rawResponse)
        if (hex.isEmpty()) return emptyList()

        val idx = hex.indexOf("57")
        if (idx == -1 || hex.length <= idx + 4) return emptyList()

        val count = hex.substring(idx + 2, idx + 4).toIntOrNull(16) ?: return emptyList()
        if (count == 0) return emptyList()

        val recordsHex = hex.substring(idx + 4)
        val codes = mutableListOf<String>()
        var i = 0
        var parsed = 0
        while (i + 5 < recordsHex.length && parsed < count) {
            val dtcWord = recordsHex.substring(i, i + 4)
            val status = recordsHex.substring(i + 4, i + 6)
            if (dtcWord != "0000") {
                val base = decodeTwoByteDtc(dtcWord) ?: dtcWord
                codes.add("$base(st:$status)")
            }
            i += 6
            parsed++
        }
        return codes.distinct()
    }

    fun decodeTwoByteDtc(fourHexChars: String): String? {
        if (fourHexChars.length != 4) return null
        val firstNibble = fourHexChars[0].digitToIntOrNull(16) ?: return null
        val prefix = when ((firstNibble shr 2) and 0x03) {
            0 -> 'P'
            1 -> 'C'
            2 -> 'B'
            3 -> 'U'
            else -> 'P'
        }
        val secondChar = (firstNibble and 0x03).toString()
        return "$prefix$secondChar${fourHexChars.substring(1).uppercase(Locale.ROOT)}"
    }

    private fun hexToPrintableAscii(hex: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i + 1 < hex.length) {
            val code = hex.substring(i, i + 2).toIntOrNull(16) ?: 0
            if (code in 32..126) sb.append(code.toChar())
            i += 2
        }
        return sb.toString()
    }

    fun cleanHexPayload(rawResponse: String): String {
        val lines = rawResponse
            .replace("\r", "\n")
            .split("\n")
            .map { it.trim().uppercase(Locale.ROOT) }
            .filter { line ->
                line.isNotEmpty() &&
                    !line.startsWith("AT") &&
                    !line.startsWith("SEARCHING") &&
                    !line.startsWith("STOPPED") &&
                    !line.startsWith("NO DATA") &&
                    !line.startsWith("UNABLE") &&
                    !line.startsWith("ERROR") &&
                    !line.startsWith("TIMEOUT") &&
                    !line.startsWith("?") &&
                    line != "OK" &&
                    line != ">"
            }

        val sb = StringBuilder()
        for (line in lines) {
            val withoutIdx = line.replace(Regex("^[0-9A-F]:"), "").trim()
            val noSpaces = withoutIdx.replace(" ", "")
            if (noSpaces.startsWith("7F")) return ""
            // Skip standalone 3-char ISO-TP length header lines (e.g., "014", "00A")
            if (noSpaces.length == 3 && !line.contains(":")) continue
            if (noSpaces.all { it in '0'..'9' || it in 'A'..'F' }) {
                sb.append(noSpaces)
            }
        }
        return sb.toString()
    }
}

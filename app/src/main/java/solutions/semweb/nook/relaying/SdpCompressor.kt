package solutions.semweb.nook.relaying

import solutions.semweb.nook.LogUtils

class SdpCompressor private constructor() {

    companion object {
        @Volatile
        private var instance: SdpCompressor? = null

        fun getInstance(): SdpCompressor {
            return instance ?: synchronized(this) {
                instance ?: SdpCompressor().also { instance = it }
            }
        }
    }

    fun compressOffer(sdp: String): String {
        val ufrag = extractValue(sdp, "a=ice-ufrag:")
        val pwd = extractValue(sdp, "a=ice-pwd:")
        val fingerprint = extractValue(sdp, "a=fingerprint:sha-256 ")

        val candidates = extractCandidates(sdp)

        // Log warning if no candidates found
        if (candidates.isEmpty()) {
            LogUtils.d("SdpCompressor", "⚠️ No relay or STUN candidates found in SDP!")
        }

        return "#o|$ufrag|$pwd|$fingerprint|$candidates"
    }

    fun compressAnswer(sdp: String): String {
        val ufrag = extractValue(sdp, "a=ice-ufrag:")
        val pwd = extractValue(sdp, "a=ice-pwd:")
        val fingerprint = extractValue(sdp, "a=fingerprint:sha-256 ")

        val candidates = extractCandidates(sdp)
        LogUtils.d("SdpCompressor", "📊 Compressing answer: found ${candidates.split(",").size} candidates")
        return "#a|$ufrag|$pwd|$fingerprint|$candidates"
    }

    fun reconstructSdp(compact: String, isOffer: Boolean): String {
        val clean = compact.removePrefix(if (isOffer) "#o|" else "#a|")
        val parts = clean.split("|", limit = 5)

        LogUtils.d("SdpCompressor", "📦 Reconstructing SDP: isOffer=$isOffer, parts=${parts.size}")

        if (parts.size < 4) {
            LogUtils.e("SdpCompressor", "❌ Invalid compact SDP: $compact")
            throw IllegalArgumentException("Invalid compact SDP: expected at least 4 parts, got ${parts.size}")
        }

        val ufrag = parts[0]
        val pwd = parts[1]
        val fingerprint = parts[2]
        val candidatesStr = parts.getOrElse(3) { "" }

        return buildSdp(ufrag, pwd, fingerprint, candidatesStr, isOffer)
    }

    private fun extractCandidates(sdp: String): String {
        val relayCandidates = mutableListOf<String>()
        val srflxCandidates = mutableListOf<String>()

        val candidateRegex = Regex("a=candidate:\\S+\\s+\\d+\\s+\\w+\\s+\\d+\\s+([\\d.]+)\\s+(\\d+)\\s+typ\\s+(\\w+)")
        candidateRegex.findAll(sdp).forEach { match ->
            val ip = match.groupValues[1]
            val port = match.groupValues[2]
            val type = match.groupValues[3]

            when (type.lowercase()) {
                "relay" -> {
                    LogUtils.d("SdpCompressor", "✅ Found TURN relay: $ip:$port")
                    relayCandidates.add("$ip:$port:r")
                }
                "srflx" -> {
                    // Include STUN as fallback if it's a public IP
                    if (!ip.startsWith("10.") && !ip.startsWith("192.168.") &&
                        !ip.startsWith("172.") && ip != "127.0.0.1" && ip != "::1" &&
                        !ip.startsWith("100.")) {
                        LogUtils.d("SdpCompressor", "⚠️ Found STUN fallback: $ip:$port")
                        srflxCandidates.add("$ip:$port:s")
                    }
                }
            }
        }

        // Prefer relay, fall back to STUN
        return when {
            relayCandidates.isNotEmpty() -> relayCandidates.joinToString(",")
            srflxCandidates.isNotEmpty() -> {
                LogUtils.d("SdpCompressor", "⚠️ No relay candidates, using STUN fallback (${srflxCandidates.size} candidates)")
                srflxCandidates.take(5).joinToString(",")
            }
            else -> {
                LogUtils.d("SdpCompressor", "❌ No relay or STUN candidates found!")
                ""
            }
        }
    }

    fun hasValidCandidates(compressed: String): Boolean {
        val parts = compressed.removePrefix("#o|").removePrefix("#a|").split("|")
        return parts.size >= 4 && parts.getOrElse(3) { "" }.isNotEmpty()
    }
    private fun buildSdp(ufrag: String, pwd: String, fingerprint: String, candidatesStr: String, isOffer: Boolean): String {
        val timestamp = System.currentTimeMillis()
        val sessionId = (timestamp % 1000000).toInt()
        val candidateLines = parseCandidatesToSdpLines(candidatesStr, ufrag)

        return buildString {
            appendLine("v=0")
            appendLine("o=- $sessionId 2 IN IP4 127.0.0.1")
            appendLine("s=-")
            appendLine("t=0 0")
            appendLine("a=group:BUNDLE 0")
            appendLine("a=extmap-allow-mixed")
            appendLine("a=msid-semantic: WMS")
            appendLine("m=application 9 UDP/DTLS/SCTP webrtc-datachannel")
            appendLine("c=IN IP4 0.0.0.0")
            appendLine("a=ice-ufrag:$ufrag")
            appendLine("a=ice-pwd:$pwd")
            appendLine("a=fingerprint:sha-256 $fingerprint")
            appendLine("a=setup:${if (isOffer) "actpass" else "active"}")
            appendLine("a=mid:0")
            appendLine("a=sctp-port:5000")
            appendLine("a=max-message-size:262144")
            if (candidateLines.isNotEmpty()) {
                append(candidateLines)
            }
        }
    }

    private fun parseCandidatesToSdpLines(candidatesStr: String, ufrag: String): String {
        if (candidatesStr.isEmpty()) return ""

        val lines = mutableListOf<String>()
        candidatesStr.split(",").forEachIndexed { index, candidate ->
            val parts = candidate.split(":")
            if (parts.size == 3) {
                val ip = parts[0]
                val port = parts[1]
                val typeChar = parts[2]
                val type = when (typeChar) {
                    "h" -> "host"
                    "s" -> "srflx"
                    "r" -> "relay"
                    else -> "host"
                }
                val priority = when (type) {
                    "host" -> 2122194687
                    "srflx" -> 1686052607
                    "relay" -> 41885439
                    else -> 2122194687
                }
                val foundation = (index + 1).toString()
                lines.add("a=candidate:$foundation 1 udp $priority $ip $port typ $type generation 0 ufrag $ufrag")
            } else {
                LogUtils.d("SdpCompressor", "⚠️ Invalid candidate format: $candidate")
            }
        }

        return if (lines.isNotEmpty()) lines.joinToString("\n") + "\n" else ""
    }

    private fun extractValue(sdp: String, key: String): String {
        val start = sdp.indexOf(key)
        if (start == -1) {
            LogUtils.d("SdpCompressor", "⚠️ Key not found in SDP: $key")
            return ""
        }
        val startValue = start + key.length
        val end = sdp.indexOfAny(charArrayOf('\r', '\n'), startValue)
        return if (end == -1) sdp.substring(startValue) else sdp.substring(startValue, end).trim()
    }
}
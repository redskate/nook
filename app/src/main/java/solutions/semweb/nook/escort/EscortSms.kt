package solutions.semweb.nook.escort

/** Where the phone was, and when */
data class Fix(val latitude: Double, val longitude: Double, val time: Long)

/** Why a position is sent */
enum class Why(val code: Char) {
    ASKED('A'),
    BATTERY('B'),
    NO_ANSWER('L');         // it was time to arrive, and the user does not react

    companion object {
        fun of(code: Char): Why? = values().firstOrNull { it.code == code }
    }
}

/**
 * What the two phones say to each other while one accompanies the other. Always encrypted with SiSa, or anybody
 * could ask where somebody is. With base256 every message fits into one SMS: at most 33 characters.
 * Older versions take it for an unknown command of a file transfer, and ignore it.
 */
sealed class EscortSms {
    /** @param id of the journey: the second in which it began */
    data class Start(val id: Long, val minutes: Int) : EscortSms()
    /** The phone of the partner has understood: an older NooK would not */
    data class Known(val id: Long) : EscortSms()
    data class Question(val id: Long, val at: Long) : EscortSms()
    /** @param fix null if the phone has found nothing */
    data class Position(val why: Why, val at: Long, val fix: Fix?) : EscortSms()
    data class End(val id: Long, val hasArrived: Boolean) : EscortSms()

    fun text(): String = PREFIX + when (this) {
        is Start -> "S|${six(id)}|${minutes.toString(36)}"
        is Known -> "K|${six(id)}"
        is Question -> "Q|${six(id)}|${six(at / 1000)}"
        is Position -> "P|${why.code}${six(at / 1000)}" + if (fix == null) "" else
            ((at - fix.time) / 60_000).coerceIn(0, MAX_AGE).toString(36).padStart(3, '0') +
                number(fix.latitude + 90) + number(fix.longitude + 180)
        is End -> "E|${six(id)}|${if (hasArrived) "a" else "x"}"
    }

    companion object {
        const val PREFIX = "#FT-CTRL|e|"
        private const val MAX_AGE = 36L * 36 * 36 - 1

        private fun six(value: Long) = value.toString(36).padStart(6, '0')

        /** Five decimals, about one metre */
        private fun number(degrees: Double) = Math.round(degrees * 100_000).toString(36).padStart(5, '0')

        fun isOne(text: String): Boolean = text.startsWith(PREFIX)

        /** Null if it is not understood, perhaps from a newer version */
        fun parse(text: String): EscortSms? {
            if (!isOne(text)) return null
            val parts = text.trim().removePrefix(PREFIX).split("|")
            fun value(index: Int): Long? = parts.getOrNull(index)?.toLongOrNull(36)?.takeIf { it > 0 }
            return when (parts[0]) {
                "S" -> Start(value(1) ?: return null, value(2)?.takeIf { it <= 7 * 24 * 60 }?.toInt() ?: return null)
                "K" -> Known(value(1) ?: return null)
                "Q" -> Question(value(1) ?: return null, (value(2) ?: return null) * 1000)
                "E" -> End(value(1) ?: return null, parts.getOrNull(2) == "a")
                "P" -> position(parts.getOrNull(1) ?: return null)
                else -> null
            }
        }

        private fun position(text: String): Position? {
            if (text.length != 7 && text.length != 20) return null
            val why = Why.of(text[0]) ?: return null
            val at = (text.substring(1, 7).toLongOrNull(36) ?: return null) * 1000
            if (text.length == 7) return Position(why, at, null)
            val age = text.substring(7, 10).toLongOrNull(36) ?: return null
            val latitude = (text.substring(10, 15).toLongOrNull(36) ?: return null) / 100_000.0 - 90
            val longitude = (text.substring(15, 20).toLongOrNull(36) ?: return null) / 100_000.0 - 180
            if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
            return Position(why, at, Fix(latitude, longitude, at - age * 60_000))
        }
    }
}

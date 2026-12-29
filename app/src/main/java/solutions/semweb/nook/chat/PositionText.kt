package solutions.semweb.nook.chat

import java.util.Locale

/**
 * A position, in the chat and on its way.
 *
 * In the chat it is a complete text with a link to the map. As an SMS that text would cost three of them, so only
 * the coordinates travel: "geo:45.85621,9.39712". The phone of the partner writes the complete text again.
 * An older NooK shows the coordinates as they are.
 *
 * Without any encryption the partner perhaps has no NooK: there the link travels, which is useful for everybody.
 */
object PositionText {

    private const val MAP = "https://www.openstreetmap.org/"
    private const val NUMBERS = """(-?\d{1,2}\.\d+)%s(-?\d{1,3}\.\d+)"""

    // The first line is written in the language of the phone, but always with this sign
    private val COMPLETE = Regex("""[^\n]{0,30}📍[^\n]{0,30}\n\nOpenStreetMap: \S+\n\nGeo:\n""" +
        NUMBERS.format(Locale.ROOT, """\n""") + """\nZoom=15""")

    // What comes after it, if anything, is the request of a receipt
    private val SHORT = Regex("""^(?:geo:""" + NUMBERS.format(Locale.ROOT, ",") +
        """|https://www\.openstreetmap\.org/\?mlat=""" + NUMBERS.format(Locale.ROOT, "&mlon=") + """)(?=$|⎋\d*$)""")

    /** @param here "I am here", with the sign 📍 */
    fun complete(here: String, latitude: Double, longitude: Double): String {
        val (lat, lon) = five(latitude) to five(longitude)
        return "$here\n\nOpenStreetMap: $MAP?mlat=$lat&mlon=$lon&zoom=15\n\nGeo:\n$lat\n$lon\nZoom=15"
    }

    /** For an SMS. Any other text stays as it is. */
    fun shorten(text: String, hasNoEncryption: Boolean): String {
        val (latitude, longitude) = COMPLETE.matchEntire(text.trim())?.let { positionIn(it.groupValues.drop(1)) } ?: return text
        val (lat, lon) = five(latitude) to five(longitude)
        return if (hasNoEncryption) "$MAP?mlat=$lat&mlon=$lon" else "geo:$lat,$lon"
    }

    /** What has been received, as it must be in the chat. Any other text stays as it is. */
    fun expand(text: String, here: String): String {
        val match = SHORT.find(text) ?: return text
        val (latitude, longitude) = positionIn(match.groupValues.drop(1).filter { it.isNotEmpty() }) ?: return text
        return complete(here, latitude, longitude) + text.substring(match.range.last + 1)
    }

    private fun positionIn(numbers: List<String>): Pair<Double, Double>? {
        val (latitude, longitude) = numbers.map { it.toDouble() }
        return (latitude to longitude).takeIf { latitude in -90.0..90.0 && longitude in -180.0..180.0 }
    }

    /** About one metre: a phone does not know it better. Always with a point, in every language. */
    private fun five(value: Double): String = String.format(Locale.ROOT, "%.5f", value)
}

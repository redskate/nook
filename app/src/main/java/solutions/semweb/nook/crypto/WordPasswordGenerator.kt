package solutions.semweb.nook.crypto

import android.content.Context
import android.content.res.Configuration
import solutions.semweb.nook.R
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Locale

/**
 * Passwords made of random words: easy to dictate by voice, hard to guess.
 *
 * res/raw/words.txt holds exactly 2048 words, so every word adds 11 bits.
 * Word lists: BIP-39 (from python-mnemonic, MIT License, (c) 2013-2016 Pavol Rusnak), accents removed.
 */
object WordPasswordGenerator {

    private const val LIST_SIZE = 2048
    private const val SEPARATOR = " " // easy to type on a phone keyboard

    const val ENCRYPTION_WORDS = 8 // 88 bits
    const val ENCODING_WORDS = 3   // 33 bits: the alphabet scrambling cannot use more than 31

    fun generate(context: Context, wordCount: Int): String {
        return pick(readWords(context), wordCount)
    }

    /**
     * Repairs what keyboards do to word passwords: double spaces, ". ", capitals, accents.
     * Any password that is not made only of words of our lists is returned UNCHANGED.
     */
    fun normalize(context: Context, password: String): String {
        // The partner may use NooK in another language: all the lists are checked
        val lists = listOf(Locale.ITALIAN, Locale.ENGLISH, Locale.FRENCH).map { locale ->
            val configuration = Configuration(context.resources.configuration).apply { setLocale(locale) }
            readWords(context.createConfigurationContext(configuration)).toSet()
        }
        return normalize(lists, password)
    }

    internal fun normalize(lists: List<Set<String>>, password: String): String {
        val words = Normalizer.normalize(password, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase(Locale.ROOT)
            .split(Regex("[\\s.,]+"))
            .filter { it.isNotEmpty() }

        val isWordPassword = words.size >= ENCODING_WORDS && lists.any { it.containsAll(words) }
        return if (isWordPassword) words.joinToString(SEPARATOR) else password
    }

    private fun readWords(context: Context): List<String> =
        context.resources.openRawResource(R.raw.words).bufferedReader().useLines { lines ->
            lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }

    internal fun pick(words: List<String>, wordCount: Int): String {
        // A damaged list would silently produce weak passwords
        check(words.size == LIST_SIZE && words.toSet().size == LIST_SIZE) { "Invalid word list" }
        val random = SecureRandom()
        return List(wordCount) { words[random.nextInt(LIST_SIZE)] }.joinToString(SEPARATOR)
    }
}

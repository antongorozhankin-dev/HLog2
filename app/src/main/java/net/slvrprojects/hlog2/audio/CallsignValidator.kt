package net.slvrprojects.hlog2.audio

/**
 * Strict validation for operator-entered callsigns.
 *
 * Mirrors the server-side rules in ``tools/hlogdata/vocab.py``: only
 * amateur-radio callsigns in Latin notation are accepted, with up to two
 * suffixes (``/P``, ``/M``, ``/QRP``, ``/1``). Arbitrary words and profanity
 * are rejected before they can reach local metadata or the labeler.
 */
object CallsignValidator {

    const val MAX_CALLSIGN_LENGTH = 20
    const val MAX_LABEL_TEXT = 300
    const val MAX_CALLSIGNS_PER_LABEL = 4

    private val VALID = Regex(
        "^[A-Z]{1,2}[0-9](?=[A-Z0-9]{1,4}(?:/|$))(?=[A-Z0-9]*[A-Z])" +
            "[A-Z0-9]{1,4}(?:/[A-Z0-9]{1,4}){0,2}$",
    )

    private val ALLOWED_LABEL_TEXT = Regex(
        "^[A-Za-zА-Яа-яЁё0-9/\\-.,;\\s]+$",
    )

    private val CHUNK_SEPARATORS = Regex("[,;\\n]+")

    private val LATIN_PROFANITY = listOf(
        "XYU", "HUY", "HUI", "HUEV", "NAHUI", "NAHUY",
        "EBAL", "EBAN", "EBLAN", "PIZD", "PIDOR", "PEDER",
        "BLYAD", "BLIAD", "GOVNO", "GAVNO", "MUDAK", "DOLBO",
        "ZALUPA", "MANDA", "SUKA", "CHLEN",
        "FUCK", "SHIT", "BITCH", "CUNT", "DICK", "COCK",
        "PUSSY", "WHORE", "SLUT",
    )

    private val CYRILLIC_PROFANITY = listOf(
        "ХУЙ", "ХУЯ", "ХУЕ", "ХУИ", "ПИЗД", "ЕБА", "ЕБЛ", "БЛЯД",
        "ПИДОР", "ПЕДЕР", "ГОВНО", "ГАВНО", "МУДАК", "ДОЛБО",
        "ЗАЛУП", "МАНДА", "СУКА", "ХУЕС",
    )

    fun isOffensive(text: String): Boolean {
        val raw = text.uppercase().replace("Ё", "Е")
        val latin = raw.filter { it in 'A'..'Z' }
        val cyrillic = raw.filter { it in 'А'..'Я' }
        return LATIN_PROFANITY.any { it in latin } ||
            CYRILLIC_PROFANITY.any { it in cyrillic }
    }

    /** Returns the canonical callsign, or null when input is not allowed. */
    fun normalizeCallsign(raw: String): String? {
        val value = raw.trim().uppercase()
            .filterNot { it == ' ' || it == '-' || it == '\t' }
        if (value.length !in 3..MAX_CALLSIGN_LENGTH) return null
        if (!VALID.matches(value)) return null
        if (isOffensive(value)) return null
        return value
    }

    fun isValidCallsign(raw: String): Boolean = normalizeCallsign(raw) != null

    /**
     * Fast local rejection of clearly invalid label input. Phonetic phrases
     * are left to the server parser, which owns the word dictionaries.
     */
    fun hasInvalidLabelInput(text: String): Boolean {
        if (text.length > MAX_LABEL_TEXT) return true
        if (!ALLOWED_LABEL_TEXT.matches(text)) return true
        if (isOffensive(text)) return true
        val chunks = text.split(CHUNK_SEPARATORS)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (chunks.isEmpty() || chunks.size > MAX_CALLSIGNS_PER_LABEL) return true
        for (chunk in chunks) {
            val hasCyrillic = chunk.any { it in 'А'..'я' || it == 'Ё' || it == 'ё' }
            if (!hasCyrillic && chunk.none { it.isWhitespace() }) {
                if (!isValidCallsign(chunk)) return true
            }
        }
        return false
    }
}

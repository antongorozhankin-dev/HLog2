package net.slvrprojects.hlog2.audio

/**
 * Extracts plausible amateur-radio callsigns from a raw CTC token string.
 *
 * The acoustic model only produces ``A-Z``, ``0-9`` and ``/``; it may insert
 * extra letters around a callsign, drop a character, or concatenate several
 * callsigns without spaces.  The parser validates the Russian/European callsign
 * shape ``prefix + digit + suffix`` (plus an optional ``/P`` / ``/1`` suffix),
 * collapses repeated sequences and splits concatenations when an exact cover
 * exists.  Short noise fragments such as ``U`` / ``R`` / ``UA`` are rejected.
 */
object CallsignParser {

    private val VALID = Regex("^[A-Z]{1,2}[0-9][A-Z]{1,4}(/[A-Z0-9]{1,3})?$")
    private const val MIN_CORE_LENGTH = 4
    private const val MAX_LENGTH = 11

    fun isValid(candidate: String): Boolean {
        if (candidate.length > MAX_LENGTH) return false
        if (!VALID.matches(candidate)) return false
        return candidate.substringBefore('/').length >= MIN_CORE_LENGTH
    }

    fun parse(raw: String): List<String> {
        val cleaned = buildString {
            for (ch in raw.uppercase()) {
                if ((ch in 'A'..'Z') || (ch in '0'..'9') || ch == '/') append(ch)
            }
        }.trim('/')
        // The CTC model hears a slowly spelled "Йот" (J) as two syllables and
        // emits "JJ" ("R2ZJJT").  Collapse such stutters before validation.
        val normalized = if ("JJ" in cleaned) cleaned.replace(Regex("J{2,}"), "J") else cleaned
        if (normalized.length < MIN_CORE_LENGTH) return emptyList()

        // "UR5FTUR5FT" -> "UR5FT": repeated transmissions collapse to one call.
        val n = normalized.length
        for (period in 3..(n / 2)) {
            if (n % period != 0) continue
            val base = normalized.substring(0, period)
            if (isValid(base) && base.repeat(n / period) == normalized) {
                return listOf(base)
            }
        }
        if (isValid(normalized)) return listOf(normalized)

        return bestCover(normalized).pieces.distinct()
    }

    private data class Partial(
        val covered: Int,
        val pieces: List<String>,
        val prefixPairs: Int,
        val prefixLetters: Int,
    )

    private fun prefixOf(piece: String): String {
        val digit = piece.indexOfFirst { it in '0'..'9' }
        return if (digit < 0) piece else piece.substring(0, digit)
    }

    /** Orders partial covers: more covered text, fewer pieces, more shared prefixes. */
    private fun better(a: Partial, b: Partial): Boolean {
        if (a.covered != b.covered) return a.covered > b.covered
        if (a.pieces.size != b.pieces.size) return a.pieces.size < b.pieces.size
        if (a.prefixPairs != b.prefixPairs) return a.prefixPairs > b.prefixPairs
        if (a.prefixLetters != b.prefixLetters) return a.prefixLetters > b.prefixLetters
        return false
    }

    /**
     * Splits the token string into non-overlapping valid callsigns, allowing
     * extra characters at the edges or between pieces as a fallback.
     *
     * Among parses with the same coverage and piece count we prefer ones where
     * several callsigns share a prefix (typical for a QSO: "UR5FI UR5FBU")
     * and, failing that, longer prefixes.  This disambiguates concatenations
     * such as "R2ZIHR2ZJT" (R2ZIH + R2ZJT, not R2ZI + HR2ZJT) and
     * "UR5FIUR5FBU" (UR5FI + UR5FBU, not UR5FIU + R5FBU).
     */
    private fun bestCover(text: String): Partial {
        val n = text.length
        val states = Array(n + 1) { ArrayList<Partial>() }
        states[0].add(Partial(0, emptyList(), 0, 0))
        for (index in 0 until n) {
            val current = states[index]
            if (current.isEmpty()) continue
            var pruned: List<Partial> = current
            if (pruned.size > BEAM_WIDTH) {
                pruned = pruned.sortedWith { a, b ->
                    if (better(a, b)) -1 else if (better(b, a)) 1 else 0
                }.take(BEAM_WIDTH)
                states[index].clear()
                states[index].addAll(pruned)
            }
            // Skip one non-token/extra character.
            for (partial in pruned) {
                states[index + 1].add(partial)
            }
            val maxEnd = minOf(n, index + MAX_LENGTH)
            for (end in index + MIN_CORE_LENGTH..maxEnd) {
                val piece = text.substring(index, end)
                if (!isValid(piece)) continue
                val prefix = prefixOf(piece)
                for (partial in pruned) {
                    var pairs = 0
                    for (existing in partial.pieces) {
                        if (prefixOf(existing) == prefix) pairs++
                    }
                    states[end].add(
                        Partial(
                            covered = partial.covered + piece.length,
                            pieces = partial.pieces + piece,
                            prefixPairs = partial.prefixPairs + pairs,
                            prefixLetters = partial.prefixLetters + prefix.length,
                        ),
                    )
                }
            }
        }
        val tail = states[n]
        if (tail.isEmpty()) return Partial(0, emptyList(), 0, 0)
        var best = tail[0]
        for (candidate in tail) {
            if (better(candidate, best)) best = candidate
        }
        return best
    }

    private const val BEAM_WIDTH = 64
}

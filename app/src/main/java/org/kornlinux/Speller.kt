package org.kornlinux

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * La correction du petit clavier, en français et en anglais à la fois. [data] : res/raw/words.bin, fait par tools/build-words.py.
 * Rien d'Android ici : TypingTest l'essaie sur un ordinateur. Un seul fil à la fois.
 */
class Speller(private val data: ByteArray) {
    private val count: Int
    private val bits: Int
    private val first: IntArray       // premier enfant de chaque nœud ; les autres le suivent

    init {
        val head = ByteBuffer.wrap(data)
        require(head.int == MAGIC) { "words.bin illisible" }
        count = head.int
        bits = head.int
        first = IntArray(count)
        var next = 1
        for (i in 0 until count) { first[i] = next; next += children(i) }
    }

    private fun letter(node: Int) = data[HEAD + node].toInt()
    private fun children(node: Int) = data[HEAD + count + node].toInt() and 255
    /** Fréquence en log10 ; [NONE] si ce n'est pas un mot de cette langue. */
    private fun french(node: Int) = value(data[HEAD + 2 * count + node])
    private fun english(node: Int) = value(data[HEAD + 3 * count + node])
    private fun value(byte: Byte) = (byte.toInt() and 255).let { if (it == 0) NONE else (it - 255) / 25f }

    /** Le nœud du mot [word], ou -1 s'il n'est pas dans l'arbre. */
    private fun find(word: String): Int {
        var node = 0
        for (char in word) {
            val wanted = LETTERS.indexOf(char)
            node = (first[node] until first[node] + children(node)).firstOrNull { letter(it) == wanted } ?: return -1
        }
        return if (french(node) > NONE || english(node) > NONE) node else -1
    }

    /** Un nom, de l'argot, un mot rare : juste, mais jamais proposé. */
    private fun isLeft(word: String): Boolean {
        var digest = -0x340d631b7bdddcdbL
        for (char in word) digest = (digest xor LETTERS.indexOf(char).toLong()) * 0x100000001b3L
        digest = digest xor (digest ushr 32)
        val one = digest and 0x7fffffff
        val two = (digest ushr 32) or 1
        return (0 until 8).all { i ->
            val bit = ((one + i * two) % bits).toInt()
            data[HEAD + 4 * count + (bit shr 3)].toInt() shr (bit and 7) and 1 == 1
        }
    }

    fun knows(word: String) = word.lowercase().let { lower -> lower.all { it in LETTERS } && (find(lower) >= 0 || isLeft(lower)) }

    /** Vers quelle langue penche [word] : de -1, anglais, à 1, français. */
    fun leaning(word: String): Float {
        val lower = word.lowercase().replace('’', '\'')
        if (lower == "i") return -1f
        if (lower.substringBefore('\'', "") in ELISIONS) return 1f
        val node = find(lower)
        if (node < 0) return 0f
        return ((max(french(node), -8f) - max(english(node), -8f)) / 2).coerceIn(-1f, 1f)
    }

    /**
     * Ce que [word] devait être, ou nul s'il faut le laisser. [azerty] : où sont les touches ; [lean] : la langue de la phrase,
     * comme [leaning]. [kept] : les mots que la personne a voulu garder tels quels. [inside] : le mot n'ouvre pas la phrase.
     */
    fun correct(word: String, azerty: Boolean, lean: Float, kept: Set<String> = emptySet(), inside: Boolean = false): String? {
        val lower = word.lowercase().replace('’', '\'')
        if (lower.length !in 1..LONGEST || lower in kept || !lower.all { it in LETTERS } || !lower.first().isLetter() || !lower.last().isLetter()) return null
        // « OK », « iPhone » : écrits exprès.
        if (word.drop(1).any { it.isUpperCase() }) return null
        // Une majuscule au milieu d'une phrase : un nom, à qui il ne peut manquer qu'un accent.
        isName = inside && word.first().isUpperCase()
        val fixed = fix(lower, azerty, lean, kept) ?: lower
        val cased = when {
            fixed == "i" && lean < 0.4f || fixed.startsWith("i'") -> "I" + fixed.drop(1)
            word.first().isUpperCase() -> fixed.first().uppercase() + fixed.drop(1)
            else -> fixed
        }
        return cased.takeIf { it != word.replace('’', '\'') }
    }

    private fun fix(word: String, azerty: Boolean, lean: Float, kept: Set<String>): String? {
        if (word.length == 1) return null
        val node = find(word)
        SHORT[word]?.let { (right, isFrench) ->
            // « nest » est aussi un nid, en anglais : il faut que la phrase soit en français.
            val least = if (node >= 0 && english(node) > NONE) 0.3f else -0.5f
            if (if (isFrench) lean > least else lean < 0.25f) return right
        }
        if (node < 0 && isLeft(word)) return null
        if (node >= 0) {
            // Juste, mais dans l'autre langue : « meme » en français, « dont » en anglais. Seuls un accent ou une apostrophe manquent.
            if (abs(lean) < 0.35f || (if (lean > 0) french(node) else english(node)) > NONE) return null
            return search(word, azerty, if (lean > 0) 9f else -9f, TINY)?.takeIf { it.second > -4.7f }?.first
        }
        // « l'appli », « qu'il », « keyboard's » : seul le mot compte.
        val head = word.substringBefore('\'', "")
        if (head in ELISIONS) return word.substringAfter('\'').let { rest ->
            if (rest in kept || rest.length < 2) null else fix(rest, azerty, max(lean, 0.7f), kept)?.let { "$head'$it" }
        }
        if (word.endsWith("'s")) return word.dropLast(2).let { rest -> if (rest in kept) null else fix(rest, azerty, lean, kept)?.let { "$it's" } }
        if ('-' in word) {
            search(word, azerty, lean, TINY)?.let { return it.first }
            val parts = word.split('-')
            val fixed = parts.map { if (it.isEmpty() || it in kept) it else fix(it, azerty, lean, kept) ?: it }
            return fixed.joinToString("-").takeIf { fixed != parts }
        }
        // Un accent oublié d'abord : « trouvee » est « trouvée », pas « trouve ».
        search(word, azerty, lean, TINY)?.takeIf { it.second > -6f }?.let { return it.first }
        if (isName) return null
        val limit = when (word.length) { 2 -> TINY; 3 -> 0.75f; 4 -> 1.05f; 5 -> 1.25f; 6, 7 -> 1.6f; else -> 2f }
        val found = search(word, azerty, lean, limit)
        // « lappli », « daccord » : l'apostrophe a été oubliée.
        val elided = ELISIONS.filter { word.startsWith(it) && word.length - it.length >= 4 }.firstNotNullOfOrNull { start ->
            val rest = word.drop(start.length)
            if (rest.first() !in VOWELS) return@firstNotNullOfOrNull null
            val whole = find(rest)
            val best = if (whole >= 0 && french(whole) > -5.5f) rest to french(whole) else search(rest, azerty, 9f, TINY)?.takeIf { it.second > -5.6f }
            best?.let { "$start'${it.first}" to it.second - 0.5f }
        }
        if (elided != null && lean > -0.5f && elided.second > (found?.second ?: NONE)) return elided.first
        return found?.first
    }

    // Recherche

    private val typed = IntArray(LONGEST)
    private var length = 0
    private val path = IntArray(DEEPEST)
    private val rows = Array(DEEPEST + 1) { FloatArray(LONGEST + 1) }
    private val near = arrayOf(costs(QWERTY), costs(AZERTY))
    private var swap = near[0]
    private var limit = 0f
    private var lean = 0f
    private var isName = false
    private var best = ""
    private var bestScore = NONE
    private var secondScore = NONE

    /** Le mot le plus probable à moins de [limit] fautes, avec sa note ; nul si rien ne se détache. */
    private fun search(word: String, azerty: Boolean, lean: Float, limit: Float): Pair<String, Float>? {
        length = word.length
        for (i in word.indices) typed[i] = LETTERS.indexOf(word[i])
        swap = near[if (azerty) 1 else 0]
        this.limit = limit
        this.lean = lean
        best = ""; bestScore = NONE; secondScore = NONE
        rows[0][0] = 0f
        for (i in 1..length) rows[0][i] = rows[0][i - 1] + extra(i)
        descend(0, 0)
        return if (bestScore > LOWEST && (limit == TINY || bestScore - secondScore > MARGIN)) best to bestScore else null
    }

    private fun descend(node: Int, depth: Int) {
        if (depth == DEEPEST) return
        for (child in first[node] until first[node] + children(node)) {
            val letter = letter(child)
            path[depth] = letter
            val above = rows[depth]
            val row = rows[depth + 1]
            row[0] = above[0] + missing(letter, depth)
            var least = row[0]
            for (i in 1..length) {
                val key = typed[i - 1]
                // On se trompe rarement de première lettre, sauf d'accent.
                var cost = above[i - 1] + if (key == letter) 0f else swap[letter * SIZE + key].let { if (i == 1 && depth == 0 && it > TINY) it + FIRST else it }
                cost = min(cost, above[i] + missing(letter, depth))
                cost = min(cost, row[i - 1] + extra(i))
                if (i > 1 && depth > 0 && key == path[depth - 1] && typed[i - 2] == letter && key != letter) cost = min(cost, rows[depth - 1][i - 2] + TURNED)
                row[i] = cost
                least = min(least, cost)
            }
            if (row[length] <= limit) weigh(child, depth, row[length])
            if (least <= limit) descend(child, depth + 1)
        }
    }

    private fun weigh(node: Int, depth: Int, cost: Float) {
        // L'autre langue reste possible, mais moins, à mesure que la phrase penche.
        val frequency = max(french(node) + min(lean, 0f) * STRANGER, english(node) - max(lean, 0f) * STRANGER)
        if (frequency < -8f) return
        val score = frequency - cost * PRICE
        if (score > bestScore) {
            secondScore = bestScore
            bestScore = score
            best = String(CharArray(depth + 1) { LETTERS[path[it]] })
        } else if (score > secondScore) secondScore = score
    }

    /** La lettre [letter] manque à ce qui a été tapé. */
    private fun missing(letter: Int, depth: Int) = when {
        letter == APOSTROPHE -> 0.1f
        letter == HYPHEN -> 0.2f
        depth == 0 -> 1.2f
        path[depth - 1] == letter -> 0.45f
        else -> 0.85f
    }

    /** La [i]e lettre tapée est en trop : doublée, ou une voisine touchée en passant. */
    private fun extra(i: Int): Float {
        val key = typed[i - 1]
        val before = if (i > 1) typed[i - 2] else -1
        val after = if (i < length) typed[i] else -1
        return when {
            key == before -> 0.45f
            before >= 0 && swap[before * SIZE + key] < 0.9f || after >= 0 && swap[after * SIZE + key] < 0.9f -> 0.75f
            else -> 1f
        }
    }

    companion object {
        const val LETTERS = "abcdefghijklmnopqrstuvwxyzàâäæçéèêëîïôöœùûüÿñ'-"
        private const val PLAIN = "abcdefghijklmnopqrstuvwxyzaaaaceeeeiiooouuuyn'-"
        private const val SIZE = LETTERS.length
        private const val APOSTROPHE = SIZE - 2
        private const val HYPHEN = SIZE - 1
        private const val MAGIC = 0x4B4D4F31
        private const val HEAD = 12
        private const val LONGEST = 24
        private const val DEEPEST = 27
        private const val NONE = -99f

        // Réglés sur des milliers de fautes courantes, contre les 20 000 mots les plus fréquents de chaque langue.
        private const val TINY = 0.32f
        private const val TURNED = 0.65f
        private const val FIRST = 0.3f
        private const val PRICE = 2.4f
        private const val STRANGER = 1.5f
        private const val LOWEST = -8.6f
        private const val MARGIN = 0.25f

        private const val VOWELS = "aàâeéèêiîoôuhœy"
        private val ELISIONS = listOf("l", "d", "j", "m", "t", "s", "n", "c", "qu", "jusqu", "lorsqu", "puisqu", "quoiqu", "quelqu", "presqu", "aujourd")
        /** Trop courts pour être devinés, ou justes mais presque toujours une faute. Vrai : en français. */
        private val SHORT = mapOf("ca" to ("ça" to true), "jai" to ("j'ai" to true), "jen" to ("j'en" to true), "jy" to ("j'y" to true),
            "cest" to ("c'est" to true), "sest" to ("s'est" to true), "nest" to ("n'est" to true), "nai" to ("n'ai" to true), "dun" to ("d'un" to true),
            "lun" to ("l'un" to true), "quil" to ("qu'il" to true), "quils" to ("qu'ils" to true), "quon" to ("qu'on" to true), "quun" to ("qu'un" to true),
            "quune" to ("qu'une" to true), "im" to ("i'm" to false), "ive" to ("i've" to false), "cant" to ("can't" to false), "wont" to ("won't" to false),
            "didnt" to ("didn't" to false), "thats" to ("that's" to false), "whats" to ("what's" to false), "teh" to ("the" to false))

        private val QWERTY = listOf("qwertyuiop", "asdfghjkl'", "zxcvbnm")
        private val AZERTY = listOf("azertyuiop", "qsdfghjklm", "wxcvbn")

        /** Le prix d'une lettre pour une autre, selon l'écart entre leurs touches. */
        private fun costs(layout: List<String>): FloatArray {
            // La troisième rangée commence après Maj.
            fun place(letter: Char) = layout.indices.firstNotNullOfOrNull { row -> layout[row].indexOf(letter).takeIf { it >= 0 }?.let { (it + if (row == 2) 1.3f else 0f) to row } }
            return FloatArray(SIZE * SIZE) { index ->
                val a = PLAIN[index / SIZE]
                val b = PLAIN[index % SIZE]
                val one = place(a)
                val two = place(b)
                when {
                    a == b -> 0.1f
                    one == null || two == null -> 1.2f
                    one.second == two.second -> if (abs(one.first - two.first) < 1.1f) 0.65f else 1.2f
                    abs(one.second - two.second) > 1 -> 1.2f
                    else -> abs(one.first - two.first).let { if (it < 0.8f) 0.7f else if (it < 1.4f) 0.85f else 1.2f }
                }
            }
        }
    }
}

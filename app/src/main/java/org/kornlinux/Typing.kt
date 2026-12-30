package org.kornlinux

/**
 * Suit ce qui est tapé au petit clavier pour corriger le mot fini. Une appli Linux ne laisse pas lire ses champs : on ne sait
 * que ce qui a été tapé depuis le dernier toucher. Rien n'est changé avant un espace : ni un mot de passe, ni une adresse, ni une
 * commande d'un seul mot. Rien d'Android ici, comme [Speller]. Un seul fil, sauf pour ce que rend [guess].
 */
class Typing(private val speller: Speller, kept: Set<String>) {
    /** Les mots que la personne a voulu garder tels quels. */
    var kept = kept
        private set

    /** Remplacer [old], juste avant le curseur, par [new]. */
    class Edit(val old: String, val new: String)
    /** Le mot [word], entre [before] et [after], qui sont sa ponctuation. */
    private class Token(val before: String, val word: String, val after: String)

    private val line = StringBuilder()
    /** Le début de [line] suit un texte inconnu : le premier mot n'est peut-être qu'un morceau. */
    private var cut = false
    private var lean = 0f
    private var undo: Pair<Edit, String>? = null

    /** Le champ est neuf, ou commence une ligne. */
    fun reset() { line.clear(); cut = false; undo = null; lean *= 0.6f }

    /** Le curseur est peut-être ailleurs. Au milieu d'un mot, la suite n'en serait qu'un morceau : elle n'est pas corrigée. */
    fun moved() { val inside = line.lastOrNull()?.isWhitespace()?.not() ?: cut; reset(); cut = inside }

    fun forget() { kept = emptySet() }

    private fun token(): Token? {
        val chunk = line.takeLastWhile { !it.isWhitespace() }.toString()
        if (cut && chunk.length == line.length) return null
        val before = chunk.takeWhile { it in OPENING }
        val after = chunk.drop(before.length).takeLastWhile { it in CLOSING }
        val word = chunk.substring(before.length, chunk.length - after.length)
        return if (word.isEmpty() || word.any { !it.isLetter() && it !in "'’-" }) null else Token(before, word, after)
    }

    /** Le mot en cours, s'il peut être corrigé. */
    val word get() = token()?.word

    /** Aucun mot n'est encore fini dans ce champ. */
    val isFirst get() = line.none { it.isWhitespace() }

    /** Cherche ce qu'un espace ferait du mot en cours : quelques millisecondes, sur n'importe quel fil. Rend nul s'il est bien ainsi. */
    fun guess(azerty: Boolean): (() -> String?)? {
        val word = word ?: return null
        val inside = line.dropLastWhile { !it.isWhitespace() }.trimEnd().lastOrNull().let { it != null && it !in ".!?" }
        val lean = lean
        val kept = kept
        return { synchronized(speller) { speller.correct(word, azerty, lean, kept, inside) } }
    }

    /** [text] vient d'être tapé, et sera écrit tel quel. */
    fun add(text: String) {
        undo = null
        line.append(text)
        if (line.length > 200) { line.delete(0, 100); cut = true }
    }

    /** Un espace : le mot est fini. Rend le changement à faire, espace compris, ou nul s'il n'y a que l'espace à écrire. */
    fun space(azerty: Boolean): Edit? {
        val token = token()
        val right = guess(azerty)?.invoke()
        (right ?: token?.word)?.let { lean = (lean * 0.75f + synchronized(speller) { speller.leaning(it) } * 0.5f).coerceIn(-1f, 1f) }
        if (token == null || right == null) { add(" "); return null }
        val edit = Edit(token.word + token.after, right + token.after + " ")
        line.setLength(line.length - edit.old.length)
        line.append(edit.new)
        undo = edit to token.word
        return edit
    }

    /** La touche Effacer : juste après une correction, elle rend le mot tapé, et le retient. Nul : effacer une lettre. */
    fun erase(): Edit? {
        val (edit, word) = undo ?: run {
            if (line.isEmpty()) cut = true else line.setLength(line.length - 1)
            return null
        }
        undo = null
        kept += word.lowercase().replace('’', '\'')
        line.setLength(line.length - edit.new.length)
        line.append(edit.old)
        return Edit(edit.new, edit.old)
    }

    private companion object {
        const val OPENING = "(\"'«[“‘¿¡"
        const val CLOSING = ".,!?;:)]»\"”’…'"
    }
}

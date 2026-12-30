package org.kornlinux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Tape des phrases comme au petit clavier et regarde ce qui s'écrit. « ⌫ » : la touche Effacer. */
class TypingTest {
    private val typing = Typing(speller, emptySet())

    private fun type(keys: String, azerty: Boolean = true): String {
        val field = StringBuilder()
        fun apply(edit: Typing.Edit) {
            assertTrue("« ${edit.old} » devrait finir « $field »", field.endsWith(edit.old))
            field.setLength(field.length - edit.old.length)
            field.append(edit.new)
        }
        for (key in keys) when (key) {
            ' ' -> typing.space(azerty)?.let(::apply) ?: field.append(' ')
            '⌫' -> typing.erase()?.let(::apply) ?: field.setLength(maxOf(0, field.length - 1))
            else -> { typing.add(key.toString()); field.append(key) }
        }
        return field.toString()
    }

    private fun gives(typed: String, right: String, azerty: Boolean = true) { typing.reset(); assertEquals(right, type("$typed ", azerty).dropLast(1)) }
    private fun leaves(text: String) = gives(text, text)

    @Test fun french() {
        gives("jai pas compri, cest quoi le probleme", "j'ai pas compris, c'est quoi le problème")
        gives("la fenetre est tres lente et lecran devient noir", "la fenêtre est très lente et l'écran devient noir")
        gives("ca marche, meme sur mon telephone", "ça marche, même sur mon téléphone")
        gives("il faut quiter lappli", "il faut quitter l'appli")
        gives("elle est trouvee", "elle est trouvée")
    }

    @Test fun english() {
        gives("i dont know whats hapening", "I don't know what's happening", azerty = false)
        gives("make teh button biger and move it to the rigth", "make the button bigger and move it to the right", azerty = false)
        gives("the keybiard is smaller so it doesnt take all the plaxe", "the keyboard is smaller so it doesn't take all the place")
        gives("the meme is funny", "the meme is funny")
    }

    @Test fun capitals() {
        gives("Fenetre", "Fenêtre")
        gives("Hapening now", "Happening now")
        leaves("OK le HTML et le iPhone")
        leaves("le site de Mathys et de Scarton")
    }

    @Test fun leavesWhatIsMeant() {
        leaves("va sur cuprio.dev ou https://github.com/moi/truc")
        leaves("jean.dupont@exemple.fr npm install --save-dev src/main.py /etc/hosts")
        leaves("mdr tkt frr lol idk btw wesh")
        leaves("un cœur, une sœur, une œuvre, Israël et Noël")
        leaves("roblox minecraft github python kotlin pme gta seo hlm")
    }

    @Test fun nothingBeforeASpace() = assertEquals("mtodepasse", type("mtodepasse"))

    @Test fun punctuationStays() {
        gives("(probleme), \"fenetre\" !", "(problème), \"fenêtre\" !")
        gives("un probleme...", "un problème...")
    }

    @Test fun eraseGivesTheWordBack() {
        assertEquals("un keybiard", type("un keybiard ⌫"))
        assertTrue("keybiard" in typing.kept)
        typing.reset()
        assertEquals("un keybiard ", type("un keybiard "))
        assertEquals("un keybiarr ⌫⌫".dropLast(4), type("un keybiard ⌫⌫"))
    }

    /** Effacé plus loin que ce qui a été tapé : le début du mot est inconnu, donc rien n'est corrigé. */
    @Test fun unknownStart() = assertEquals("iard ", type("⌫iard "))

    /** Le curseur bouge au milieu d'un mot : la suite n'est pas un mot. Entre deux mots, si. */
    @Test fun cursorMoves() {
        type("my keyb"); typing.moved()
        assertEquals("oard the ", type("oard teh "))
        type("one word "); typing.moved()
        assertEquals("the ", type("teh "))
    }

    /** Un texte sans faute ressort tel quel. */
    @Test fun cleanTexts() {
        val strings = File("src/main/res/values").listFiles()!!.filter { it.name.startsWith("strings") }.sorted().joinToString(" ") { it.readText() }
        val words = Regex(">([^<>]+)<").findAll(strings).joinToString(" ") { it.groupValues[1] }.replace('’', '\'').replace('\u00a0', ' ').split(Regex("\\s+")).filter { it.isNotEmpty() }
        val changed = words.filter { word -> type("$word ") != "$word " }
        assertTrue("${words.size} mots, changés : $changed", words.size > 1500 && changed.size <= words.size / 500)
    }

    private companion object { val speller = Speller(File("src/main/res/raw/words.bin").readBytes()) }
}

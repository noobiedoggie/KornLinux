package org.kornlinux

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.FrameLayout

/** Ce que KornLinux offre à ses applis. Tout s'appelle depuis le fil principal. */
interface Shell {
    val activity: Activity
    val linux: Linux
    val options: Options

    /** Ouvre [app] ou la ramène devant ; [argument] est ce qu'elle doit ouvrir : adresse, chemin Linux ou commande. */
    fun open(app: App, argument: String? = null, beside: Boolean = false)
    fun close(screen: Screen)
    fun home()

    /** Une phrase simple en bas de l'écran, avec un bouton pour corriger si [label] est donné. */
    fun notice(text: String, label: String? = null, action: () -> Unit = {})
    fun startForResult(intent: Intent, then: (resultCode: Int, data: Intent?) -> Unit)
    fun requestPermission(permission: String, then: (granted: Boolean) -> Unit)
}

/** Une appli ouverte. Elle reste attachée à la fenêtre jusqu'à sa fermeture : la cacher ne la détruit pas. */
@SuppressLint("ViewConstructor")
abstract class Screen(val shell: Shell, val app: App) : FrameLayout(shell.activity) {
    /** Nom affiché dans les applis ouvertes. */
    open val title: String get() = app.name

    open fun onShow() {}
    open fun onHide() {}

    /** Un geste commence qui peut faire quitter l'appli : dernier moment pour en garder une image. */
    open fun onLeaving() {}

    /** L'appli était déjà ouverte et doit ouvrir autre chose. */
    open fun onArgument(argument: String) {}

    /** Geste Retour. */
    open fun onBack() {}

    /** Le clavier couvre [height] pixels du bas de cette vue. */
    open fun onKeyboard(height: Int) = setPadding(0, 0, 0, height)

    /** Dernier appel avant de disparaître : tout arrêter. */
    open fun onClose() {}
}

/** Les réglages. */
class Options(context: Context) {
    private val store = context.getSharedPreferences("reglages", Context.MODE_PRIVATE)

    /** Taille d'affichage : 0 petite, 1 normale, 2 grande. */
    var size: Int
        get() = store.getInt("taille", 1)
        set(value) = store.edit().putInt("taille", value).apply()

    /** Facteur appliqué aux textes et aux logiciels Linux. */
    val zoom get() = floatArrayOf(0.85f, 1f, 1.2f)[size]

    /** Logiciels Linux affichés en pleine définition ; sinon plus rapides mais moins nets. */
    var sharp by flag("net", true)

    /** Ferme les applis d'Android à l'ouverture, avec Shizuku. */
    var performance by flag("performances", false)

    /** Lève la limite de programmes d'Android, avec Shizuku : sans cela, il arrête les logiciels Linux au hasard. */
    var unlimited by flag("programmes", true)

    /** Mode Concentration : notifications masquées, sauf appels et alarmes. */
    var focus by flag("concentration", false)

    /** Mode Verrouillé : les menus et les gestes d'Android ne répondent plus. */
    var locked by flag("bloque", true)

    /** Le clavier de KornLinux, plus bas que celui du téléphone. */
    var smallKeyboard by flag("petit clavier", true)

    /** Le petit clavier corrige les fautes de frappe. Lu par [KeyboardService], dans son processus. */
    var correction by flag("correction", true)

    /** L'avertissement sur l'isolation de Claude a été lu. */
    var isolationSeen by flag("isolation", false)

    var lastBackup: Long
        get() = store.getLong("sauvegarde", 0)
        set(value) = store.edit().putLong("sauvegarde", value).apply()

    private fun flag(name: String, default: Boolean) = object : kotlin.properties.ReadWriteProperty<Options, Boolean> {
        override fun getValue(thisRef: Options, property: kotlin.reflect.KProperty<*>) = store.getBoolean(name, default)
        override fun setValue(thisRef: Options, property: kotlin.reflect.KProperty<*>, value: Boolean) = store.edit().putBoolean(name, value).apply()
    }
}

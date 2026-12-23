package eu.ocnotes.ui.editor

import android.text.InputFilter
import android.widget.EditText

/**
 * Pose une grosse note dans le champ par morceaux : le premier écran se lit
 * tout de suite, la suite arrive image par image.
 *
 * D'un bloc, `setText` met en page la note entière en figeant l'écran : 1 à
 * 1,2 s pour 300 ko sur un Redmi Note 12, 2 à 3 s en version de débogage. La
 * mise en page n'a pas de version asynchrone pour un champ modifiable
 * (`PrecomputedText` ne survit pas à la copie dans l'`Editable`).
 *
 * D'ici la fin, le champ ne prend pas le focus : une frappe se mêlerait à la
 * suite du texte, et une note incomplète ne doit jamais être enregistrée.
 * L'appelant n'attache donc la session qu'à [surFin].
 */
internal class ChargementParMorceaux(
    private val vue: EditText,
    private val texte: String,
    /** Exécute un ajout sans que le champ se recadre sur son curseur. */
    private val sansSuivi: (() -> Unit) -> Unit,
    /** Vrai pendant que l'on défile : le chargement laisse alors la place. */
    private val enGeste: () -> Boolean,
    private val surAjout: () -> Unit,
    private val surFin: () -> Unit,
) {
    private var pose = 0

    /** Caractères mis en page par milliseconde, d'après le dernier morceau. */
    private var vitesse = VITESSE_INITIALE

    fun commencer() {
        vue.isFocusable = false
        pose = finDeMorceau(texte, 0, PREMIER_MORCEAU)
        vue.setText(texte.substring(0, pose), android.widget.TextView.BufferType.EDITABLE)
        vue.postOnAnimation(::continuer)
    }

    private fun continuer() {
        // Écran quitté entre-temps : la session n'a jamais été attachée, rien
        // de ce texte partiel ne peut être enregistré.
        if (!vue.isAttachedToWindow) return
        if (pose < texte.length) {
            val cible = if (enGeste()) CIBLE_GESTE_MS else CIBLE_REPOS_MS
            val fin = finDeMorceau(texte, pose, tailleDeMorceau(vitesse, cible))
            val t0 = System.nanoTime()
            sansSuivi { ajouter(pose, fin) }
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            vitesse = (fin - pose) / ms.coerceAtLeast(1.0)
            pose = fin
            surAjout()
        }
        if (pose < texte.length) {
            vue.postOnAnimation(::continuer)
        } else {
            vue.isFocusableInTouchMode = true
            surFin()
        }
    }

    /** Sans les filtres : celui d'Android noterait l'ajout dans la pile d'annulation. */
    private fun ajouter(debut: Int, fin: Int) {
        val filtres = vue.filters
        vue.text.filters = emptyArray<InputFilter>()
        try {
            vue.text.append(texte, debut, fin)
        } finally {
            // Par la vue, qui remet aussi son propre filtre d'annulation.
            vue.filters = filtres
        }
    }

    companion object {
        /** En deçà, tout tient dans un temps d'ouverture qui ne se remarque pas. */
        const val SEUIL = 40_000

        /** Quelques écrans : de quoi lire et commencer à défiler. */
        private const val PREMIER_MORCEAU = 8_000
        private const val TAILLE_MIN = 2_000
        private const val TAILLE_MAX = 60_000

        /** Prudente : le deuxième morceau suivra la vraie vitesse du téléphone. */
        private const val VITESSE_INITIALE = 100.0

        /**
         * Temps de mise en page visé par image. Chaque image coûte aussi son
         * dessin : de petits morceaux gardent le défilement souple, mais
         * doublent presque l'attente avant de pouvoir écrire. On ne les prend
         * donc petits que sous le doigt ; au repos, seul le tout début d'un
         * geste peut attendre un dixième de seconde.
         */
        const val CIBLE_GESTE_MS = 24.0
        const val CIBLE_REPOS_MS = 100.0

        /**
         * Fin d'un morceau d'environ [taille] caractères : juste avant un saut
         * de ligne, pour qu'aucune ligne déjà affichée ne change ensuite. Un
         * paragraphe plus long que le morceau est pris entier.
         */
        fun finDeMorceau(texte: String, debut: Int, taille: Int): Int {
            val cible = debut + taille
            if (cible >= texte.length) return texte.length
            val avant = texte.lastIndexOf('\n', cible)
            if (avant > debut) return avant
            val apres = texte.indexOf('\n', cible)
            return if (apres < 0) texte.length else apres
        }

        /** Caractères à poser pour y passer [cible] millisecondes, à [vitesse] par milliseconde. */
        fun tailleDeMorceau(vitesse: Double, cible: Double): Int =
            (vitesse * cible).toInt().coerceIn(TAILLE_MIN, TAILLE_MAX)
    }
}

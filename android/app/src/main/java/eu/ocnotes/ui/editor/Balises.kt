package eu.ocnotes.ui.editor

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Les balises d'une note, telles que l'analyseur de l'aperçu les situe
 * (`markdown.Carte`, côté Go) : des plages `[debut, fin)` en offsets UTF-16,
 * triées, sans chevauchement, qui ne franchissent jamais un saut de ligne.
 *
 * Entre une frappe et la carte suivante, [decaler] les garde en face de leur
 * texte.
 */
internal class Balises private constructor(
    private val debuts: IntArray,
    private val fins: IntArray,
) {
    val nombre: Int get() = debuts.size

    /** Chaque frappe décale une copie, jamais la carte partagée. */
    fun copie() = Balises(debuts.copyOf(), fins.copyOf())

    /**
     * Les plages qui touchent `[debut, fin)`, dans l'ordre. Deux balises
     * collées (« - » et « [ ] ») n'en font qu'une : autant de spans en moins.
     */
    fun entre(debut: Int, fin: Int, plage: (Int, Int) -> Unit) {
        var i = premiereApres(debut)
        while (i < debuts.size && debuts[i] < fin) {
            val d = debuts[i]
            var f = fins[i]
            i++
            while (i < debuts.size && debuts[i] == f && f < fin) f = fins[i++]
            // Une plage vidée par un effacement attend la prochaine carte.
            if (f > d) plage(d, f)
        }
    }

    /** Première plage qui finit après [position]. */
    private fun premiereApres(position: Int): Int {
        var bas = 0
        var haut = fins.size
        while (bas < haut) {
            val milieu = (bas + haut) ushr 1
            if (fins[milieu] > position) haut = milieu else bas = milieu + 1
        }
        return bas
    }

    /**
     * Suit une modification : [avant] caractères remplacés par [apres] à partir
     * de [depart]. Ce qu'on tape au bord d'une balise n'en fait pas partie,
     * comme pour les spans posés dessus.
     */
    fun decaler(depart: Int, avant: Int, apres: Int) {
        val finAvant = depart + avant
        val delta = apres - avant
        for (i in debuts.indices) {
            if (fins[i] <= depart) continue
            debuts[i] = when {
                debuts[i] >= finAvant -> debuts[i] + delta
                debuts[i] >= depart -> depart + apres
                else -> debuts[i]
            }
            fins[i] = when {
                fins[i] >= finAvant -> fins[i] + delta
                else -> depart
            }.coerceAtLeast(debuts[i])
        }
    }

    companion object {
        val AUCUNE = Balises(IntArray(0), IntArray(0))

        /** Format de `Carte.Binaire` : à changer des deux côtés à la fois. */
        private const val VERSION = 1
        private const val ENTIERS_EN_TETE = 3
        private const val ENTIERS_PAR_ELEMENT = 6
        private const val ENTIERS_PAR_MARQUE = 4

        /** Genre `MarqueRetrait` : des blancs, qu'aucune couleur ne montre. */
        private const val GENRE_RETRAIT = 2

        /**
         * Décode la carte : version, nombre d'éléments, nombre de marques, les
         * éléments, puis les marques (genre, début, fin, élément), en entiers
         * de 32 bits petit-boutistes.
         */
        fun lire(carte: ByteArray): Balises {
            val entiers = ByteBuffer.wrap(carte).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            if (entiers.limit() < ENTIERS_EN_TETE || entiers[0] != VERSION) return AUCUNE
            val elements = entiers[1]
            val marques = entiers[2]
            val origine = ENTIERS_EN_TETE + ENTIERS_PAR_ELEMENT * elements
            if (entiers.limit() < origine + ENTIERS_PAR_MARQUE * marques) return AUCUNE
            val debuts = IntArray(marques)
            val fins = IntArray(marques)
            var n = 0
            for (i in 0 until marques) {
                val p = origine + ENTIERS_PAR_MARQUE * i
                if (entiers[p] == GENRE_RETRAIT) continue
                debuts[n] = entiers[p + 1]
                fins[n] = entiers[p + 2]
                n++
            }
            return Balises(debuts.copyOf(n), fins.copyOf(n))
        }
    }
}

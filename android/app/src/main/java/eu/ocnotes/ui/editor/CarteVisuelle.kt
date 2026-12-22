package eu.ocnotes.ui.editor

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Une façon de montrer un morceau de la note. */
internal enum class GenreHabit(
    /** Vrai si elle change la place que prend le texte. */
    val metrique: Boolean,
) {
    CACHEE(true),
    LIGNE_CACHEE(true),
    TITRE(true), // info : niveau, 1 à 6
    GRAS(true),
    ITALIQUE(true),
    BARRE(false),
    CODE(true),
    CHASSE_FIXE(true),
    BALISE(false), // balise visible, en couleur
    ENTITE(true), // info : empreinte de son code
}

/** [genre] appliqué à `[debut, fin)`, sur une seule ligne. */
internal data class Habit(val genre: GenreHabit, val info: Int, val debut: Int, val fin: Int)

/**
 * La carte de la note (`markdown.Carte`, côté Go), lue pour l'édition
 * visuelle : quelle partie de chaque ligne se montre comment.
 *
 * Comme [Balises], elle suit la frappe ([decaler]) en attendant la carte
 * suivante. Sans Android, pour être testée telle quelle.
 */
internal class CarteVisuelle private constructor(
    // Éléments retenus, dans l'ordre de la source.
    private val genres: IntArray,
    private val infos: IntArray,
    private val debuts: IntArray,
    private val fins: IntArray,
    private val debutsContenu: IntArray,
    private val finsContenu: IntArray,
    // Balises, triées et sans chevauchement ; `elements` renvoie aux tableaux
    // ci-dessus, -1 quand l'élément n'est pas de ceux qu'on retient.
    private val genresMarques: IntArray,
    private val debutsMarques: IntArray,
    private val finsMarques: IntArray,
    private val elements: IntArray,
) {
    /** Plus grande fin jusqu'à chaque élément : croissante, donc cherchable. */
    private val finsMax = IntArray(genres.size)

    init {
        calculerFinsMax()
    }

    private fun calculerFinsMax() {
        var max = 0
        for (i in fins.indices) {
            if (fins[i] > max) max = fins[i]
            finsMax[i] = max
        }
    }

    /** Chaque frappe décale une copie, jamais la carte partagée. */
    fun copie() = CarteVisuelle(
        genres, infos, debuts.copyOf(), fins.copyOf(), debutsContenu.copyOf(), finsContenu.copyOf(),
        genresMarques, debutsMarques.copyOf(), finsMarques.copyOf(), elements,
    )

    /**
     * Ce qu'il faut montrer de la ligne `[debut, fin)`, saut de ligne exclu.
     *
     * Les balises d'un élément que touche [curseurA] ou [curseurB] (-1 : pas
     * de curseur) restent visibles. [simple] n'autorise que ce qui ne change
     * pas la mise en page : les balises en couleur.
     */
    fun habits(
        texte: CharSequence,
        debut: Int,
        fin: Int,
        curseurA: Int,
        curseurB: Int,
        simple: Boolean = false,
    ): List<Habit> {
        val habits = ArrayList<Habit>()
        fun ajouter(genre: GenreHabit, d: Int, f: Int, info: Int = 0) {
            val a = maxOf(d, debut)
            val b = minOf(f, fin)
            if (b > a && !(simple && genre.metrique)) habits += Habit(genre, info, a, b)
        }

        parcourirElements(debut, fin) { i ->
            when (genres[i]) {
                // Toute la ligne, balises et blancs de fin compris : ils
                // gardent la taille du titre quand ils réapparaissent.
                TITRE -> ajouter(GenreHabit.TITRE, debuts[i], fin, infos[i])
                GRAS -> ajouter(GenreHabit.GRAS, debutsContenu[i], finsContenu[i])
                ITALIQUE -> ajouter(GenreHabit.ITALIQUE, debutsContenu[i], finsContenu[i])
                BARRE -> ajouter(GenreHabit.BARRE, debutsContenu[i], finsContenu[i])
                CODE -> ajouter(GenreHabit.CODE, debutsContenu[i], finsContenu[i])
                // Pas encore mis en forme, mais illisibles sans alignement.
                BLOC_CODE, TABLEAU -> ajouter(GenreHabit.CHASSE_FIXE, debuts[i], fins[i])
            }
        }

        var k = premier(finsMarques, debut + 1)
        while (k < debutsMarques.size && debutsMarques[k] < fin) {
            val d = debutsMarques[k]
            val f = finsMarques[k]
            val i = elements[k]
            val genre = genresMarques[k]
            k++
            if (f <= d || genre == MARQUE_RETRAIT) continue
            val visible = simple || when {
                genre == MARQUE_ECHAPPE || genre == MARQUE_ENTITE ->
                    curseurA in d..f || curseurB in d..f
                // Balise d'un élément qu'on ne met pas en forme (lien, liste…).
                i < 0 -> true
                // « ## » sans titre : cachée, la ligne semblerait vide.
                debutsContenu[i] >= finsContenu[i] -> true
                else -> touche(texte, i, curseurA) || touche(texte, i, curseurB)
            }
            when {
                visible -> ajouter(GenreHabit.BALISE, d, f)
                // « \* » : seule la barre oblique disparaît.
                genre == MARQUE_ECHAPPE -> ajouter(GenreHabit.CACHEE, d, d + 1)
                genre == MARQUE_ENTITE ->
                    ajouter(GenreHabit.ENTITE, d, f, texte.subSequence(d, minOf(f, fin)).toString().hashCode())
                genre == MARQUE_SOULIGNE && (debut until d).all { texte[it].isWhitespace() } ->
                    ajouter(GenreHabit.LIGNE_CACHEE, debut, fin)
                else -> ajouter(GenreHabit.CACHEE, d, f)
            }
        }
        return habits
    }

    /**
     * Les lignes entières que [curseur] peut changer : la sienne et celles des
     * éléments qu'il touche.
     */
    fun plageDuCurseur(texte: CharSequence, curseur: Int): IntRange {
        var debut = debutLigne(texte, curseur)
        var fin = finLigne(texte, curseur)
        parcourirElements(debut, fin) { i ->
            if (genres[i] <= DERNIER_BLOC && genres[i] != TITRE) return@parcourirElements
            if (touche(texte, i, curseur)) {
                debut = minOf(debut, debutLigne(texte, debuts[i]))
                fin = maxOf(fin, finLigne(texte, fins[i]))
            }
        }
        return debut..fin
    }

    /** Un titre est touché dès que le curseur est sur sa ligne ; le reste, bords compris. */
    private fun touche(texte: CharSequence, i: Int, curseur: Int): Boolean = when {
        curseur < 0 -> false
        genres[i] == TITRE -> curseur in debutLigne(texte, debuts[i])..finLigne(texte, fins[i])
        else -> curseur in debuts[i]..fins[i]
    }

    /** Éléments qui touchent `[debut, fin]`. */
    private inline fun parcourirElements(debut: Int, fin: Int, action: (Int) -> Unit) {
        var i = premier(finsMax, debut)
        // Bornes figées : l'action peut élargir les siennes.
        while (i < debuts.size && debuts[i] <= fin) {
            if (fins[i] >= debut) action(i)
            i++
        }
    }

    /** Premier indice dont la valeur, croissante, atteint [seuil]. */
    private fun premier(valeurs: IntArray, seuil: Int): Int {
        var bas = 0
        var haut = valeurs.size
        while (bas < haut) {
            val milieu = (bas + haut) ushr 1
            if (valeurs[milieu] >= seuil) haut = milieu else bas = milieu + 1
        }
        return bas
    }

    /**
     * Suit une modification : [avant] caractères remplacés par [apres] à partir
     * de [depart]. [saut] est la place du premier saut de ligne inséré, -1 s'il
     * n'y en a pas.
     *
     * Ce qu'on tape au bord intérieur d'une mise en forme en fait partie
     * (« **mot|** »), comme au bout d'un titre ; au bord extérieur, non.
     */
    fun decaler(depart: Int, avant: Int, apres: Int, saut: Int = -1) {
        val finAvant = depart + avant
        val delta = apres - avant
        // Une borne qui reste à gauche de ce qu'on tape sur elle…
        fun aGauche(p: Int) = when {
            p <= depart -> p
            p >= finAvant -> p + delta
            else -> depart
        }
        // … ou qui passe à sa droite.
        fun aDroite(p: Int) = when {
            p >= finAvant -> p + delta
            p > depart -> depart + apres
            else -> p
        }

        for (i in debuts.indices) {
            if (fins[i] < depart) continue
            val titre = genres[i] == TITRE
            val ouvrante = debutsContenu[i] > debuts[i]
            val fermante = fins[i] > finsContenu[i]
            // Un bloc sans balise à lui ne grandit pas quand on écrit après.
            val finContenu = if (fermante || titre) aDroite(finsContenu[i]) else aGauche(finsContenu[i])
            val debutContenu = aGauche(debutsContenu[i]).let {
                if (debutsContenu[i] in (depart + 1) until finAvant) depart + apres else it
            }
            fins[i] = if (fermante) aGauche(fins[i]) else finContenu
            debuts[i] = if (ouvrante) aDroite(debuts[i]) else debutContenu
            debutsContenu[i] = maxOf(debutContenu, debuts[i])
            finsContenu[i] = maxOf(finContenu, debutsContenu[i])
            fins[i] = maxOf(fins[i], finsContenu[i])
            // Un titre « ## » tient sur une ligne : Entrée y met fin.
            if (titre && ouvrante && saut >= debutsContenu[i] && saut <= fins[i]) {
                fins[i] = saut
                finsContenu[i] = saut
            }
        }
        for (k in debutsMarques.indices) {
            if (finsMarques[k] <= depart) continue
            val d = debutsMarques[k]
            debutsMarques[k] = when {
                d >= finAvant -> d + delta
                d >= depart -> depart + apres
                else -> d
            }
            finsMarques[k] = aGauche(finsMarques[k]).coerceAtLeast(debutsMarques[k])
        }
        calculerFinsMax()
    }

    companion object {
        val AUCUNE = IntArray(0).let { CarteVisuelle(it, it, it, it, it, it, it, it, it, it) }

        /** Format de `Carte.Binaire`, comme [Balises]. */
        private const val VERSION = 1
        private const val ENTIERS_EN_TETE = 3
        private const val ENTIERS_PAR_ELEMENT = 6
        private const val ENTIERS_PAR_MARQUE = 4

        // Genres d'éléments retenus (`GenreElement`, côté Go).
        private const val TITRE = 2
        private const val BLOC_CODE = 7
        private const val TABLEAU = 8
        private const val DERNIER_BLOC = 11
        private const val GRAS = 12
        private const val ITALIQUE = 13
        private const val BARRE = 14
        private const val CODE = 15
        private val RETENUS = setOf(TITRE, BLOC_CODE, TABLEAU, GRAS, ITALIQUE, BARRE, CODE)

        // Balises traitées à part (`GenreMarque`, côté Go).
        private const val MARQUE_RETRAIT = 2
        private const val MARQUE_SOULIGNE = 7
        private const val MARQUE_CLOTURE = 8
        private const val MARQUE_ECHAPPE = 10
        private const val MARQUE_ENTITE = 11
        private const val MARQUE_TABLEAU = 13

        /** Décode la carte ; [AUCUNE] si le format n'est pas celui attendu. */
        fun lire(carte: ByteArray): CarteVisuelle {
            val entiers = ByteBuffer.wrap(carte).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            if (entiers.limit() < ENTIERS_EN_TETE || entiers[0] != VERSION) return AUCUNE
            val nbElements = entiers[1]
            val nbMarques = entiers[2]
            val origine = ENTIERS_EN_TETE + ENTIERS_PAR_ELEMENT * nbElements
            if (entiers.limit() < origine + ENTIERS_PAR_MARQUE * nbMarques) return AUCUNE

            // Les conteneurs (listes, citations) couvrent des pages entières :
            // les écarter garde courte la recherche des éléments d'une ligne.
            val rangs = IntArray(nbElements) { -1 }
            var n = 0
            for (i in 0 until nbElements) {
                if (entiers[ENTIERS_EN_TETE + ENTIERS_PAR_ELEMENT * i] in RETENUS) rangs[i] = n++
            }
            val champs = Array(ENTIERS_PAR_ELEMENT) { IntArray(n) }
            for (i in 0 until nbElements) {
                if (rangs[i] < 0) continue
                for (c in champs.indices) {
                    champs[c][rangs[i]] = entiers[ENTIERS_EN_TETE + ENTIERS_PAR_ELEMENT * i + c]
                }
            }
            val marques = Array(ENTIERS_PAR_MARQUE) { c ->
                IntArray(nbMarques) { k -> entiers[origine + ENTIERS_PAR_MARQUE * k + c] }
            }
            for (k in 0 until nbMarques) {
                val genre = marques[0][k]
                val element = marques[3][k]
                // Clôtures et barres de tableau : visibles, tant que leur bloc
                // n'est pas mis en forme.
                marques[3][k] = if (element !in 0 until nbElements || genre == MARQUE_CLOTURE || genre == MARQUE_TABLEAU) {
                    -1
                } else {
                    rangs[element]
                }
            }
            return CarteVisuelle(
                champs[0], champs[1], champs[2], champs[3], champs[4], champs[5],
                marques[0], marques[1], marques[2], marques[3],
            )
        }
    }
}

/** Début de la ligne source qui contient [position]. */
internal fun debutLigne(texte: CharSequence, position: Int): Int {
    var i = position.coerceIn(0, texte.length)
    while (i > 0 && texte[i - 1] != '\n') i--
    return i
}

/** Fin de la ligne source qui contient [position], saut de ligne exclu. */
internal fun finLigne(texte: CharSequence, position: Int): Int {
    var i = position.coerceIn(0, texte.length)
    while (i < texte.length && texte[i] != '\n') i++
    return i
}

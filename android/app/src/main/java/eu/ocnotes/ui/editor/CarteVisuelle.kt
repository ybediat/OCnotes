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
    LIEN(false),
    IMAGE(true), // texte de remplacement
    MARGE(true), // info : voir [Marge]
    PUCE(true), // info : imbrication
    NUMERO(true), // info : empreinte de son texte
    CASE(true), // case à cocher, l'espace qui la suit comprise
    TACHE_FAITE(false),
    FOND_CODE(false), // va jusqu'au saut de ligne compris sur une ligne vide
    FILET(true),
    RANGEE(true), // ligne de tableau dessinée ; info : empreinte de sa [Rangee]
}

/**
 * Retrait d'une ligne de liste ou de citation, tenu dans l'info d'un [Habit].
 *
 * [barres] : citations ouvertes, une barre chacune. [niveau] : imbrication de
 * la liste. [liste] : 0 hors liste, 1 sur la ligne du marqueur, 2 sur les
 * suivantes, qui s'alignent sur son texte.
 */
internal data class Marge(val barres: Int, val niveau: Int, val liste: Int) {
    val info: Int get() = (barres.coerceAtMost(15) shl 8) or (niveau.coerceIn(0, 15) shl 4) or liste

    companion object {
        fun de(info: Int) = Marge(info shr 8, (info shr 4) and 15, info and 15)
    }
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
    // Conteneur de chaque balise : genre de l'élément de liste * 16 + son
    // imbrication, 0 hors liste.
    private val listes: IntArray,
) {
    /**
     * Plus grande fin jusqu'à chaque élément : croissante, donc cherchable.
     * Sans les tableaux : depuis l'une de ses lignes, la recherche passerait
     * par toutes les cellules qui précèdent.
     */
    private val finsMax = IntArray(genres.size)

    private val tableaux = genres.indices.filter { genres[it] == TABLEAU }.toIntArray()

    /** Grilles déjà calculées, par tableau ; une modification du tableau l'oublie. */
    private val grilles = HashMap<Int, Grille>()

    /** Au-delà, un tableau reste en source : ses colonnes seraient illisibles. */
    var colonnesMax = Int.MAX_VALUE

    /** Tableau à laisser en source, curseur sorti ([garderOuvert]) ; -1 sinon. */
    private var tenu = -1

    init {
        calculerFinsMax()
    }

    private fun calculerFinsMax() {
        var max = 0
        for (i in fins.indices) {
            if (fins[i] > max && genres[i] != TABLEAU) max = fins[i]
            finsMax[i] = max
        }
    }

    /** Chaque frappe décale une copie, jamais la carte partagée. */
    fun copie() = CarteVisuelle(
        genres, infos, debuts.copyOf(), fins.copyOf(), debutsContenu.copyOf(), finsContenu.copyOf(),
        genresMarques, debutsMarques.copyOf(), finsMarques.copyOf(), elements, listes,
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
        val t = tableauDe(debut, fin)
        if (t >= 0 && !simple && enGrille(texte, t, curseurA, curseurB)) {
            if (estSeparation(texte, t, debut, fin)) return listOf(Habit(GenreHabit.LIGNE_CACHEE, 0, debut, fin))
            dessinee(texte, t, debut, fin)?.let { return it.first }
        }
        return ligne(texte, debut, fin, curseurA, curseurB, simple, t)
    }

    /** La ligne de tableau que montre l'habit [GenreHabit.RANGEE] de `[debut, fin)`. */
    fun rangee(texte: CharSequence, debut: Int, fin: Int): Rangee? {
        val t = tableauDe(debut, fin)
        return if (t < 0) null else dessinee(texte, t, debut, fin)?.second
    }

    /** [habits] d'une ligne en source. [t] : le tableau dont elle fait partie, ou -1. */
    private fun ligne(
        texte: CharSequence,
        debut: Int,
        fin: Int,
        curseurA: Int,
        curseurB: Int,
        simple: Boolean,
        t: Int,
    ): List<Habit> {
        val habits = ArrayList<Habit>()
        var codeIndente = false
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
                LIEN, AUTOLIEN -> ajouter(GenreHabit.LIEN, debutsContenu[i], finsContenu[i])
                IMAGE -> ajouter(GenreHabit.IMAGE, debutsContenu[i], finsContenu[i])
                BLOC_CODE -> {
                    codeIndente = infos[i] == 1
                    ajouter(GenreHabit.CHASSE_FIXE, debut, fin)
                    // Une ligne vide n'a que son saut de ligne à habiller.
                    val bout = if (fin > debut) fin else minOf(fin + 1, texte.length)
                    if (bout > debut) habits += Habit(GenreHabit.FOND_CODE, 0, debut, bout)
                }
            }
        }
        // En source, un tableau est illisible sans alignement.
        if (t >= 0) ajouter(GenreHabit.CHASSE_FIXE, debuts[t], fins[t])

        val premiere = premier(finsMarques, debut + 1)
        var fin1Case = -1 // fin de la case de la ligne, espace comprise
        var k = premiere
        while (k < debutsMarques.size && debutsMarques[k] < fin) {
            if (genresMarques[k] == MARQUE_CASE) {
                fin1Case = finsMarques[k]
                if (fin1Case < fin && texte[fin1Case] == ' ') fin1Case++
                break
            }
            k++
        }

        fun surLaMarque(d: Int, f: Int) = curseurA in d..f || curseurB in d..f
        var barres = 0
        var niveau = -1
        var liste = 0
        // Jusqu'où la ligne n'est faite que de blancs et de balises cachées.
        var efface = debut
        k = premiere
        while (k < debutsMarques.size && debutsMarques[k] < fin) {
            val d = debutsMarques[k]
            val f = finsMarques[k]
            val i = elements[k]
            val genre = genresMarques[k]
            val enListe = listes[k] > 0
            if (f <= d) {
                k++
                continue
            }
            while (efface < d && texte[efface].isWhitespace()) efface++
            if (enListe && niveau < 0) niveau = listes[k] and 15
            when (genre) {
                MARQUE_RETRAIT -> {
                    if (enListe && liste == 0) liste = 2
                    // Le retrait dessiné remplace les blancs. La fin exclue :
                    // au début du texte, le curseur ne les montre pas.
                    if ((enListe || codeIndente) && !surLaMarque(d, f - 1)) ajouter(GenreHabit.CACHEE, d, f)
                }

                MARQUE_CITATION -> if (surLaMarque(d, f)) {
                    ajouter(GenreHabit.BALISE, d, f)
                } else {
                    barres++
                    ajouter(if (simple) GenreHabit.BALISE else GenreHabit.CACHEE, d, f)
                    if (efface == d) efface = f
                }

                MARQUE_LISTE -> {
                    liste = 1
                    val tache = fin1Case >= 0 && listes[k] shr 4 == TACHE
                    when {
                        simple || !enListe || surLaMarque(d, if (tache) fin1Case else f) ->
                            ajouter(GenreHabit.BALISE, d, f)
                        tache -> ajouter(GenreHabit.CACHEE, d, f)
                        listes[k] shr 4 == NUMERO ->
                            ajouter(GenreHabit.NUMERO, d, f, texte.subSequence(d, minOf(f, fin)).toString().hashCode())
                        else -> ajouter(GenreHabit.PUCE, d, f, listes[k] and 15)
                    }
                }

                MARQUE_CASE -> {
                    val debutTache = if (k > premiere && genresMarques[k - 1] == MARQUE_LISTE) debutsMarques[k - 1] else d
                    if (simple || surLaMarque(debutTache, fin1Case)) {
                        ajouter(GenreHabit.BALISE, d, f)
                    } else {
                        ajouter(GenreHabit.CASE, d, fin1Case)
                    }
                    if (f - d == 3 && f <= texte.length && !texte[d + 1].isWhitespace()) {
                        ajouter(GenreHabit.TACHE_FAITE, fin1Case, fin)
                    }
                }

                else -> {
                    // Un tableau en source s'y montre tout entier : ses colonnes
                    // sont souvent alignées à la main, balises comprises.
                    val visible = simple || (t >= 0 && d >= debuts[t]) || when {
                        genre == MARQUE_ECHAPPE || genre == MARQUE_ENTITE -> surLaMarque(d, f)
                        // Balise d'un élément qu'on ne met pas en forme.
                        i < 0 -> true
                        genre == MARQUE_FILET -> touche(texte, i, curseurA) || touche(texte, i, curseurB)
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
                        genre == MARQUE_FILET -> ajouter(GenreHabit.FILET, d, f)
                        // La ligne entière disparaît, retraits et « > » compris.
                        (genre == MARQUE_SOULIGNE || genre == MARQUE_CLOTURE) && efface == d ->
                            return listOf(Habit(GenreHabit.LIGNE_CACHEE, 0, debut, fin))
                        else -> ajouter(GenreHabit.CACHEE, d, f)
                    }
                }
            }
            k++
        }
        if (barres > 0 || liste > 0) {
            ajouter(GenreHabit.MARGE, debut, fin, Marge(barres, maxOf(niveau, 0), liste).info)
        }
        return habits
    }

    // --- Tableaux -----------------------------------------------------------

    /** Le tableau dont la ligne `[debut, fin]` fait partie, ou -1. */
    private fun tableauDe(debut: Int, fin: Int): Int =
        tableaux.firstOrNull { debuts[it] <= fin && fins[it] >= debut } ?: -1

    private fun enGrille(texte: CharSequence, t: Int, curseurA: Int, curseurB: Int) =
        t != tenu && infos[t] in 1..colonnesMax && !touche(texte, t, curseurA) && !touche(texte, t, curseurB)

    /** Lignes du tableau que touche [curseur], ou `null`. */
    fun tableauDuCurseur(texte: CharSequence, curseur: Int): IntRange? =
        tableaux.firstOrNull { it == tenu || touche(texte, it, curseur) }
            ?.let { debutLigne(texte, debuts[it])..finLigne(texte, fins[it]) }

    /**
     * Garde en source un des tableaux [ouverts] tant que [curseur] est sur la
     * ligne juste dessous : on y tape sans doute sa rangée suivante, et il
     * clignoterait à chaque Entrée.
     */
    fun garderOuvert(texte: CharSequence, curseur: Int, ouverts: List<IntRange>) {
        tenu = -1
        if (curseur < 0 || ouverts.isEmpty()) return
        val avant = debutLigne(texte, curseur) - 1
        if (avant < 0) return
        val t = tableauDe(debutLigne(texte, avant), avant)
        if (t >= 0 && ouverts.any { it.first == debutLigne(texte, debuts[t]) }) tenu = t
    }

    /** « |---|---| », la deuxième ligne du tableau. */
    private fun estSeparation(texte: CharSequence, t: Int, debut: Int, fin: Int): Boolean {
        if (fin <= debut || finLigne(texte, debuts[t]) + 1 != debut) return false
        var i = fin
        while (i > debut && texte[i - 1] in "|:- \t") i--
        // Devant, seulement les « > » d'une citation.
        while (i > debut && texte[i - 1] in "> \t") i--
        return i == debut
    }

    /** Les habits d'une ligne de tableau dessinée, et sa rangée ; `null` si elle doit rester en source. */
    private fun dessinee(texte: CharSequence, t: Int, debut: Int, fin: Int): Pair<List<Habit>, Rangee>? {
        val tous = ligne(texte, debut, fin, -1, -1, simple = false, t = -1)
        var premiere = fin
        var k = premier(finsMarques, debut + 1)
        while (k < debutsMarques.size && debutsMarques[k] < fin) {
            if (genresMarques[k] == MARQUE_TABLEAU) {
                premiere = minOf(premiere, debutsMarques[k])
                // Des cellules en trop, que l'analyse écarte : ne rien cacher.
                for (i in debutsMarques[k] until minOf(finsMarques[k], fin)) {
                    if (texte[i] != '|' && !texte[i].isWhitespace()) return null
                }
            }
            k++
        }
        parcourirElements(debut, fin) { i ->
            if (genres[i] == CELLULE) premiere = minOf(premiere, maxOf(debuts[i], debut))
        }
        if (premiere >= fin) return null
        // Retraits et « > » se montrent comme ailleurs ; la rangée prend la suite.
        val devant = tous.filter { it.genre == GenreHabit.MARGE || it.fin <= premiere }
        val origine = devant.maxOfOrNull { if (it.genre == GenreHabit.MARGE) debut else it.fin } ?: debut
        // Autre chose que des blancs entre les deux : la carte a vieilli.
        for (i in origine until premiere) if (!texte[i].isWhitespace()) return null
        val entete = debuts[t] <= fin && debuts[t] >= debut
        val rangee = Rangee(
            grille = grilles.getOrPut(t) { grille(texte, t) },
            cellules = cellules(texte, debut, fin, origine, infos[t], entete, tous),
            entete = entete,
            marge = devant.firstOrNull { it.genre == GenreHabit.MARGE }?.let { Marge.de(it.info) },
        )
        return devant + Habit(GenreHabit.RANGEE, rangee.hashCode(), origine, fin) to rangee
    }

    /** Les cellules de la ligne `[debut, fin)`, qui portent chacune leur part de [habits]. */
    private fun cellules(
        texte: CharSequence,
        debut: Int,
        fin: Int,
        origine: Int,
        colonnes: Int,
        entete: Boolean,
        habits: List<Habit>,
    ): List<Cellule> {
        val cellules = ArrayList<Cellule>()
        parcourirElements(debut, fin) { i ->
            val d = debuts[i]
            val f = fins[i]
            val colonne = infos[i] shr 2
            if (genres[i] != CELLULE || d < origine || f > fin || f <= d || colonne >= colonnes) return@parcourirElements
            cellules += Cellule(
                texte = texte.subSequence(d, f).toString(),
                habits = habits
                    .filter { it.debut >= d && it.fin <= f && it.genre != GenreHabit.MARGE }
                    .map { it.copy(debut = it.debut - d, fin = it.fin - d) },
                colonne = colonne,
                alignement = infos[i] and 3,
                entete = entete,
                decalage = d - origine,
            )
        }
        return cellules
    }

    /** Choisit les cellules qui fixeront la largeur des colonnes du tableau [t]. */
    private fun grille(texte: CharSequence, t: Int): Grille {
        val colonnes = infos[t]
        val finEntete = finLigne(texte, debuts[t])
        // Par colonne : l'en-tête, le plus long texte, le plus long mot.
        val choisies = Array(3) { IntArray(colonnes) { -1 } }
        val longueurs = Array(3) { IntArray(colonnes) }
        var k = premier(finsMarques, debuts[t] + 1)
        var vues = 0
        var i = t + 1
        while (i < debuts.size && debuts[i] < fins[t] && vues < CELLULES_LUES) {
            val colonne = infos[i] shr 2
            if (genres[i] == CELLULE && colonne < colonnes && fins[i] <= texte.length) {
                vues++
                var cachees = 0
                while (k < debutsMarques.size && debutsMarques[k] < fins[i]) {
                    if (debutsMarques[k] >= debuts[i] && elements[k] >= 0) cachees += finsMarques[k] - debutsMarques[k]
                    k++
                }
                fun proposer(critere: Int, longueur: Int) {
                    if (longueur <= longueurs[critere][colonne]) return
                    longueurs[critere][colonne] = longueur
                    choisies[critere][colonne] = i
                }
                if (debuts[i] <= finEntete) proposer(0, 1)
                proposer(1, fins[i] - debuts[i] - cachees)
                // Avec des balises, le mot de la source n'est pas celui qu'on lit.
                if (cachees == 0) {
                    var mot = 0
                    var long = 0
                    for (p in debuts[i] until fins[i]) {
                        mot = if (texte[p].isWhitespace()) 0 else mot + 1
                        long = maxOf(long, mot)
                    }
                    proposer(2, long)
                }
            }
            i++
        }
        val temoins = choisies.flatMap { it.asList() }.filter { it >= 0 }.distinct().sorted().mapNotNull { c ->
            val a = debutLigne(texte, debuts[c])
            val b = finLigne(texte, debuts[c])
            cellules(texte, a, b, a, colonnes, b == finEntete, ligne(texte, a, b, -1, -1, simple = false, t = -1))
                .firstOrNull { it.decalage == debuts[c] - a }
                // Sa place ne compte pas ici : elle ferait croire à un changement.
                ?.copy(decalage = 0)
        }
        return Grille(colonnes, temoins)
    }

    /**
     * Les lignes entières que [curseur] peut changer : la sienne et celles des
     * éléments qu'il touche, sauf les tableaux ([tableauDuCurseur]). D'un bloc de code, ses clôtures seulement : il
     * peut faire des milliers de lignes.
     */
    fun plagesDuCurseur(texte: CharSequence, curseur: Int): List<IntRange> {
        var debut = debutLigne(texte, curseur)
        var fin = finLigne(texte, curseur)
        val plages = ArrayList<IntRange>()
        parcourirElements(debut, fin) { i ->
            if (genres[i] == TABLEAU || genres[i] == CELLULE || !touche(texte, i, curseur)) return@parcourirElements
            val debutElement = debutLigne(texte, debuts[i])
            val finElement = finLigne(texte, fins[i])
            if (genres[i] == BLOC_CODE) {
                plages += debutElement..finLigne(texte, debuts[i])
                plages += debutLigne(texte, fins[i])..finElement
            } else {
                debut = minOf(debut, debutElement)
                fin = maxOf(fin, finElement)
            }
        }
        plages += debut..fin
        return plages
    }

    /** Un bloc est touché dès que le curseur est sur ses lignes ; le reste, bords compris. */
    private fun touche(texte: CharSequence, i: Int, curseur: Int): Boolean = when {
        curseur < 0 -> false
        genres[i] <= DERNIER_BLOC -> curseur in debutLigne(texte, debuts[i])..finLigne(texte, fins[i])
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

        for (t in tableaux) {
            if (debuts[t] <= finAvant && fins[t] >= depart) grilles.remove(t)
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
        val AUCUNE = IntArray(0).let { CarteVisuelle(it, it, it, it, it, it, it, it, it, it, it) }

        /** Format de `Carte.Binaire`, comme [Balises]. */
        private const val VERSION = 1
        private const val ENTIERS_EN_TETE = 3
        private const val ENTIERS_PAR_ELEMENT = 6
        private const val ENTIERS_PAR_MARQUE = 4

        // Genres d'éléments retenus (`GenreElement`, côté Go).
        private const val TITRE = 2
        private const val PUCE = 3
        private const val NUMERO = 4
        private const val TACHE = 5
        private const val BLOC_CODE = 7
        private const val TABLEAU = 8
        private const val CELLULE = 9
        private const val FILET = 10
        private const val DERNIER_BLOC = 11
        private const val GRAS = 12
        private const val ITALIQUE = 13
        private const val BARRE = 14
        private const val CODE = 15
        private const val LIEN = 16
        private const val IMAGE = 17
        private const val AUTOLIEN = 18
        private val RETENUS =
            setOf(TITRE, BLOC_CODE, TABLEAU, CELLULE, FILET, GRAS, ITALIQUE, BARRE, CODE, LIEN, IMAGE, AUTOLIEN)

        /** Cellules lues pour choisir la largeur des colonnes. */
        private const val CELLULES_LUES = 1_000

        // Balises traitées à part (`GenreMarque`, côté Go).
        private const val MARQUE_RETRAIT = 2
        private const val MARQUE_CITATION = 3
        private const val MARQUE_LISTE = 4
        private const val MARQUE_CASE = 5
        private const val MARQUE_SOULIGNE = 7
        private const val MARQUE_CLOTURE = 8
        private const val MARQUE_FILET = 9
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
            val listes = IntArray(nbMarques)
            for (k in 0 until nbMarques) {
                val element = marques[3][k]
                if (element !in 0 until nbElements) {
                    marques[3][k] = -1
                    continue
                }
                val p = ENTIERS_EN_TETE + ENTIERS_PAR_ELEMENT * element
                if (entiers[p] in PUCE..TACHE) listes[k] = entiers[p] * 16 + entiers[p + 1].coerceIn(0, 15)
                // Barres de tableau et texte brut des cellules : rien à cacher.
                marques[3][k] = if (entiers[p] == TABLEAU || entiers[p] == CELLULE) -1 else rangs[element]
            }
            return CarteVisuelle(
                champs[0], champs[1], champs[2], champs[3], champs[4], champs[5],
                marques[0], marques[1], marques[2], marques[3], listes,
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

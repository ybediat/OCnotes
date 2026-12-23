package eu.ocnotes.ui.editor

import android.text.Editable
import android.text.Layout
import android.text.Spanned
import android.widget.EditText

/**
 * Ce qui met en valeur le Markdown dans le champ : la coloration seule
 * ([ColorationFenetre]) ou l'édition visuelle ([HabillageVisuel]).
 *
 * Ni l'une ni l'autre ne touche au texte, qui reste le Markdown exact.
 */
internal interface Habillage {
    /** Recale la fenêtre sur l'écran. [force] : même si elle le couvre déjà. */
    fun suivre(force: Boolean = false)

    /** Nouvelle carte, pour le texte exact du champ. */
    fun recevoir(balises: Balises, visuelle: CarteVisuelle)

    /** À appeler pour chaque modification : ce qui est connu suit le texte. */
    fun apresModification(editable: Editable, depart: Int, avant: Int, apres: Int)

    /** Le curseur ou la sélection a bougé. */
    fun curseurDeplace() = Unit

    /** Du texte vient d'être ajouté à la fin, que les balises connaissaient déjà. */
    fun suiteAjoutee()

    fun changerTheme(theme: ThemeVisuel)
}

/** Temps accordé à l'habillage d'avance dans une image, sur les 16 ms qu'elle dure. */
private const val BUDGET_NS = 2_500_000L

/** Repos après un défilement avant de retirer les styles lointains. */
private const val DELAI_NETTOYAGE_MS = 500L

/** Écrans habillés gardés de chaque côté au nettoyage. */
private const val ECRANS_GARDES = 3

/**
 * Longueur de ligne au-delà de laquelle les balises restent en couleur : la
 * mise en page se refait par paragraphe entier, 45 ms à 200 000 caractères.
 */
private const val LIGNE_GEANTE = 5_000

/** Au-delà, un ajout fait repartir l'habillage de l'écran (voir [ColorationFenetre]). */
private const val LIMITE_HABILLAGE_LOCAL = 2_048

/**
 * Édition visuelle : cache les balises et montre la mise en forme, sur ce qui
 * se voit et un écran d'avance.
 *
 * - **Ligne source par ligne source.** Habiller un écran d'un bloc sautait une
 *   image sur vingt au défilement (Redmi Note 12) ; l'écran d'abord, puis
 *   l'avance dans un budget par image, n'en saute pas plus que la coloration.
 * - **Ancrage.** Habiller change la hauteur des lignes : ce qu'on lit, ou la
 *   ligne du curseur, reste où il était à l'écran ([ancrer]).
 * - **Par différence.** Une ligne déjà bien habillée ne coûte aucun recalcul.
 */
internal class HabillageVisuel(
    private val vue: EditText,
    private var theme: ThemeVisuel,
) : Habillage {
    private var balises = Balises.AUCUNE
    private var carte = CarteVisuelle.AUCUNE

    /** Prend le relais si la mise en page échappe au filtre de [TexteVisuel]. */
    private var repli: ColorationFenetre? = null

    /** Lignes habillées : du début de la première à la fin de la dernière. */
    private var debut = 0
    private var fin = 0

    /** Faux tant que rien n'est habillé ; une note vide l'est, avec `[0, 0]`. */
    private var calculee = false

    /** Positions dont les balises sont visibles, -1 sans curseur. */
    private var curseurA = -1
    private var curseurB = -1

    /** Lignes où des balises sont peut-être visibles, à revoir quand le curseur part. */
    private var decouvertes: List<IntRange> = emptyList()

    /** Lignes des tableaux laissés en source par le curseur. */
    private var tableauxOuverts: List<IntRange> = emptyList()

    /** Largeur de mise en page pour laquelle les tableaux sont dessinés. */
    private var largeur = 0

    /** Le texte a changé depuis le dernier passage du curseur. */
    private var modifie = false

    /** Vrai pendant nos propres défilements, pour ne pas y réagir. */
    private var enCours = false

    /**
     * Longueur du texte que la carte et la fenêtre connaissent. `TextView`
     * défile vers le curseur *avant* d'annoncer une modification : habiller à
     * ce moment-là poserait les styles à côté.
     */
    private var longueurConnue = vue.length()

    private var suiteDemandee = false
    private var curseurDemande = false

    private val suite = Runnable {
        suiteDemandee = false
        suivre()
    }
    private val passageCurseur = Runnable {
        curseurDemande = false
        revoirCurseur()
    }
    private val nettoyage = Runnable { nettoyer() }

    init {
        // Sans le focus, pas de curseur à l'écran : toutes les balises se cachent.
        vue.setOnFocusChangeListener { _, _ ->
            modifie = true
            curseurDeplace()
        }
    }

    override fun suivre(force: Boolean) {
        repli?.let { return it.suivre(force) }
        if (enCours) return
        val texte = texte() ?: return
        val layout = vue.layout ?: return
        if (!texte.filtreActif) {
            repli = ColorationFenetre(vue, theme.balise).also {
                it.recevoir(balises, carte)
                it.suivre(force = true)
            }
            return
        }
        if (texte.length != longueurConnue) return demanderSuite()
        if (layout.width != largeur) {
            largeur = layout.width
            carte.colonnesMax = theme.colonnesMax(largeur)
            // Les tableaux sont dessinés pour une largeur : on repart de zéro.
            calculee = false
        }

        val (vuDebut, vuFin) = ecran(layout, texte)
        // Premier passage ou saut lointain : on repart de ce qui se voit.
        if (!calculee || vuFin < debut || vuDebut > fin + 1) {
            lireCurseur(texte)
            ancrer(layout) {
                deshabiller(texte, 0, texte.length)
                debut = debutLigne(texte, vuDebut)
                fin = finLigne(texte, vuFin)
                calculee = true
                habiller(texte, debut, fin)
                decouvertes = plagesDuCurseur(texte)
                tableauxOuverts = tableauxDuCurseur(texte)
            }
        }
        if (avancer(layout, texte)) demanderSuite()
        vue.removeCallbacks(nettoyage)
        vue.postDelayed(nettoyage, DELAI_NETTOYAGE_MS)
    }

    private fun demanderSuite() {
        if (suiteDemandee) return
        suiteDemandee = true
        vue.postOnAnimation(suite)
    }

    override fun recevoir(balises: Balises, visuelle: CarteVisuelle) {
        repli?.let { return it.recevoir(balises, visuelle) }
        this.balises = balises
        carte = visuelle.copie()
        carte.colonnesMax = theme.colonnesMax(largeur)
        val texte = texte() ?: return
        if (!calculee) return suivre(force = true)
        val layout = vue.layout ?: return
        recalerFenetre(texte)
        lireCurseur(texte)
        ancrer(layout, surCurseur = true) { habiller(texte, debut, fin) }
        decouvertes = plagesDuCurseur(texte)
        tableauxOuverts = tableauxDuCurseur(texte)
        suivre()
    }

    override fun apresModification(editable: Editable, depart: Int, avant: Int, apres: Int) {
        repli?.let { return it.apresModification(editable, depart, avant, apres) }
        longueurConnue = editable.length
        var saut = -1
        for (i in depart until depart + apres) {
            if (editable[i] == '\n') {
                saut = i
                break
            }
        }
        carte.decaler(depart, avant, apres, saut)
        modifie = true
        if (!calculee) return
        if (apres > LIMITE_HABILLAGE_LOCAL) {
            calculee = false
            decouvertes = emptyList()
            tableauxOuverts = emptyList()
            vue.post { suivre(force = true) }
            return
        }
        val longueurAvant = editable.length - apres + avant
        decalerFenetre(debut, fin, depart, avant, apres, longueurAvant)?.let {
            debut = it.first.coerceIn(0, editable.length)
            fin = it.second.coerceIn(debut, editable.length)
        }
        val delta = apres - avant
        fun suivre(plage: IntRange): IntRange {
            fun borne(p: Int, dansLeTrou: Int) = when {
                p >= depart + avant && p > depart -> p + delta
                p <= depart -> p
                else -> dansLeTrou
            }
            val d = borne(plage.first, depart).coerceIn(0, editable.length)
            return d..borne(plage.last, depart + apres).coerceIn(d, editable.length)
        }
        decouvertes = decouvertes.map(::suivre)
        tableauxOuverts = tableauxOuverts.map(::suivre)
        curseurDeplace()
    }

    override fun suiteAjoutee() {
        repli?.let { return it.suiteAjoutee() }
        longueurConnue = vue.length()
        val texte = texte() ?: return
        // La dernière ligne a gagné un saut de ligne, qui porte le fond d'une
        // ligne de code vide.
        if (calculee) habiller(texte, debutLigne(texte, fin), fin)
        suivre()
    }

    /**
     * Traité juste avant le prochain dessin, et non tout de suite : ce rappel
     * arrive au milieu d'une modification du texte ou de la sélection.
     */
    override fun curseurDeplace() {
        if (repli != null || curseurDemande) return
        curseurDemande = true
        vue.postOnAnimation(passageCurseur)
    }

    override fun changerTheme(theme: ThemeVisuel) {
        if (theme == this.theme) return
        this.theme = theme
        repli?.let { return it.changerTheme(theme) }
        val texte = texte() ?: return
        val layout = vue.layout ?: return
        if (!calculee) return
        ancrer(layout) {
            deshabiller(texte, debut, fin)
            habiller(texte, debut, fin)
        }
    }

    private fun texte(): TexteVisuel? {
        val texte = vue.text
        // Le champ n'a pas été préparé pour l'édition visuelle.
        if (texte != null && texte !is TexteVisuel && repli == null && vue.layout != null) {
            repli = ColorationFenetre(vue, theme.balise).also { it.recevoir(balises, carte) }
        }
        return texte as? TexteVisuel
    }

    /** Offsets du premier et du dernier caractère de l'écran. */
    private fun ecran(layout: Layout, texte: CharSequence, marge: Int = 0): Pair<Int, Int> {
        val haut = vue.scrollY
        val premiere = layout.getLineForVertical(haut)
        val derniere = layout.getLineForVertical(haut + vue.height)
        val lignes = (derniere - premiere + 1) * marge
        return layout.getLineStart((premiere - lignes).coerceAtLeast(0)) to
            layout.getLineEnd((derniere + lignes).coerceAtMost(layout.lineCount - 1)).coerceAtMost(texte.length)
    }

    /**
     * Étend la fenêtre ligne par ligne : l'écran sans attendre, puis un écran
     * de chaque côté dans le budget. Vrai s'il reste de l'avance à prendre.
     */
    private fun avancer(layout: Layout, texte: TexteVisuel): Boolean {
        val t0 = System.nanoTime()
        while (true) {
            val (vuDebut, vuFin) = ecran(layout, texte)
            val (a, b) = ecran(layout, texte, marge = 1)
            val urgent = debut > vuDebut || fin < finLigne(texte, (vuFin - 1).coerceAtLeast(vuDebut))
            val dessous = fin < b - 1 && fin < texte.length
            val dessus = debut > a
            if (!dessous && !dessus) return false
            if (!urgent && System.nanoTime() - t0 > BUDGET_NS) return true
            if (dessous && (fin < vuFin - 1 || debut <= vuDebut)) {
                val x = fin + 1
                fin = finLigne(texte, x)
                habiller(texte, x, fin)
            } else {
                val y = debut - 1
                debut = debutLigne(texte, y)
                ancrer(layout) { habiller(texte, debut, y) }
            }
        }
    }

    /** Au repos, retire les styles lointains : chacun alourdit le dessin et la frappe. */
    private fun nettoyer() {
        val texte = texte() ?: return
        val layout = vue.layout ?: return
        if (!calculee || repli != null) return
        val t0 = System.nanoTime()
        val (a, b) = ecran(layout, texte, marge = ECRANS_GARDES)
        while (System.nanoTime() - t0 < BUDGET_NS) {
            val premiereFin = finLigne(texte, debut)
            val derniereDebut = debutLigne(texte, fin)
            when {
                premiereFin < a && premiereFin < fin -> {
                    ancrer(layout) { deshabiller(texte, debut, premiereFin) }
                    debut = premiereFin + 1
                }
                derniereDebut > b && derniereDebut > debut -> {
                    deshabiller(texte, derniereDebut, fin)
                    fin = derniereDebut - 1
                }
                else -> return
            }
        }
        vue.postOnAnimation(nettoyage)
    }

    /** Montre les balises sous le curseur, recache celles qu'il a quittées. */
    private fun revoirCurseur() {
        val texte = texte() ?: return
        val layout = vue.layout ?: return
        if (!calculee || repli != null) return
        // Pendant une sélection, rien ne bouge : cacher ou montrer des balises
        // ferait glisser le texte sous le doigt qui tire la poignée.
        // Sauf dans un tableau dessiné : la sélection ne s'y verrait pas.
        if (vue.selectionStart != vue.selectionEnd && !modifie &&
            !dansUneRangee(texte, vue.selectionStart) && !dansUneRangee(texte, vue.selectionEnd)
        ) {
            return
        }
        val avantA = curseurA
        val avantB = curseurB
        val ouverts = lireCurseur(texte)
        if (!modifie && avantA == curseurA && avantB == curseurB) return
        modifie = false
        recalerFenetre(texte)
        val nouvelles = plagesDuCurseur(texte)
        val nouveaux = tableauxDuCurseur(texte)
        // Un tableau ouvert qui le reste ne change que sur la ligne du curseur.
        val bascules = (ouverts - nouveaux.toSet()) + (nouveaux - ouverts.toSet())
        ancrer(layout, surCurseur = true) {
            for (plage in decouvertes + nouvelles + bascules) {
                val a = maxOf(debutLigne(texte, plage.first), debut)
                val b = minOf(finLigne(texte, plage.last), fin)
                if (a <= b) habiller(texte, a, b)
            }
        }
        decouvertes = nouvelles
        tableauxOuverts = nouveaux
        suivre()
    }

    /** Rend les tableaux ouverts jusque-là, en lignes entières. */
    private fun lireCurseur(texte: CharSequence): List<IntRange> {
        val visible = vue.isFocused
        curseurA = if (visible) vue.selectionStart else -1
        curseurB = if (visible) vue.selectionEnd else -1
        val ouverts = tableauxOuverts.map { debutLigne(texte, it.first)..finLigne(texte, it.last) }
        carte.garderOuvert(texte, curseurB, ouverts)
        return ouverts
    }

    private fun tableauxDuCurseur(texte: CharSequence): List<IntRange> =
        listOf(curseurA, curseurB).mapNotNull { carte.tableauDuCurseur(texte, it) }.distinct()

    private fun dansUneRangee(texte: TexteVisuel, position: Int): Boolean =
        texte.getSpans(position, position, StyleRangee::class.java)
            .any { position > texte.getSpanStart(it) && position < texte.getSpanEnd(it) }

    private fun plagesDuCurseur(texte: CharSequence): List<IntRange> =
        listOf(curseurA, curseurB).distinct().filter { it >= 0 }.flatMap { carte.plagesDuCurseur(texte, it) }

    /** Une modification au bord a pu couper une ligne : la fenêtre en reprend d'entières. */
    private fun recalerFenetre(texte: CharSequence) {
        debut = debutLigne(texte, debut)
        fin = finLigne(texte, fin)
    }

    /**
     * Exécute [action] sans que le texte lu bouge à l'écran : la première ligne
     * visible y reste, ou celle du curseur si [surCurseur] et qu'on la voit.
     */
    private inline fun ancrer(layout: Layout, surCurseur: Boolean = false, action: () -> Unit) {
        val haut = vue.scrollY
        var ligne = layout.getLineForVertical(haut)
        if (surCurseur && curseurA >= 0) {
            val duCurseur = layout.getLineForOffset(curseurA)
            if (duCurseur in ligne..layout.getLineForVertical(haut + vue.height)) ligne = duCurseur
        }
        val ancre = layout.getLineStart(ligne)
        val ecart = haut - layout.getLineTop(ligne)
        action()
        val maximum = (layout.height + vue.compoundPaddingTop + vue.compoundPaddingBottom - vue.height)
            .coerceAtLeast(0)
        val voulu = layout.getLineTop(layout.getLineForOffset(ancre)) + ecart
        // Rien à corriger : on ne touche pas à un défilement déjà hors bornes.
        if (voulu == haut) return
        enCours = true
        try {
            vue.scrollTo(vue.scrollX, voulu.coerceIn(0, maximum))
        } finally {
            enCours = false
        }
    }

    /** Habille les lignes entières de `[a, b]`, puis recalcule une fois celles qui ont changé. */
    private fun habiller(texte: TexteVisuel, a: Int, b: Int) {
        var premier = Int.MAX_VALUE
        var dernier = -1
        // Un saut de ligne tapé dans une mise en forme laisse son style à
        // cheval sur plusieurs lignes : l'en retirer les change toutes.
        for (style in texte.getSpans(a, b, StyleVisuel::class.java)) {
            val d = texte.getSpanStart(style)
            val f = texte.getSpanEnd(style)
            // Le fond d'une ligne de code vide couvre son saut de ligne.
            val tolere = if (style.genre == GenreHabit.FOND_CODE) 1 else 0
            if (finLigne(texte, d) + tolere >= f) continue
            premier = minOf(premier, debutLigne(texte, d))
            dernier = maxOf(dernier, finLigne(texte, f))
        }
        var x = minOf(a, premier)
        val bout = maxOf(b, dernier)
        while (x <= bout) {
            val y = finLigne(texte, x)
            if (habillerLigne(texte, x, y)) {
                premier = minOf(premier, x)
                dernier = maxOf(dernier, y)
            }
            x = y + 1
        }
        if (dernier >= 0) texte.remettreEnPage(premier, dernier)
    }

    /** Vrai si la mise en page de la ligne `[x, y)` a changé. */
    private fun habillerLigne(texte: TexteVisuel, x: Int, y: Int): Boolean {
        val voulus = carte.habits(texte, x, y, curseurA, curseurB, simple = y - x > LIGNE_GEANTE)
        val enPlace = HashMap<Habit, StyleVisuel>()
        for (style in stylesDe(texte, x, y)) {
            val place = Habit(style.genre, style.info, texte.getSpanStart(style), texte.getSpanEnd(style))
            enPlace.put(place, style)?.let(texte::removeSpan)
        }
        var change = false
        for (voulu in voulus) {
            val habit = voulu.lisible(texte)
            if (enPlace.remove(habit) != null) continue
            val style = if (habit.genre == GenreHabit.RANGEE) {
                val rangee = carte.rangee(texte, x, y) ?: continue
                StyleRangee(habit.info, rangee, theme, largeur, vue.lineSpacingMultiplier)
            } else {
                styleDe(habit, texte, theme)
            }
            texte.setSpan(style, habit.debut, habit.fin, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            change = change || habit.genre.metrique
        }
        for ((habit, style) in enPlace) {
            texte.removeSpan(style)
            change = change || habit.genre.metrique
        }
        return change
    }

    /**
     * Nos styles des lignes entières `[a, b]`, saut de ligne final compris : le
     * fond d'une ligne de code vide ne tient que sur lui. Celui de la ligne
     * d'avant finit en `a` sans en être.
     */
    private fun stylesDe(texte: TexteVisuel, a: Int, b: Int): List<StyleVisuel> =
        texte.getSpans(a, minOf(b + 1, texte.length), StyleVisuel::class.java)
            .filterNot { texte.getSpanEnd(it) == a && texte.getSpanStart(it) < a }

    /** Retire tous nos styles de `[a, b]`. */
    private fun deshabiller(texte: TexteVisuel, a: Int, b: Int) {
        var change = false
        var premier = b
        var dernier = a
        for (style in stylesDe(texte, a, b)) {
            if (style.genre.metrique) {
                change = true
                premier = minOf(premier, texte.getSpanStart(style))
                dernier = maxOf(dernier, texte.getSpanEnd(style))
            }
            texte.removeSpan(style)
        }
        if (change) texte.remettreEnPage(premier, dernier)
    }
}

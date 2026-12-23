package eu.ocnotes.ui.editor

import android.text.Editable
import android.text.Layout
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.EditText

/**
 * Span posé par [colorerCode] et par lui seul : c'est ce qui permet de le
 * retirer sans toucher aux spans que le système ou le clavier posent sur le
 * même `Editable` (correcteur, composition).
 */
internal class SpanCode(couleur: Int) : ForegroundColorSpan(couleur)

/**
 * Colore les balises de la fenêtre `[debut, fin)`, étendue aux lignes entières.
 * Ne touche pas au texte : ni sélection, ni défilement, ni pile d'annulation.
 *
 * Seule la différence est écrite : après une frappe, presque toutes les balises
 * de l'écran sont déjà colorées, au bon endroit. Renvoie le nombre de spans
 * posés.
 */
internal fun colorerCode(editable: Editable, debut: Int, fin: Int, couleur: Int, balises: Balises): Int {
    var bas = debut.coerceIn(0, editable.length)
    var haut = fin.coerceIn(bas, editable.length)
    while (bas > 0 && editable[bas - 1] != '\n') bas--
    while (haut < editable.length && editable[haut] != '\n') haut++

    // Aucune plage ne franchit un saut de ligne : la fenêtre, étendue aux lignes
    // entières, contient donc tout span qu'elle touche.
    val enPlace = HashMap<Long, SpanCode>()
    for (span in editable.getSpans(bas, haut, SpanCode::class.java)) {
        val place = cle(editable.getSpanStart(span), editable.getSpanEnd(span))
        val doublon = enPlace.put(place, span)
        if (doublon != null) editable.removeSpan(doublon)
    }
    var poses = 0
    balises.entre(bas, haut) { d, f ->
        val span = enPlace.remove(cle(d, f))
        if (f <= editable.length && span?.foregroundColor != couleur) {
            if (span != null) editable.removeSpan(span)
            editable.setSpan(SpanCode(couleur), d, f, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            poses++
        }
    }
    for (perime in enPlace.values) editable.removeSpan(perime)
    return poses
}

private fun cle(debut: Int, fin: Int): Long = (debut.toLong() shl 32) or fin.toLong()

/**
 * Nouvelle fenêtre colorée `[debut, fin)` après une modification du texte
 * (`avant` caractères remplacés par `apres` à partir de `depart`), ou `null`
 * si la modification tombe après la fenêtre et n'a rien à colorer.
 *
 * Une frappe au bout d'une fenêtre qui touche la fin du texte l'agrandit :
 * c'est le cas le plus courant — on écrit en fin de note — et, sans cela,
 * rien de ce qu'on tape là n'était coloré avant le prochain défilement. Il
 * couvre aussi la note vide, dont la fenêtre vaut `[0, 0)`.
 *
 * Fonction pure, pour être testée sans Android.
 */
internal fun decalerFenetre(
    debut: Int,
    fin: Int,
    depart: Int,
    avant: Int,
    apres: Int,
    longueurAvant: Int,
): Pair<Int, Int>? {
    val delta = apres - avant
    return when {
        // Au bout de la fenêtre, et la fenêtre va jusqu'à la fin du texte.
        depart >= fin && fin >= longueurAvant -> debut to fin + delta
        // Entièrement avant la fenêtre : elle glisse d'autant.
        depart + avant <= debut -> debut + delta to fin + delta
        // Après la fenêtre, hors de l'écran : rien à faire.
        depart >= fin -> null
        // Dans la fenêtre : elle grandit ou rétrécit d'autant.
        else -> debut to fin + delta
    }
}

/**
 * Au-delà de ce nombre de caractères insérés d'un coup, la fenêtre n'est pas
 * agrandie d'autant : elle est recalculée sur l'écran, qui en montre environ
 * deux mille.
 */
private const val LIMITE_RECOLORATION_LOCALE = 2048

/**
 * Garde la coloration sur ce qui se voit, et seulement cela.
 *
 * Les balises viennent de l'analyse de la note ([recevoir]), refaite en tâche
 * de fond après chaque frappe. D'ici là, les spans et les balises connues
 * suivent le texte ; une balise tout juste tapée se colore à la carte suivante.
 *
 * **Colorer toute la note ne tient pas** (mesuré le 4 octobre 2026, 295 ko,
 * Redmi Note 12) : `setSpan` est quadratique — 124 ms pour 2 700 spans, 5,7 s
 * pour 19 000 —, et chaque span de plus alourdit le dessin, puisque le champ
 * ré-enregistre le document entier à chaque image. Quelques centaines de spans
 * sur la fenêtre visible coûtent des fractions de milliseconde.
 *
 * La fenêtre colorée est l'écran plus un écran de chaque côté ; elle ne se
 * recalcule que lorsque l'écran s'approche de son bord, pour qu'un défilement
 * continu ne relance pas l'analyse à chaque image.
 */
internal class ColorationFenetre(
    private val vue: EditText,
    private var couleur: Int,
    private val onColoration: (spans: Int, ms: Double) -> Unit = { _, _ -> },
) : Habillage {
    private var balises = Balises.AUCUNE

    /** Fenêtre actuellement colorée, `[debut, fin)` ; vide quand `fin <= debut`. */
    private var debut = 0
    private var fin = 0

    /**
     * Vrai une fois la fenêtre calculée sur l'écran. Une fenêtre vide n'est
     * pas forcément « pas encore calculée » : celle d'une note vide vaut
     * `[0, 0)`, et doit pourtant grandir dès la première frappe.
     */
    private var calculee = false

    /** Recale la fenêtre sur l'écran. [force] la recolore même si elle couvre déjà l'écran. */
    override fun suivre(force: Boolean) {
        val layout = vue.layout ?: return
        val editable = vue.text ?: return
        if (layout.lineCount == 0) return

        val haut = vue.scrollY
        val bas = haut + vue.height
        val premiere = layout.getLineForVertical(haut)
        val derniere = layout.getLineForVertical(bas)
        val ecran = derniere - premiere + 1
        if (!force && couvre(layout, editable.length, premiere, derniere, ecran / 2)) return

        val dernierIndice = layout.lineCount - 1
        recolorer(
            editable,
            layout.getLineStart((premiere - ecran).coerceAtLeast(0)),
            layout.getLineEnd((derniere + ecran).coerceAtMost(dernierIndice)),
        )
    }

    /** La fenêtre colorée couvre-t-elle l'écran, avec au moins [marge] lignes de chaque côté ? */
    private fun couvre(layout: Layout, longueur: Int, premiere: Int, derniere: Int, marge: Int): Boolean {
        if (fin <= debut) return false
        val interieurDebut = layout.getLineStart((premiere - marge).coerceAtLeast(0))
        val interieurFin = layout.getLineEnd((derniere + marge).coerceAtMost(layout.lineCount - 1))
        return (debut <= interieurDebut || debut == 0) && (fin >= interieurFin || fin >= longueur)
    }

    /** Nouvelle carte des balises, pour le texte exact du champ. */
    override fun recevoir(balises: Balises, visuelle: CarteVisuelle) {
        this.balises = balises.copie()
        val editable = vue.text ?: return
        if (calculee) mesurer { colorerCode(editable, debut, fin, couleur, this.balises) } else suivre(force = true)
    }

    /** À appeler pour chaque modification : décale la fenêtre et les balises connues. */
    override fun apresModification(editable: Editable, depart: Int, avant: Int, apres: Int) {
        balises.decaler(depart, avant, apres)
        if (!calculee) return
        // Gros collage, annulation d'une grosse suppression, mise en forme de
        // tout le texte : une fenêtre agrandie d'autant porterait des milliers de
        // spans (`setSpan` est quadratique, voir plus haut). On oublie la
        // fenêtre et on recolore seulement l'écran, une fois la mise en page
        // à jour — d'où le `post`.
        if (apres > LIMITE_RECOLORATION_LOCALE) {
            debut = 0
            fin = 0
            calculee = false
            vue.post { suivre(force = true) }
            return
        }
        // `editable` est déjà modifié : on retrouve la longueur d'avant.
        val longueurAvant = editable.length - apres + avant
        val nouvelle = decalerFenetre(debut, fin, depart, avant, apres, longueurAvant) ?: return
        debut = nouvelle.first.coerceIn(0, editable.length)
        fin = nouvelle.second.coerceIn(debut, editable.length)
    }

    override fun suiteAjoutee() = suivre()

    override fun changerTheme(theme: ThemeVisuel) {
        if (theme.balise == couleur) return
        couleur = theme.balise
        suivre(force = true)
    }

    private fun recolorer(editable: Editable, a: Int, b: Int) {
        debut = a
        fin = b
        calculee = true
        mesurer {
            // Hors de la fenêtre, rien ne reste : chaque span alourdit le dessin.
            for (ancien in editable.getSpans(0, editable.length, SpanCode::class.java)) {
                if (editable.getSpanEnd(ancien) <= a || editable.getSpanStart(ancien) >= b) {
                    editable.removeSpan(ancien)
                }
            }
            colorerCode(editable, a, b, couleur, balises)
        }
    }

    private inline fun mesurer(travail: () -> Int) {
        val t0 = System.nanoTime()
        val poses = travail()
        onColoration(poses, (System.nanoTime() - t0) / 1_000_000.0)
    }
}

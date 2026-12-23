package eu.ocnotes.ui.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ReplacementSpan
import kotlin.math.ceil

// Mesures de l'aperçu (`Tableau`, dans `MarkdownView.kt`), resserrées : le
// champ ne défile pas de côté, tout doit tenir dans sa largeur.
private const val BORD_CELLULE = 8f
private const val HAUT_CELLULE = 6f
private const val TRAIT = 1f

/** Colonne la plus étroite, en dp : au-delà de ce que l'écran en contient, le tableau reste en source. */
private const val COLONNE_MINIMALE = 48f

/** Place laissée au marqueur de liste et au retrait qui le suit. */
private const val RETRAIT_EN_LISTE = 40f

internal fun ThemeVisuel.colonnesMax(largeur: Int) = (largeur / px(COLONNE_MINIMALE)).toInt()

/**
 * Une ligne de tableau dessinée en cellules, à la place de sa source.
 *
 * Elle tient toujours sur une seule ligne du champ, haute comme sa plus haute
 * cellule. Les textes sont mis en page à la première mesure, puis gardés tant
 * que la police ne change pas.
 */
internal class StyleRangee(
    override val info: Int,
    private val rangee: Rangee,
    private val theme: ThemeVisuel,
    /** Largeur de la mise en page du champ. */
    largeur: Int,
    /** Interligne du champ : il l'applique à la hauteur rendue ici. */
    private val interligne: Float,
) : ReplacementSpan(), StyleVisuel {
    override val genre get() = GenreHabit.RANGEE

    private val disponible = largeur - retrait()
    private val bordCellule = theme.px(BORD_CELLULE).toInt()
    private val hautCellule = theme.px(HAUT_CELLULE).toInt()

    private var taille = 0f
    private var police: Typeface? = null
    private var bords = IntArray(0) // bord gauche de chaque colonne, puis bord droit
    private var textes: List<StaticLayout> = emptyList()
    private var hauteur = 0

    private fun retrait(): Int {
        val marge = rangee.marge ?: return 0
        val retrait = StyleMarge.retrait(marge, theme, premiere = true)
        // Mêmes colonnes sur la ligne du marqueur et sur les suivantes.
        return if (marge.liste == 0) {
            retrait
        } else {
            StyleMarge.retrait(marge.copy(liste = 1), theme, premiere = true) + theme.px(RETRAIT_EN_LISTE).toInt()
        }
    }

    private fun preparer(paint: Paint) {
        if (paint.textSize == taille && paint.typeface == police) return
        taille = paint.textSize
        police = paint.typeface
        val corps = TextPaint(paint)
        val largeurs = LargeursColonnes.de(rangee.grille, disponible, corps, theme, 2 * bordCellule)
        bords = IntArray(largeurs.size + 1)
        for (i in largeurs.indices) bords[i + 1] = bords[i] + largeurs[i]
        textes = rangee.cellules.map { cellule ->
            val place = (largeurs[cellule.colonne] - 2 * bordCellule).coerceAtLeast(1)
            val texte = habillee(cellule, theme)
            StaticLayout.Builder.obtain(texte, 0, texte.length, pinceauDe(cellule, corps), place)
                .setAlignment(
                    when (cellule.alignement) {
                        2 -> Layout.Alignment.ALIGN_OPPOSITE
                        3 -> Layout.Alignment.ALIGN_CENTER
                        else -> Layout.Alignment.ALIGN_NORMAL
                    },
                )
                .setLineSpacing(0f, interligne)
                .setIncludePad(false)
                .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setUseLineSpacingFromFallbacks(false) }
                .build()
        }
        val vide = corps.fontMetricsInt.let { it.descent - it.ascent }
        hauteur = maxOf(vide, textes.maxOfOrNull { it.height } ?: 0) + 2 * hautCellule
    }

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        preparer(paint)
        if (fm != null) {
            paint.getFontMetricsInt(fm)
            // La dernière ligne de la note n'a pas d'interligne.
            val finale = text != null && end >= text.length
            val voulue = if (finale) hauteur else ceil(hauteur / interligne).toInt()
            fm.ascent = fm.descent - voulue
            fm.top = fm.ascent
            fm.bottom = fm.descent
        }
        return bords.last()
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) {
        preparer(paint)
        val droite = x + bords.last()
        val trait = theme.px(TRAIT)
        if (rangee.entete) {
            paint.emprunter(theme.fondCode, Paint.Style.FILL) {
                canvas.drawRect(x, top.toFloat(), droite, bottom.toFloat(), paint)
            }
        }
        paint.emprunter(theme.filet, Paint.Style.FILL) {
            for (bord in bords) {
                // Le dernier trait reste dans la largeur annoncée.
                val a = minOf(x + bord, droite - trait)
                canvas.drawRect(a, top.toFloat(), a + trait, bottom.toFloat(), paint)
            }
            if (rangee.entete) canvas.drawRect(x, top.toFloat(), droite, top + trait, paint)
            canvas.drawRect(x, bottom - trait, droite, bottom.toFloat(), paint)
        }
        for (i in textes.indices) {
            textes[i].paint.color = paint.color
            canvas.save()
            canvas.translate(x + bords[rangee.cellules[i].colonne] + bordCellule, (top + hautCellule).toFloat())
            textes[i].draw(canvas)
            canvas.restore()
        }
    }

    /**
     * Le caractère de la source sous le point ([x], [y]), compté depuis le coin
     * de la rangée : `TextView` ne connaît que ses deux bouts. [longueur] :
     * celle de la source remplacée.
     */
    fun positionSous(x: Float, y: Float, longueur: Int): Int {
        if (bords.size < 2) return 0
        val colonne = (1 until bords.size).firstOrNull { x < bords[it] }?.minus(1) ?: (bords.size - 2)
        val i = rangee.cellules.indexOfFirst { it.colonne == colonne }
        if (i < 0) return rangee.positionVide(colonne, longueur)
        val texte = textes[i]
        val ligne = texte.getLineForVertical((y - hautCellule).toInt())
        val dedans = texte.getOffsetForHorizontal(ligne, x - bords[colonne] - bordCellule)
        return (rangee.cellules[i].decalage + dedans).coerceIn(0, longueur)
    }
}

/** La source de [cellule], avec ses styles et ses balises cachées. */
private fun habillee(cellule: Cellule, theme: ThemeVisuel): CharSequence {
    if (cellule.habits.isEmpty()) return cellule.texte
    val texte = SpannableString(cellule.texte)
    for (habit in cellule.habits) {
        val reel = habit.lisible(texte)
        texte.setSpan(styleDe(reel, texte, theme), reel.debut, reel.fin, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return texte
}

private fun pinceauDe(cellule: Cellule, corps: TextPaint) =
    TextPaint(corps).also { if (cellule.entete) ajouterStyle(it, gras = true) }

/**
 * Largeurs déjà calculées : toutes les rangées d'un tableau ont les mêmes. Sur
 * le thread principal seulement.
 */
private object LargeursColonnes {
    private data class Cle(val grille: Grille, val disponible: Int, val taille: Float, val police: Typeface?)

    private const val GARDEES = 8
    private val connues = object : LinkedHashMap<Cle, IntArray>(GARDEES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Cle, IntArray>?) = size > GARDEES
    }

    fun de(grille: Grille, disponible: Int, corps: TextPaint, theme: ThemeVisuel, bords: Int): IntArray =
        connues.getOrPut(Cle(grille, disponible, corps.textSize, corps.typeface)) {
            val naturelles = IntArray(grille.colonnes)
            val minimales = IntArray(grille.colonnes)
            for (cellule in grille.temoins) {
                val texte = habillee(cellule, theme)
                val pinceau = pinceauDe(cellule, corps)
                fun largeur(a: Int, b: Int) = ceil(Layout.getDesiredWidth(texte, a, b, pinceau)).toInt() + 1
                val c = cellule.colonne
                naturelles[c] = maxOf(naturelles[c], largeur(0, texte.length))
                var debut = 0
                for (i in 0..texte.length) {
                    if (i < texte.length && !texte[i].isWhitespace()) continue
                    if (i > debut) minimales[c] = maxOf(minimales[c], largeur(debut, i))
                    debut = i + 1
                }
            }
            val plancher = theme.px(COLONNE_MINIMALE).toInt()
            for (c in naturelles.indices) {
                naturelles[c] = maxOf(naturelles[c] + bords, plancher)
                minimales[c] = maxOf(minimales[c] + bords, plancher)
            }
            repartirColonnes(naturelles, minimales, disponible.coerceAtLeast(grille.colonnes))
        }
}

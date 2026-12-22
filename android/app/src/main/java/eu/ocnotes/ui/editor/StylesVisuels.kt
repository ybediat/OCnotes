package eu.ocnotes.ui.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Html
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import android.text.style.ReplacementSpan

/**
 * Span de l'édition visuelle. [TexteVisuel] les cache à la mise en page, et
 * [HabillageVisuel] ne retire qu'eux.
 *
 * Aucun n'hérite des spans d'Android équivalents (`StyleSpan`…) : ceux-là
 * partent avec un texte copié, et se recolleraient en vraie mise en forme.
 */
internal interface StyleVisuel {
    val genre: GenreHabit
    val info: Int
}

/** Couleurs du thème dont l'habillage a besoin. */
internal data class CouleursVisuelles(val balise: Int, val fondCode: Int)

/** Le span qui montre [habit]. */
internal fun styleDe(habit: Habit, texte: CharSequence, couleurs: CouleursVisuelles): StyleVisuel =
    when (habit.genre) {
        GenreHabit.CACHEE -> Cachee()
        GenreHabit.LIGNE_CACHEE -> LigneCachee()
        GenreHabit.TITRE -> StyleTitre(habit.info)
        GenreHabit.GRAS -> StyleGraisse(habit.genre, Typeface.BOLD)
        GenreHabit.ITALIQUE -> StyleGraisse(habit.genre, Typeface.ITALIC)
        GenreHabit.BARRE -> StyleBarre()
        GenreHabit.CODE -> StyleCode(couleurs.fondCode)
        GenreHabit.CHASSE_FIXE -> StyleChasseFixe()
        GenreHabit.BALISE -> StyleBalise(couleurs.balise)
        GenreHabit.ENTITE -> StyleEntite(habit.info, caractereDe(texte.substring(habit.debut, habit.fin)).orEmpty())
    }

/** Entités déjà traduites : la même ligne est relue à chaque frappe. */
private val caracteres = HashMap<String, String?>()

/**
 * Ce qu'affiche une entité (« &eacute; »), ou `null` si Android ne la connaît
 * pas. Sur le thread principal seulement.
 */
internal fun caractereDe(entite: String): String? = caracteres.getOrPut(entite) {
    Html.fromHtml(entite, Html.FROM_HTML_MODE_LEGACY).toString()
        .takeIf { it.isNotEmpty() && it != entite && '\n' !in it }
}

/** Balise cachée : aucune largeur, mais la ligne garde sa hauteur. */
private class Cachee : ReplacementSpan(), StyleVisuel {
    override val genre get() = GenreHabit.CACHEE
    override val info get() = 0

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return 0
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) = Unit
}

/**
 * Ligne faite d'une seule balise (« === ») : elle disparaît, hauteur comprise.
 * `LineHeightSpan`, car le saut de ligne qui la suit a lui aussi une hauteur.
 */
private class LigneCachee : ReplacementSpan(), LineHeightSpan, StyleVisuel {
    override val genre get() = GenreHabit.LIGNE_CACHEE
    override val info get() = 0

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?) = 0

    override fun chooseHeight(
        text: CharSequence?, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt,
    ) {
        fm.top = 0
        fm.ascent = 0
        fm.descent = 0
        fm.bottom = 0
        fm.leading = 0
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) = Unit
}

/** Le caractère d'une entité, à la place de son code. */
private class StyleEntite(override val info: Int, private val caractere: String) : ReplacementSpan(), StyleVisuel {
    override val genre get() = GenreHabit.ENTITE

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return kotlin.math.ceil(paint.measureText(caractere)).toInt()
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) = canvas.drawText(caractere, x, y.toFloat(), paint)
}

/** Tailles de l'aperçu (`Titre`, dans `MarkdownView.kt`), rapportées à un corps de 16 sp. */
private val TAILLES_TITRES = floatArrayOf(1.5f, 1.25f, 1f, 0.875f)

private class StyleTitre(override val info: Int) : MetricAffectingSpan(), StyleVisuel {
    override val genre get() = GenreHabit.TITRE

    override fun updateMeasureState(paint: TextPaint) {
        paint.textSize *= TAILLES_TITRES[(info - 1).coerceIn(0, TAILLES_TITRES.lastIndex)]
        ajouterStyle(paint, Typeface.BOLD)
    }

    override fun updateDrawState(paint: TextPaint) = updateMeasureState(paint)
}

private class StyleGraisse(override val genre: GenreHabit, private val style: Int) :
    MetricAffectingSpan(), StyleVisuel {
    override val info get() = 0
    override fun updateMeasureState(paint: TextPaint) = ajouterStyle(paint, style)
    override fun updateDrawState(paint: TextPaint) = ajouterStyle(paint, style)
}

/** Ajoute gras ou italique à la police en place ; simulé si elle n'en a pas, comme `StyleSpan`. */
private fun ajouterStyle(paint: Paint, style: Int) {
    val actuelle = paint.typeface ?: Typeface.DEFAULT
    val voulu = actuelle.style or style
    val police = Typeface.create(actuelle, voulu)
    val manque = voulu and police.style.inv()
    if (manque and Typeface.BOLD != 0) paint.isFakeBoldText = true
    if (manque and Typeface.ITALIC != 0) paint.textSkewX = -0.25f
    paint.typeface = police
}

private fun chasseFixe(paint: Paint) {
    paint.typeface = Typeface.create(Typeface.MONOSPACE, paint.typeface?.style ?: Typeface.NORMAL)
}

private class StyleCode(private val fond: Int) : MetricAffectingSpan(), StyleVisuel {
    override val genre get() = GenreHabit.CODE
    override val info get() = 0
    override fun updateMeasureState(paint: TextPaint) = chasseFixe(paint)
    override fun updateDrawState(paint: TextPaint) {
        chasseFixe(paint)
        paint.bgColor = fond
    }
}

private class StyleChasseFixe : MetricAffectingSpan(), StyleVisuel {
    override val genre get() = GenreHabit.CHASSE_FIXE
    override val info get() = 0
    override fun updateMeasureState(paint: TextPaint) = chasseFixe(paint)
    override fun updateDrawState(paint: TextPaint) = chasseFixe(paint)
}

private class StyleBarre : CharacterStyle(), StyleVisuel, android.text.style.UpdateAppearance {
    override val genre get() = GenreHabit.BARRE
    override val info get() = 0
    override fun updateDrawState(paint: TextPaint) {
        paint.isStrikeThruText = true
    }
}

private class StyleBalise(private val couleur: Int) :
    CharacterStyle(), StyleVisuel, android.text.style.UpdateAppearance {
    override val genre get() = GenreHabit.BALISE
    override val info get() = 0
    override fun updateDrawState(paint: TextPaint) {
        paint.color = couleur
    }
}

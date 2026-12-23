package eu.ocnotes.ui.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Html
import android.text.Layout
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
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

/** Ce que l'habillage prend au thème et à l'écran. */
internal data class ThemeVisuel(
    val balise: Int,
    val fondCode: Int,
    /** Liens et cases à cocher. */
    val lien: Int,
    /** Puces, numéros, tâches faites, images. */
    val discret: Int,
    /** Traits de séparation et barres de citation. */
    val filet: Int,
    val fond: Int,
    val densite: Float,
) {
    fun px(dp: Float) = dp * densite
}

/** Le span qui montre [habit]. */
internal fun styleDe(habit: Habit, texte: CharSequence, theme: ThemeVisuel): StyleVisuel =
    when (habit.genre) {
        GenreHabit.CACHEE -> Cachee()
        GenreHabit.LIGNE_CACHEE -> LigneCachee()
        GenreHabit.TITRE -> StyleTitre(habit.info)
        GenreHabit.GRAS -> StyleGras()
        GenreHabit.ITALIQUE -> StyleItalique()
        GenreHabit.BARRE -> StyleBarre()
        GenreHabit.CODE -> StyleCode(theme.fondCode)
        GenreHabit.CHASSE_FIXE -> StyleChasseFixe()
        GenreHabit.BALISE -> StyleBalise(theme.balise)
        GenreHabit.ENTITE -> StyleEntite(habit.info, caractereDe(texte.substring(habit.debut, habit.fin)).orEmpty())
        GenreHabit.LIEN -> StyleLien(theme.lien)
        GenreHabit.IMAGE -> StyleImage(theme)
        GenreHabit.MARGE -> StyleMarge(habit.info, theme)
        GenreHabit.PUCE -> StylePuce(habit.genre, habit.info, "•", theme) // i18n-ok
        GenreHabit.NUMERO ->
            StylePuce(habit.genre, habit.info, texte.substring(habit.debut, habit.fin).trim(), theme)
        GenreHabit.CASE -> StyleCase(theme)
        GenreHabit.TACHE_FAITE -> StyleTacheFaite(theme.discret)
        GenreHabit.FOND_CODE -> StyleFondCode(theme.fondCode)
        GenreHabit.FILET -> StyleFilet(theme)
        // Demande plus que l'habit : voir `HabillageVisuel.habillerLigne`.
        GenreHabit.RANGEE -> error("StyleRangee") // i18n-ok
    }

/** Une entité inconnue d'Android garde son code affiché ; le reste ne change pas. */
internal fun Habit.lisible(texte: CharSequence): Habit =
    if (genre == GenreHabit.ENTITE && caractereDe(texte.substring(debut, fin)) == null) {
        Habit(GenreHabit.BALISE, 0, debut, fin)
    } else {
        this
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
        ajouterStyle(paint, gras = true)
    }

    override fun updateDrawState(paint: TextPaint) = updateMeasureState(paint)
}

private class StyleGras : MetricAffectingSpan(), StyleVisuel {
    override val genre get() = GenreHabit.GRAS
    override val info get() = 0
    override fun updateMeasureState(paint: TextPaint) = ajouterStyle(paint, gras = true)
    override fun updateDrawState(paint: TextPaint) = ajouterStyle(paint, gras = true)
}

private class StyleItalique : MetricAffectingSpan(), StyleVisuel {
    override val genre get() = GenreHabit.ITALIQUE
    override val info get() = 0
    override fun updateMeasureState(paint: TextPaint) = ajouterStyle(paint, italique = true)
    override fun updateDrawState(paint: TextPaint) = ajouterStyle(paint, italique = true)
}

/** Ajoute gras ou italique à la police en place ; simulé si elle n'en a pas, comme `StyleSpan`. */
internal fun ajouterStyle(paint: Paint, gras: Boolean = false, italique: Boolean = false) {
    val actuelle = paint.typeface ?: Typeface.DEFAULT
    val enGras = gras || actuelle.isBold
    val enItalique = italique || actuelle.isItalic
    val police = Typeface.create(
        actuelle,
        when {
            enGras && enItalique -> Typeface.BOLD_ITALIC
            enGras -> Typeface.BOLD
            enItalique -> Typeface.ITALIC
            else -> Typeface.NORMAL
        },
    )
    if (enGras && !police.isBold) paint.isFakeBoldText = true
    if (enItalique && !police.isItalic) paint.textSkewX = -0.25f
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

// --- Blocs ------------------------------------------------------------------

// Mesures de l'aperçu (`Bloc` et `Puce`, dans `MarkdownView.kt`), en dp.
private const val RETRAIT_LISTE = 20f
private const val LARGEUR_MARQUEUR = 26f
private const val ECART_MARQUEUR = 6f
private const val LARGEUR_BARRE = 3f
private const val PAS_BARRE = 13f
private const val COTE_CASE = 16f

/** Peint avec [couleur] et [style], puis rend au pinceau son état. */
internal inline fun Paint.emprunter(couleur: Int, style: Paint.Style, dessin: () -> Unit) {
    val avantCouleur = color
    val avantStyle = this.style
    val avantTrait = strokeWidth
    color = couleur
    this.style = style
    dessin()
    color = avantCouleur
    this.style = avantStyle
    strokeWidth = avantTrait
}

/** Retrait des listes et des citations, avec la barre de chaque citation. */
internal class StyleMarge(override val info: Int, private val theme: ThemeVisuel) : LeadingMarginSpan, StyleVisuel {
    override val genre get() = GenreHabit.MARGE
    private val marge = Marge.de(info)

    override fun getLeadingMargin(first: Boolean): Int = retrait(marge, theme, first)

    companion object {
        fun retrait(marge: Marge, theme: ThemeVisuel, premiere: Boolean): Int {
            val base = marge.barres * PAS_BARRE + marge.niveau * RETRAIT_LISTE
            // La puce occupe cette largeur sur sa ligne ; la suite s'aligne dessus.
            val marqueur = if (marge.liste == 2 || (marge.liste == 1 && !premiere)) LARGEUR_MARQUEUR else 0f
            return theme.px(base + marqueur).toInt()
        }
    }

    override fun drawLeadingMargin(
        c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence?, start: Int, end: Int, first: Boolean, layout: Layout?,
    ) = p.emprunter(theme.filet, Paint.Style.FILL) {
        repeat(marge.barres) { i ->
            val a = x + dir * theme.px(i * PAS_BARRE)
            val b = a + dir * theme.px(LARGEUR_BARRE)
            c.drawRect(minOf(a, b), top.toFloat(), maxOf(a, b), bottom.toFloat(), p)
        }
    }
}

/** Puce ou numéro, dans une gouttière de largeur fixe. */
private class StylePuce(
    override val genre: GenreHabit,
    override val info: Int,
    private val marqueur: String,
    private val theme: ThemeVisuel,
) : ReplacementSpan(), StyleVisuel {
    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return maxOf(theme.px(LARGEUR_MARQUEUR), paint.measureText(marqueur) + theme.px(ECART_MARQUEUR)).toInt()
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) = paint.emprunter(theme.discret, Paint.Style.FILL) { canvas.drawText(marqueur, x, y.toFloat(), paint) }
}

/** Case à cocher. Son état se lit dans le texte au dessin : rien à refaire quand il change. */
private class StyleCase(private val theme: ThemeVisuel) : ReplacementSpan(), StyleVisuel {
    override val genre get() = GenreHabit.CASE
    override val info get() = 0

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return theme.px(LARGEUR_MARQUEUR).toInt()
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) {
        val cochee = text != null && start + 1 < text.length && !text[start + 1].isWhitespace()
        val cote = theme.px(COTE_CASE)
        // Centrée sur les minuscules, pour s'aligner avec le texte.
        val haut = y + paint.ascent() * 0.36f - cote / 2
        val rayon = theme.px(2f)
        val trait = theme.px(2f)
        paint.emprunter(theme.lien, if (cochee) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE) {
            paint.strokeWidth = trait
            canvas.drawRoundRect(x + trait, haut, x + trait + cote, haut + cote, rayon, rayon, paint)
        }
        if (!cochee) return
        // La coche prend la couleur du fond : elle semble découpée.
        val gauche = x + trait
        paint.emprunter(theme.fond, Paint.Style.STROKE) {
            paint.strokeWidth = trait
            canvas.drawLine(gauche + cote * 0.2f, haut + cote * 0.52f, gauche + cote * 0.42f, haut + cote * 0.74f, paint)
            canvas.drawLine(gauche + cote * 0.42f, haut + cote * 0.74f, gauche + cote * 0.82f, haut + cote * 0.28f, paint)
        }
    }
}

/** Trait de séparation, à la place de « --- ». */
private class StyleFilet(private val theme: ThemeVisuel) : ReplacementSpan(), LineBackgroundSpan, StyleVisuel {
    override val genre get() = GenreHabit.FILET
    override val info get() = 0

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return 0
    }

    override fun draw(
        canvas: Canvas, text: CharSequence?, start: Int, end: Int,
        x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) = Unit

    override fun drawBackground(
        canvas: Canvas, paint: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, lineNumber: Int,
    ) = paint.emprunter(theme.filet, Paint.Style.FILL) {
        val milieu = (top + bottom) / 2f
        canvas.drawRect(left.toFloat(), milieu, right.toFloat(), milieu + theme.px(1f), paint)
    }
}

/** Fond d'une ligne de bloc de code, sur toute la largeur. */
private class StyleFondCode(private val fond: Int) : LineBackgroundSpan, StyleVisuel {
    override val genre get() = GenreHabit.FOND_CODE
    override val info get() = 0

    override fun drawBackground(
        canvas: Canvas, paint: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, lineNumber: Int,
    ) = paint.emprunter(fond, Paint.Style.FILL) {
        canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), paint)
    }
}

private class StyleTacheFaite(private val couleur: Int) :
    CharacterStyle(), StyleVisuel, android.text.style.UpdateAppearance {
    override val genre get() = GenreHabit.TACHE_FAITE
    override val info get() = 0
    override fun updateDrawState(paint: TextPaint) {
        paint.color = couleur
        paint.isStrikeThruText = true
    }
}

private class StyleLien(private val couleur: Int) :
    CharacterStyle(), StyleVisuel, android.text.style.UpdateAppearance {
    override val genre get() = GenreHabit.LIEN
    override val info get() = 0
    override fun updateDrawState(paint: TextPaint) {
        paint.color = couleur
        paint.isUnderlineText = true
    }
}

/** Texte de remplacement d'une image, en pastille : l'image elle-même n'est pas lue. */
private class StyleImage(private val theme: ThemeVisuel) : MetricAffectingSpan(), StyleVisuel {
    override val genre get() = GenreHabit.IMAGE
    override val info get() = 0
    override fun updateMeasureState(paint: TextPaint) = ajouterStyle(paint, italique = true)
    override fun updateDrawState(paint: TextPaint) {
        ajouterStyle(paint, italique = true)
        paint.color = theme.discret
        paint.bgColor = theme.fondCode
    }
}

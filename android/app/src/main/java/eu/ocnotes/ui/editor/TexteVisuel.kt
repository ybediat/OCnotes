package eu.ocnotes.ui.editor

import android.text.Editable
import android.text.SpanWatcher
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.style.UpdateLayout

/**
 * Texte du champ en édition visuelle : la mise en page n'y entend pas les
 * [StyleVisuel].
 *
 * `DynamicLayout` recalcule un paragraphe à chaque span métrique posé, retiré
 * **ou déplacé** ; or une frappe déplace tous ceux qui la suivent. Mesuré sur
 * 300 ko : 600 ms par frappe, contre 6 avec ce filtre. emoji2 fait de même,
 * pour la même raison (`SpannableBuilder`).
 *
 * En échange, qui pose des styles doit demander lui-même le recalcul :
 * [remettreEnPage].
 */
internal class TexteVisuel(source: CharSequence) : SpannableStringBuilder(source) {

    // Nullable : le constructeur parent appelle `setSpan` avant cette ligne.
    private val filtres: ArrayList<Filtre>? = ArrayList()

    /**
     * Vrai si la mise en page est bien passée par le filtre. Sa classe est
     * interne à Android et reconnue par son nom : si une version la renomme,
     * l'éditeur revient à la coloration simple.
     */
    val filtreActif: Boolean get() = !filtres.isNullOrEmpty()

    /** Recalcule une seule fois la mise en page des lignes de `[debut, fin)`. */
    fun remettreEnPage(debut: Int, fin: Int) {
        if (fin <= debut) return
        val repere = Repere()
        super.setSpan(repere, debut, fin, SPAN_EXCLUSIVE_EXCLUSIVE)
        // Laissé en place, il relancerait ce calcul à chaque frappe.
        super.removeSpan(repere)
    }

    private fun reel(span: Any?): Any? = filtres?.firstOrNull { it.origine === span } ?: span

    override fun setSpan(what: Any?, start: Int, end: Int, flags: Int) {
        var span = reel(what)
        if (filtres != null && span != null && span === what && estMiseEnPage(span.javaClass)) {
            span = Filtre(span).also(filtres::add)
        }
        super.setSpan(span, start, end, flags)
    }

    override fun removeSpan(what: Any?) {
        val span = reel(what)
        super.removeSpan(span)
        if (span is Filtre) filtres?.remove(span)
    }

    override fun getSpanStart(what: Any?): Int = super.getSpanStart(reel(what))
    override fun getSpanEnd(what: Any?): Int = super.getSpanEnd(reel(what))
    override fun getSpanFlags(what: Any?): Int = super.getSpanFlags(reel(what))

    // Une mise en page neuve cherche les observateurs de l'ancienne pour les
    // retirer : sans cela, ils s'accumuleraient à chaque ouverture du clavier.
    @Suppress("UNCHECKED_CAST")
    override fun <T : Any?> getSpans(queryStart: Int, queryEnd: Int, kind: Class<T>?): Array<T> {
        if (kind == null || !estMiseEnPage(kind)) return super.getSpans(queryStart, queryEnd, kind)
        val trouves = super.getSpans(queryStart, queryEnd, Filtre::class.java)
        val origines = java.lang.reflect.Array.newInstance(kind, trouves.size)
        trouves.forEachIndexed { i, filtre -> java.lang.reflect.Array.set(origines, i, filtre.origine) }
        return origines as Array<T>
    }

    override fun nextSpanTransition(start: Int, limit: Int, kind: Class<*>?): Int =
        super.nextSpanTransition(start, limit, if (kind != null && estMiseEnPage(kind)) Filtre::class.java else kind)

    private fun estMiseEnPage(classe: Class<*>) = classe.name == OBSERVATEUR_MISE_EN_PAGE

    /** Demande de recalcul, le temps de [remettreEnPage]. */
    private class Repere : UpdateLayout

    /** L'observateur de la mise en page, à qui l'on ne dit rien des styles. */
    private class Filtre(val origine: Any) : TextWatcher, SpanWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) =
            (origine as TextWatcher).beforeTextChanged(s, start, count, after)

        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
            (origine as TextWatcher).onTextChanged(s, start, before, count)

        override fun afterTextChanged(s: Editable?) = (origine as TextWatcher).afterTextChanged(s)

        override fun onSpanAdded(text: Spannable?, what: Any?, start: Int, end: Int) {
            if (what !is StyleVisuel) (origine as SpanWatcher).onSpanAdded(text, what, start, end)
        }

        // Le retrait du repère est tu, sinon le calcul se ferait deux fois.
        override fun onSpanRemoved(text: Spannable?, what: Any?, start: Int, end: Int) {
            if (what !is StyleVisuel && what !is Repere) (origine as SpanWatcher).onSpanRemoved(text, what, start, end)
        }

        override fun onSpanChanged(text: Spannable?, what: Any?, ostart: Int, oend: Int, nstart: Int, nend: Int) {
            if (what !is StyleVisuel) (origine as SpanWatcher).onSpanChanged(text, what, ostart, oend, nstart, nend)
        }
    }

    private companion object {
        const val OBSERVATEUR_MISE_EN_PAGE = "android.text.DynamicLayout\$ChangeWatcher"
    }
}

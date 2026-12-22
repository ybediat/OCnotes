package eu.ocnotes.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mobile.NoteAnalysis

/**
 * L'analyse d'une note, gardée côté Go : la sélection la consulte à chaque
 * mouvement sans renvoyer le texte.
 *
 * Elle vaut pour le texte analysé, et lui seul.
 */
class AnalyseNote internal constructor(
    private val analyse: NoteAnalysis,
    /** Les balises de la note, au format de `markdown.Carte.Binaire`. */
    val carte: ByteArray,
) {
    /**
     * Les actions qu'un appui retirerait pour cette sélection : leurs boutons
     * sont surlignés. Vide si l'analyse a été fermée entre-temps.
     */
    suspend fun actives(debut: Int, fin: Int): Set<String> = withContext(Dispatchers.Default) {
        analyse.activeFormats(debut.toLong(), fin.toLong())
            .split(',')
            .filterTo(mutableSetOf()) { it.isNotEmpty() }
    }

    /** L'adresse du lien que touche [position], s'il peut s'ouvrir ; vide sinon. */
    suspend fun lienA(position: Int): String = withContext(Dispatchers.Default) {
        analyse.linkAt(position.toLong())
    }

    internal fun formater(debut: Int, fin: Int, action: FormatAction): String =
        analyse.formatJSON(debut.toLong(), fin.toLong(), action.id)

    /** Libère la mémoire tenue côté Go, que le ramasse-miettes ne voit pas. */
    fun fermer() = analyse.close()
}

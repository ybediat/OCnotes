package eu.ocnotes.ui.editor

/**
 * Une cellule de tableau. [texte] est sa source, balises comprises : elles sont
 * cachées par ses [habits], dont les bornes partent de son début. Une position
 * dans la cellule affichée est donc aussi une position dans la source.
 */
internal data class Cellule(
    val texte: String,
    val habits: List<Habit>,
    val colonne: Int,
    /** 0 aucun, 1 à gauche, 2 à droite, 3 au centre (`ElementCellule`, côté Go). */
    val alignement: Int,
    val entete: Boolean,
    /** Place de la cellule dans sa rangée. */
    val decalage: Int,
)

/**
 * Ce que les rangées d'un même tableau partagent. Les [temoins], quelques
 * cellules parmi les plus longues, suffisent à fixer la largeur des colonnes :
 * mesurer toutes les cellules se verrait au défilement.
 */
internal data class Grille(val colonnes: Int, val temoins: List<Cellule>)

/** Une ligne de tableau, telle qu'elle se dessine. */
internal data class Rangee(
    val grille: Grille,
    val cellules: List<Cellule>,
    val entete: Boolean,
    /** Retrait de la liste ou de la citation qui contient le tableau. */
    val marge: Marge?,
) {
    /**
     * Place, dans la source, d'un toucher dans une [colonne] vide : entre les
     * barres qui la bordent, sans dépasser [longueur].
     */
    fun positionVide(colonne: Int, longueur: Int): Int {
        val avant = cellules.lastOrNull { it.colonne < colonne }
        val apres = cellules.firstOrNull { it.colonne > colonne }
        // « a | | b » : deux caractères après « a », juste derrière la barre.
        val place = if (avant != null) avant.decalage + avant.texte.length + 2 else 1
        return place.coerceIn(0, minOf(longueur, apres?.decalage ?: longueur))
    }
}

/**
 * Largeur de chaque colonne : celle de son contenu si tout tient dans
 * [disponible]. Sinon les colonnes gardent d'abord la place de leur plus long
 * mot, et se partagent le reste.
 */
internal fun repartirColonnes(naturelles: IntArray, minimales: IntArray, disponible: Int): IntArray {
    if (naturelles.sum() <= disponible) return naturelles.copyOf()
    val base = IntArray(naturelles.size) { minOf(minimales[it], naturelles[it]) }
    // Même les mots ne tiennent pas : les colonnes les plus larges cèdent, et
    // leurs mots seront coupés.
    var trop = base.sum() - disponible
    if (trop > 0) {
        var plafond = base.max()
        while (trop > 0 && plafond > 1) {
            plafond--
            for (i in base.indices) {
                if (trop > 0 && base[i] > plafond) {
                    base[i]--
                    trop--
                }
            }
        }
        return base
    }
    // Les colonnes à qui il manque peu sont servies d'abord : « 2,50 € » n'est
    // pas coupé pour gagner une ligne sur une longue remarque.
    var reste = -trop
    val servies = base.indices.sortedBy { naturelles[it] - base[it] }
    servies.forEachIndexed { rang, i ->
        val part = minOf(naturelles[i] - base[i], reste / (servies.size - rang))
        base[i] += part
        reste -= part
    }
    return base
}

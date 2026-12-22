package eu.ocnotes.ui.editor

/**
 * L'adresse d'un lien de note, telle qu'Android sait l'ouvrir.
 *
 * Android compare le schéma en respectant la casse : pour « Https:// », que le
 * clavier écrit de lui-même en début de phrase, il ne trouve aucun navigateur.
 * Le reste garde sa casse, qui compte dans un chemin. Les espaces des bords
 * partent aussi, insécables et de largeur nulle compris.
 */
internal fun adresseAOuvrir(url: String): String {
    val propre = url.trim { it.isWhitespace() || it in INVISIBLES }
    val finSchema = propre.indexOf(':')
    if (finSchema <= 0) return propre
    return propre.substring(0, finSchema).lowercase() + propre.substring(finSchema)
}

/** Espaces insécables et caractères de largeur nulle, que laisse un copier-coller. */
private const val INVISIBLES = "\u00A0\u202F\u200B\u2060\uFEFF"

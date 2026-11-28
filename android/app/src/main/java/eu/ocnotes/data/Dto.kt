package eu.ocnotes.data

import kotlinx.serialization.Serializable

/**
 * Miroirs Kotlin des formats JSON échangés avec la façade Go.
 *
 * **Tout champ a une valeur par défaut**, pour que le contrat puisse gagner un
 * champ sans casser cette couche ; `ignoreUnknownKeys` gère le sens inverse.
 *
 * Les listes, elles, ne sont pas nullables : la façade garantit `entries` et
 * `conflicts` comme tableaux, jamais `null`, et un test Go le vérifie. Kotlin
 * n'a donc qu'une seule forme à gérer pour un dossier vide.
 */

/** Réponse de `App.stateJSON()`. */
@Serializable
data class AppStateDto(
    /** Vide au premier lancement, puis `local` ou `server`. */
    val mode: String = "",
    val connected: Boolean = false,
    val hasWorkspace: Boolean = false,
    val serverUrl: String = "",
    val username: String = "",
    val identityKey: String = "",
    val displayName: String = "",
    val driveId: String = "",
    val driveName: String = "",
    val root: String = "",
    val lastPath: String = "",
    val pending: Int = 0,
    /** `app_token` ou `oidc`; les anciennes configurations valent App Token. */
    val authMode: String = "app_token",
)

/** Valeurs stables du champ [AppStateDto.mode], définies par la façade Go. */
object AppMode {
    const val UNSET = ""
    const val LOCAL = "local"
    const val SERVER = "server"
}

object AuthMode {
    const val APP_TOKEN = "app_token"
    const val OIDC = "oidc"
}

/** Compte rendu de `exportZip`, tel que la façade Go le sérialise. */
@Serializable
data class ExportResultatDto(
    /** Notes écrites dans l'archive. */
    val notes: Int = 0,
    /** Dossiers écrits, vides compris. */
    val folders: Int = 0,
    /** Noms assainis ou départagés, listés dans `_renommages.txt`. */
    val renamed: Int = 0,
    /** Notes illisibles ou disparues : non nul, l'export est incomplet. */
    val skipped: Int = 0,
    val archiveBytes: Long = 0,
)

/** Occupation des seuls contenus récupérables du cache local. */
@Serializable
data class CacheStateDto(
    /** Zéro désigne le réglage « illimité ». */
    val quota: Long = 0,
    /** Mesuré depuis les fichiers réellement présents. */
    val usage: Long = 0,
    /** L'occupation dépasse un quota qui n'est pas « illimité ». */
    val overQuota: Boolean = false,
)

/** Un élément de `App.listDrivesJSON()`. */
@Serializable
data class DriveDto(
    val id: String = "",
    val name: String = "",
    val type: String = "",
    /**
     * Faux pour l'agrégat virtuel « Shares ». L'entrée est renvoyée quand
     * même : elle s'affiche grisée avec une explication, elle ne disparaît
     * pas.
     */
    val usable: Boolean = false,
    val selected: Boolean = false,
)

/** Une ligne du navigateur. */
@Serializable
data class FolderEntryDto(
    val path: String = "",
    val name: String = "",
    /** Nom sans extension, à afficher tel quel. */
    val display: String = "",
    val isDir: Boolean = false,
    val size: Long = 0,
    /** RFC 3339 UTC, ou chaîne vide pour un dossier. */
    val modTime: String = "",
    /** Modification locale pas encore poussée : mérite une pastille. */
    val pending: Boolean = false,
    /**
     * Format lisible mais jamais modifiable : la liste le distingue.
     *
     * La réponse vient du cœur, pas d'une liste d'extensions recopiée ici —
     * elle divergerait au premier format ajouté.
     */
    val readOnly: Boolean = false,
    val canWrite: Boolean = true,
    val canDelete: Boolean = true,
    val canRename: Boolean = true,
    val canMove: Boolean = true,
    val canCreateFile: Boolean = true,
    val canCreateFolder: Boolean = true,
)

/** Réponse de `App.listFolderJSON(dir)`. */
@Serializable
data class FolderListingDto(
    val path: String = "",
    val entries: List<FolderEntryDto> = emptyList(),
    /** Vrai quand le réseau manquait : la vue peut être incomplète. */
    val fromCache: Boolean = false,
    /**
     * Inventaire seulement : un sous-dossier n'a pas répondu. Ce qui manque
     * n'est pas pour autant absent du serveur.
     */
    val incomplete: Boolean = false,
    val canCreateFile: Boolean = true,
    val canCreateFolder: Boolean = true,
)

/** Une note dont le texte contient la requête (`App.searchJSON`). */
@Serializable
data class ResultatTexteDto(
    val path: String = "",
    val name: String = "",
    val display: String = "",
    /** Nombre d'occurrences dans toute la note. */
    val count: Int = 0,
    /** Ligne de la première occurrence, bornée, avec ellipses si coupée. */
    val excerpt: String = "",
    /** Bornes du terme dans [excerpt], en unités UTF-16 : celles de Kotlin. */
    val start: Int = 0,
    val end: Int = 0,
)

/** Réponse de `App.searchJSON(query, dir)`. */
@Serializable
data class RechercheTexteDto(
    /** La requête telle qu'envoyée : sert à écarter une réponse périmée. */
    val query: String = "",
    val results: List<ResultatTexteDto> = emptyList(),
    /** Notes de la portée non fouillées : absentes de l'appareil. */
    val skipped: Int = 0,
    /** La recherche s'est arrêtée à 50 notes trouvées. */
    val truncated: Boolean = false,
    /** Une recherche plus récente a rendu celle-ci inutile. */
    val cancelled: Boolean = false,
)

/**
 * Un dossier proposé comme destination, tel que `App.foldersJSON()` le rend.
 *
 * Le dossier de notes lui-même a un `path` vide et un `name` vide : la façade
 * ne choisit pas son libellé, parce que l'interface l'affiche déjà en titre.
 */
@Serializable
data class FolderRefDto(
    val path: String = "",
    val name: String = "",
    val canCreateFile: Boolean = true,
    val canCreateFolder: Boolean = true,
)

/** Capacités WebDAV effectives du compte courant sur une ressource. */
@Serializable
data class CapabilitiesDto(
    val canWrite: Boolean = true,
    val canDelete: Boolean = true,
    val canRename: Boolean = true,
    val canMove: Boolean = true,
    val canCreateFile: Boolean = true,
    val canCreateFolder: Boolean = true,
)

/** Réponse de `App.createNoteJSON(...)` et `App.createFolderJSON(...)`. */
@Serializable
data class NoteRefDto(
    val path: String = "",
    val name: String = "",
    val display: String = "",
)

/** Une note dont la version locale a été mise de côté. */
@Serializable
data class ConflictDto(
    val id: String = "",
    val operation: String = "write",
    val path: String = "",
    val copyPath: String = "",
    val createdAt: String = "",
)

@Serializable
data class ResolveConflictRequestDto(
    val id: String,
    val resolution: String,
)

/** Réponse de `App.resolveConflictJSON(...)`. */
@Serializable
data class ResolveConflictResultDto(
    val conflict: ConflictDto? = null,
)

@Serializable
data class AttachRequestDto(
    val driveId: String,
    val root: String,
    val adopt: Boolean,
)

/** Compte rendu du branchement d'un serveur depuis le mode local. */
@Serializable
data class AttachResultDto(
    val adopted: Int = 0,
    val deleted: Int = 0,
    val root: String = "",
)

/** Prévision du stockage et du réseau nécessaires avant un débranchement. */
@Serializable
data class DetachPlanDto(
    val total: Int = 0,
    val missing: Int = 0,
    val bytes: Long = 0,
    val usage: Long = 0,
    val quota: Long = 0,
    val required: Long = 0,
    val overQuota: Boolean = false,
    val pending: Int = 0,
)

/** Compte rendu d'un lot borné de rapatriement. */
@Serializable
data class DownloadReportDto(
    val downloaded: Int = 0,
    val remaining: Int = 0,
    val bytes: Long = 0,
    val failed: Int = 0,
    val error: String = "",
    val errorCode: String = "",
)

/** Compte rendu du passage définitif au stockage local. */
@Serializable
data class DetachResultDto(
    val kept: Int = 0,
    val abandoned: List<String> = emptyList(),
)

/** Réponse de `App.syncJSON()`. */
@Serializable
data class SyncResultDto(
    val pushed: Int = 0,
    val deleted: Int = 0,
    val moved: Int = 0,
    val conflicts: List<ConflictDto> = emptyList(),
    val remaining: Int = 0,
    /**
     * Message d'une panne réseau. Ce n'est **pas** un échec d'appel : ce qui a
     * été poussé l'est, le reste attend.
     */
    val error: String = "",
    /**
     * Catégorie de cette erreur, déjà extraite par la façade — inutile
     * d'analyser [error]. Vide quand la passe s'est bien passée.
     */
    val errorCode: String = "",
) {
    val hasError: Boolean get() = error.isNotBlank()

    /** Sur `AUTH`, ne pas replanifier : c'est le token qu'il faut renouveler. */
    val categorieErreur: ErrorCategory get() = categorieDuCode(errorCode)
}

/**
 * Requête de `App.applyFormatJSON(...)`.
 *
 * [start] et [end] sont en **unités de code UTF-16**, exactement comme
 * `TextRange` de Compose. Ils voyagent tels quels, sans la moindre conversion.
 */
@Serializable
data class FormatRequestDto(
    val text: String,
    val start: Int,
    val end: Int,
    val action: String,
)

/** Réponse de `App.applyFormatJSON(...)`, même unités. */
@Serializable
data class FormatResultDto(
    val text: String = "",
    val start: Int = 0,
    val end: Int = 0,
)

/**
 * Identifiant d'action de mise en forme, tel que renvoyé par
 * `App.formatActionsJSON()`. Le type existe pour que le compilateur empêche de
 * confondre une action avec un chemin de note — la liste elle-même n'est
 * jamais codée en dur.
 */
@JvmInline
value class FormatAction(val id: String)

/** Le champ `type` d'un drive, pour l'explication affichée à l'utilisateur. */
object DriveType {
    const val PERSONAL = "personal"
    const val PROJECT = "project"
    const val VIRTUAL = "virtual"
    const val MOUNTPOINT = "mountpoint"
}

/**
 * Une portion mise en forme dans le texte d'un [NoteBlockDto].
 *
 * [start] et [end] sont en **unités de code UTF-16**, comme partout ailleurs à
 * la frontière : ce sont exactement les indices de `String` en Kotlin, donc ils
 * se posent tels quels dans un `AnnotatedString`. Aucune conversion, dans
 * aucun sens.
 */
@Serializable
data class NoteSpanDto(
    val start: Int = 0,
    val end: Int = 0,
    val style: String = "",
    /** Destination, uniquement pour [SpanStyleId.LIEN]. */
    val href: String = "",
)

/**
 * Un bloc d'affichage de l'aperçu, tel que renvoyé par `renderNoteJSON`.
 *
 * Le modèle est **plat** : l'imbrication tient dans [depth] (listes) et
 * [quote] (citations). Il n'y a pas d'arbre à descendre pour dessiner une
 * liste, et les champs qui ne servent pas au [kind] du bloc restent à zéro.
 */
@Serializable
data class NoteBlockDto(
    val kind: String = "",
    val text: String = "",
    val spans: List<NoteSpanDto> = emptyList(),
    /** Titre : 1 à 6. */
    val level: Int = 0,
    /** Imbrication de liste, 0 au premier niveau. */
    val depth: Int = 0,
    /** Imbrication de citation, 0 hors citation. */
    val quote: Int = 0,
    /** Liste numérotée : le numéro à **afficher**, pas le rang. */
    val number: Int = 0,
    val checked: Boolean = false,
    /** Bloc de code : le langage annoncé, s'il y en a un. */
    val lang: String = "",
    val cells: List<String> = emptyList(),
    /** Ligne de tableau : c'est l'en-tête. */
    val header: Boolean = false,
    /**
     * Position UTF-16, dans le texte rendu, où commence le contenu du bloc :
     * le « [ » d'une tâche. `null` quand elle est inconnue (document, texte
     * brut, ligne de tableau) — zéro est une position valide.
     */
    val source: Int? = null,
    /**
     * Morceau qui continue le bloc précédent : Go découpe un paragraphe ou un
     * bloc de code trop long pour un seul `Text`. À coller au précédent, sans
     * marqueur de liste ni case.
     */
    val cont: Boolean = false,
)

/** Valeurs du champ `kind` d'un [NoteBlockDto]. */
object BlockKind {
    const val PARAGRAPHE = "paragraph"
    const val TITRE = "heading"
    const val PUCE = "bullet"
    const val NUMEROTE = "ordered"
    const val TACHE = "task"
    const val CODE = "code"
    const val TRAIT = "rule"
    const val IMAGE = "image"
    const val LIGNE_TABLEAU = "tablerow"

    /**
     * Fichier non interprété — un .txt — rendu tel quel.
     *
     * En blocs, et non en un seul : un bloc unique portant tout le fichier
     * faisait planter l'application au-delà de quelques centaines de ko, et ne
     * laissait rien à virtualiser à la LazyColumn.
     */
    const val BRUT = "plain"

    /**
     * Saut de page explicite d'un `.docx` ou d'un `.odt`.
     *
     * Sans champ : l'aperçu dessine un repère à sa place. Une note n'en produit
     * jamais — le Markdown n'a pas de saut de page.
     */
    const val SAUT_DE_PAGE = "pagebreak"
}

/** Valeurs du champ `style` d'un [NoteSpanDto]. */
object SpanStyleId {
    const val GRAS = "bold"
    const val ITALIQUE = "italic"
    const val BARRE = "strike"
    const val CODE = "code"
    const val LIEN = "link"

    /**
     * Souligné.
     *
     * Absent du Markdown, courant dans un traitement de texte : il ne vient
     * que des `.docx` et `.odt`, jamais d'une note. Une note ne peut donc pas
     * en produire, et le supprimer ici ne casserait rien de visible — jusqu'au
     * premier document ouvert.
     */
    const val SOULIGNE = "underline"

    /**
     * Surligné.
     *
     * Même origine que [SOULIGNE] : seulement les documents. La couleur du
     * document ne traverse pas la façade — un passage est marqué, ou il ne
     * l'est pas — donc l'aperçu choisit sa propre teinte.
     */
    const val SURLIGNE = "highlight"
}

/**
 * Réponse de `App.prepareEditJSON(...)` : une note prête pour le champ de
 * saisie.
 *
 * [text] porte les données en ligne remplacées par des jetons courts, et
 * [images] ce qui en a été retiré. **Les deux vont ensemble** : enregistrer
 * [text] sans repasser par `restoreImages` écrirait le texte allégé sur le
 * serveur, et l'image serait perdue dans la vraie note, sans message.
 *
 * [editable] reste faux quand le texte allégé porte encore un mot démesuré —
 * un fichier qui n'a rien à voir avec une image. La note s'ouvre alors en
 * aperçu seul : le champ de saisie ne survivrait pas à sa mise en page.
 */
@Serializable
data class PreparedEditDto(
    val text: String = "",
    val images: List<String> = emptyList(),
    val editable: Boolean = true,
    /** Plus longue suite de caractères sans espace, en unités UTF-16. */
    val longestWord: Int = 0,
)

/**
 * Réponse de `App.openEditJSON(...)` : comme [PreparedEditDto], mais les images
 * restent côté Go, sous l'identifiant [session].
 *
 * [session] est vide quand la note n'a aucune image. Elle se repasse telle
 * quelle à `writeEditedNote` pour chaque écriture, puis à `closeEdit`.
 */
@Serializable
data class OpenedEditDto(
    val session: String = "",
    val text: String = "",
    val editable: Boolean = true,
    /** Plus longue suite de caractères sans espace, en unités UTF-16. */
    val longestWord: Int = 0,
    val title: String = "",
)

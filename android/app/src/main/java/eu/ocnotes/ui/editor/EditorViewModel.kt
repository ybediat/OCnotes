package eu.ocnotes.ui.editor

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import eu.ocnotes.AppContainer
import eu.ocnotes.R
import eu.ocnotes.data.AnalyseNote
import eu.ocnotes.data.AppMode
import eu.ocnotes.data.BlockKind
import eu.ocnotes.data.FormatAction
import eu.ocnotes.data.NoteBlockDto
import eu.ocnotes.data.OCnotesException
import eu.ocnotes.data.OCnotesRepository
import eu.ocnotes.data.PoliceInterface
import eu.ocnotes.ui.common.MAX_OCCURRENCES
import eu.ocnotes.ui.common.Texte
import eu.ocnotes.ui.common.texte
import eu.ocnotes.ui.common.trouverOccurrences
import eu.ocnotes.sync.SyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class EditorUiState(
    val chemin: String = "",

    /**
     * Le texte **complet** de la note, tel que préparé à l'ouverture, puis tel
     * que photographié à la dernière bascule vers l'aperçu.
     *
     * Ce n'est **pas** la source de vérité pendant la saisie : celle-ci est
     * l'`Editable` du champ natif, qui ne traverse jamais cet état. Publier
     * 285 ko ici à chaque touche recomposerait l'écran pour rien ; le texte
     * n'est photographié qu'aux frontières qui en ont besoin — enregistrement
     * différé, retour, aperçu, mise en forme.
     */
    val document: String = "",

    val titre: String = "",
    val actions: List<FormatAction> = emptyList(),
    val chargement: Boolean = true,
    val modifie: Boolean = false,

    /**
     * Vrai de la première frappe jusqu'à ce que la file d'envoi se vide, la
     * dernière frappe écrite (voir [brouillonApres]).
     *
     * C'est lui, et non [modifie], qui affiche « brouillon local, envoi
     * programmé » : [modifie] repasse à faux à chaque enregistrement local,
     * toutes les 700 ms de calme, et le sous-titre apparaissait puis
     * disparaissait en faisant sauter le titre. Toujours faux en mode local,
     * où rien n'est jamais envoyé.
     */
    val brouillon: Boolean = false,
    val erreur: Texte? = null,

    /**
     * Vrai quand le contenu de la note a réellement été lu.
     *
     * Ce n'est pas l'inverse de [chargement], et c'est tout l'intérêt :
     * l'état initial porte un texte vide, et un chargement qui échoue le laisse
     * vide en repassant [chargement] à faux. Sans ce troisième état, quitter
     * l'écran à ce moment-là enregistrait cette chaîne vide **par-dessus la
     * note** — le cache la marquait modifiée, la synchronisation la poussait, et
     * une note qu'on n'avait même pas réussi à ouvrir se retrouvait effacée sur
     * le serveur, sans un message.
     */
    val charge: Boolean = false,

    /** Mode lecture : le texte est rendu, la saisie est suspendue. */
    val apercu: Boolean = false,

    /** Blocs de l'aperçu, recalculés à chaque bascule. */
    val blocs: List<NoteBlockDto> = emptyList(),

    /**
     * Révision du champ dont [blocs] est le rendu. Une case touchée n'écrit
     * que si le champ est encore à cette révision : sinon les positions des
     * blocs ne désignent plus rien de sûr.
     */
    val revisionApercu: Long = -1,

    /**
     * Fichier affiché tel quel — un .txt.
     *
     * La barre de mise en forme est alors masquée : y insérer du Markdown
     * écrirait des marqueurs que rien ne rendra jamais.
     */
    val texteBrut: Boolean = false,

    /**
     * Faux quand le fichier ne peut pas passer par un champ de saisie. Il
     * s'ouvre alors en aperçu, sans retour possible vers la saisie ;
     * [raisonLectureSeule] dit pourquoi.
     */
    val modifiable: Boolean = true,

    /** Pourquoi [modifiable] est faux ; sans objet sinon. */
    val raisonLectureSeule: RaisonLectureSeule = RaisonLectureSeule.MOT_TROP_LONG,

    /**
     * Encodage du fichier quand ce n'est pas de l'UTF-8 — « windows-1252 »,
     * « UTF-16LE »… — et `null` sinon.
     *
     * Affiché sous le titre : c'est ce qui explique d'avance qu'un emoji soit
     * refusé dans un fichier Windows-1252. Décide aussi du contrôle fait avant
     * de quitter, inutile en UTF-8, qui écrit tout.
     */
    val encodage: String? = null,

    /**
     * L'encodage dans lequel une note ouverte en aperçu pour [RaisonLectureSeule.ENCODAGE]
     * peut s'ouvrir quand même, sur un geste explicite ; `null` sinon.
     *
     * La détection doute parfois à tort — une note courte, trois accents
     * d'affilée. C'est l'utilisateur qui sait ce que contient son fichier.
     */
    val encodageForcable: String? = null,

    /**
     * Vrai quand [encodage] vient d'un choix retenu par le cache contre l'avis
     * de la détection — « Ouvrir quand même », ou un texte écrit ici que la
     * détection ne reconnaîtrait plus. Le menu propose alors d'y revenir.
     */
    val encodageForce: Boolean = false,

    /**
     * Nombre de rechargements de la note ([ouvrirQuandMeme],
     * [EditorViewModel.revenirALaDetection]).
     *
     * L'écran en fait la clé de ce qu'il retient du champ natif : sans elle, le
     * champ recréé restaurerait la photo du texte d'avant, décodé dans l'autre
     * encodage.
     */
    val chargements: Int = 0,

    /**
     * Vrai quand les notes ne vivent que sur cet appareil.
     *
     * Décide de la formulation d'un contenu introuvable : « rouvrez-la une
     * fois la connexion revenue » n'a pas de sens à écrire à quelqu'un qui n'a
     * pas de serveur — il n'y a pas de connexion à attendre.
     */
    val modeLocal: Boolean = false,
    val garderEcranAllumeLecture: Boolean = false,
    val garderEcranAllumeEdition: Boolean = false,
    /** Lu une fois à l'ouverture, comme les réglages d'écran allumé. */
    val saisieAutomatique: Boolean = true,
    /** Police de l'édition visuelle, `null` si l'option est désactivée. Lue à l'ouverture. */
    val policeVisuelle: PoliceInterface? = null,
) {
    /**
     * Vrai quand le texte saisi peut être écrit dans la note sans risquer de la
     * remplacer par autre chose qu'elle-même.
     *
     * Deux conditions, deux raisons distinctes : [charge] dit qu'il y a bien un
     * contenu derrière ce qui s'affiche, [modifiable] qu'il n'a pas été allégé
     * pour tenir dans un champ de saisie.
     *
     * La règle vit sur l'état plutôt que dans le ViewModel pour être vérifiable
     * sans appareil ni Robolectric : c'est une fonction de quatre booléens, et
     * la course qu'elle protège — sortir de l'écran pendant le chargement —
     * n'est pas reproductible à la main.
     */
    val enregistrable: Boolean get() = charge && modifiable
}

/**
 * La barre de recherche ouverte.
 *
 * [terme] est ce qui est tapé, [termeCherche] le terme dont viennent les
 * résultats : ils diffèrent le temps d'un calcul. [enApercu] dit d'où viennent
 * les résultats — [plage] et [revision] en saisie, [occurrenceApercu] en
 * aperçu. [deplacement] change à chaque occurrence montrée, même identique à la
 * précédente : « suivant » sur une occurrence unique la ramène à l'écran.
 * [defiler] est faux quand la recherche a été refaite après une frappe dans la
 * note : l'occurrence est remarquée, mais le champ ne quitte pas le curseur.
 */
data class RechercheOuverte(
    val terme: String = "",
    val termeCherche: String? = null,
    val total: Int = 0,
    val plafond: Boolean = false,
    val indice: Int = -1,
    val enApercu: Boolean = false,
    val revision: Long = -1,
    val plage: IntRange? = null,
    val occurrenceApercu: OccurrenceApercu? = null,
    val deplacement: Int = 0,
    val defiler: Boolean = true,
) {
    /** Un terme cherché qui ne trouve rien : le champ prend la couleur d'erreur. */
    val aucune: Boolean get() = terme.isNotEmpty() && termeCherche == terme && total == 0
}

/**
 * Ce qui tient un fichier hors du champ de saisie. Le bandeau de l'aperçu dit
 * la cause plutôt que la mécanique.
 */
enum class RaisonLectureSeule {
    /** Un mot si long qu'un champ de saisie ne survivrait pas à sa mise en page. */
    MOT_TROP_LONG,

    /** Un document Office, lu et analysé par Go. */
    DOCUMENT,

    /** Un fichier texte de configuration ou de données, que l'application n'écrit pas. */
    FORMAT_TEXTE,

    /** Le serveur autorise la lecture du fichier, mais pas sa modification. */
    AUTORISATION,

    /**
     * Un contenu qui n'est pas de l'UTF-8 valide. Passé par une chaîne, il
     * perdrait ses accents au premier enregistrement.
     */
    ENCODAGE,
}

/**
 * Le brouillon reste annoncé tant qu'il reste à écrire ([EditorUiState.modifie])
 * ou à envoyer ([enAttente], la file du profil). Une passe de synchronisation
 * qui vide la file l'éteint, même l'éditeur ouvert.
 */
internal fun brouillonApres(etat: EditorUiState, enAttente: Int): Boolean =
    etat.brouillon && (etat.modifie || enAttente > 0)

/**
 * Les blocs après la bascule de la tâche dont la case est à [source].
 *
 * Seul `checked` change, sans nouveau rendu : la bascule remplace un caractère
 * par un caractère, donc les positions de tous les blocs restent justes.
 */
internal fun basculerTacheDansBlocs(blocs: List<NoteBlockDto>, source: Int): List<NoteBlockDto> =
    blocs.map { bloc ->
        if (bloc.kind == BlockKind.TACHE && bloc.source == source) bloc.copy(checked = !bloc.checked) else bloc
    }

/**
 * Vrai quand l'enregistrement différé qui arrive porte une révision déjà en
 * cours d'écriture : le relancer annulerait l'écriture en cours pour refaire
 * la même. Arrive quand on passe en aperçu moins de 700 ms après la dernière
 * frappe — le passage enregistre tout de suite, puis le délai expire.
 */
internal fun enregistrementDejaEnCours(actif: Boolean, revisionEnCours: Long, revision: Long): Boolean =
    actif && revisionEnCours == revision

/** Garde pure du chemin natif : aucune ouverture ou révision périmée n'écrit. */
internal fun doitEnregistrerInstantaneNatif(
    etat: EditorUiState,
    revisionCourante: Long,
    instantane: InstantaneEditeurNatif,
): Boolean = etat.modifie &&
    etat.enregistrable &&
    revisionCourante == instantane.revision

/**
 * Éditeur d'une note.
 *
 * Deux règles à ne pas perdre de vue :
 *
 *  - **`WriteNote` n'échoue jamais faute de réseau.** L'écriture va dans le
 *    cache local et la file persistée. Aucun message d'erreur réseau ne doit
 *    apparaître à l'enregistrement, il n'y a rien à signaler.
 *  - **Les bornes de sélection ne subissent aucune conversion.** `EditText` et
 *    Go comptent tous les deux en unités de code UTF-16 ; convertir en octets
 *    déplacerait le curseur dès la première lettre accentuée.
 */
class EditorViewModel(
    private val chemin: String,
    private val repository: OCnotesRepository,
    private val syncScheduler: SyncScheduler,
    private val applicationScope: CoroutineScope,
    garderEcranAllumeLecture: Boolean = false,
    garderEcranAllumeEdition: Boolean = false,
    saisieAutomatique: Boolean = true,
    policeVisuelle: PoliceInterface? = null,
) : ViewModel() {

    private val nom = chemin.substringAfterLast('/')

    // La frontière de formats vit dans Go. La poser avant le chargement évite
    // qu'un .docx passe par ReadNote, où sa chaîne binaire serait abîmée avant
    // d'atteindre RenderFileJSON — et qu'un .yaml atteigne un champ de saisie.
    private val lectureSeuleFormat: RaisonLectureSeule? = when {
        repository.isDocument(nom) -> RaisonLectureSeule.DOCUMENT
        repository.isReadOnly(nom) -> RaisonLectureSeule.FORMAT_TEXTE
        else -> null
    }

    // Le format se demande à Go, et dès la construction : la question se pose
    // avant qu'il y ait le moindre bloc à regarder, ne serait-ce que pour un
    // fichier vide. C'est aussi ce qui évite de recopier la liste des
    // extensions ici, où elle divergerait au premier format ajouté.
    private val _uiState = MutableStateFlow(
        EditorUiState(
            chemin = chemin,
            texteBrut = lectureSeuleFormat != RaisonLectureSeule.DOCUMENT && repository.isPlainText(nom),
            garderEcranAllumeLecture = garderEcranAllumeLecture,
            garderEcranAllumeEdition = garderEcranAllumeEdition,
            saisieAutomatique = saisieAutomatique,
            policeVisuelle = policeVisuelle,
            // Lu une fois à l'ouverture, comme le format : le mode
            // ne change pas pendant qu'une note est en train de s'éditer.
            modeLocal = repository.mode.value == AppMode.LOCAL,
        ),
    )
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    /**
     * Version du contenu, incrémentée par le `TextWatcher` du champ natif.
     *
     * Elle écarte un résultat asynchrone périmé et décide qu'un instantané est
     * encore le bon à écrire. Gardée hors de [uiState] : elle change à chaque
     * frappe, et l'y publier recomposait tout l'écran à chaque caractère.
     * L'écran ne la lit que dans une coroutine, pour l'enregistrement différé.
     */
    private val _revisionNative = MutableStateFlow(0L)
    val revisionNative: StateFlow<Long> = _revisionNative.asStateFlow()

    /**
     * Le plan affiché dans sa feuille, `null` feuille fermée. Hors de
     * [uiState] : il ne vit que le temps de la feuille, et un plan gardé au-delà
     * serait périmé à la première frappe.
     */
    private val _plan = MutableStateFlow<PlanOuvert?>(null)
    val plan: StateFlow<PlanOuvert?> = _plan.asStateFlow()
    private var calculPlan: Job? = null

    private var enregistrement: Job? = null

    /** Révision qu'écrit [enregistrement], tant qu'il tourne. */
    private var revisionEnregistrement = Long.MIN_VALUE
    private var revisionNativeDeSortie: Long? = null
    private var instantaneNatifConserve: InstantaneEditeurNatif? = null

    /** Dernière écriture lancée en portée applicative, que la fermeture attend. */
    private var ecritureDeSortie: Job? = null

    /**
     * Session d'édition côté Go, qui garde les images retirées du texte.
     *
     * Vide quand la note n'en a pas. Les images ne traversent plus la
     * frontière : [ecrire] passe cet identifiant, Go restitue et écrit.
     */
    private var sessionEdition: String = ""

    /**
     * Sérialise les écritures et la fermeture de session.
     *
     * Une écriture automatique annulée continue de s'exécuter côté Go : sans ce
     * verrou, elle pouvait atterrir **après** l'écriture de sortie, plus
     * récente, et la recouvrir. Le verrou et [revisionEcrite] rangent les
     * écritures dans l'ordre des révisions.
     */
    private val verrouEcriture = Mutex()
    private var revisionEcrite = Long.MIN_VALUE

    init {
        viewModelScope.launch { charger() }

        // La barre d'outils est construite à partir de la liste renvoyée par
        // Go : ajouter une action côté cœur suffit à la faire apparaître ici.
        viewModelScope.launch {
            val actions = runCatching { repository.formatActions() }.getOrDefault(emptyList())
            _uiState.update { it.copy(actions = actions) }
        }

        // Le Worker de synchronisation partage ce dépôt : quand sa passe vide
        // la file, l'envoi annoncé a eu lieu.
        viewModelScope.launch {
            repository.pendingCount.collect { enAttente ->
                _uiState.update { it.copy(brouillon = brouillonApres(it, enAttente)) }
            }
        }
    }

    /**
     * Lit la note et prépare l'écran : en saisie si elle peut l'être, en aperçu
     * sinon. Relancé par [ouvrirQuandMeme] une fois l'encodage choisi.
     */
    private suspend fun charger() {
        try {
            val lectureSeule = lectureSeuleFormat ?: repository.capabilities(chemin)
                .takeUnless { it.canWrite }
                ?.let { RaisonLectureSeule.AUTORISATION }
            if (lectureSeule != null) {
                ouvrirEnApercu(lectureSeule)
            } else {
                val contenu = try {
                    repository.readNote(chemin)
                } catch (e: OCnotesException) {
                    // Go refuse de livrer en saisie un contenu dont il ne
                    // reconnaît pas l'encodage avec certitude : le réécrire
                    // pourrait l'abîmer. L'aperçu, lu en octets côté Go, n'a
                    // pas ce risque, et le bandeau propose d'ouvrir quand même.
                    if (e.code != CODE_NON_UTF8) throw e
                    ouvrirEnApercu(RaisonLectureSeule.ENCODAGE)
                    return
                }

                // Les images en ligne sortent du texte avant qu'il n'atteigne
                // le champ de saisie, et n'y reviennent qu'à l'écriture. Sans
                // cette étape, une note contenant une photo insérée depuis
                // l'interface web fait tuer l'application par le système.
                // Les images restent côté Go, sous `sessionEdition`.
                val prepare = repository.openEdit(nom, contenu)
                sessionEdition = prepare.session
                val encodage = repository.noteEncoding(chemin).takeUnless { it == ENCODAGE_UTF8 }
                // Un choix retenu contre l'avis de la détection ne peut se
                // lire qu'en dehors de l'UTF-8 : inutile de redemander à Go de
                // redécoder et de revérifier le contenu pour une note qui
                // s'affiche déjà en UTF-8.
                val encodageForce = encodage != null && repository.encodingOverridden(chemin)

                // `update` prend une lambda non suspendue : tout appel à la
                // façade se fait avant, jamais dedans.
                val titre = prepare.title
                val blocs = if (prepare.editable) {
                    emptyList()
                } else {
                    repository.renderNote(nom, prepare.text)
                }
                _uiState.update {
                    it.copy(
                        chargement = false,
                        charge = true,
                        document = prepare.text,
                        titre = titre,
                        modifiable = prepare.editable,
                        raisonLectureSeule = RaisonLectureSeule.MOT_TROP_LONG,
                        encodage = encodage,
                        encodageForce = encodageForce,
                        // Une note inaffichable en saisie s'ouvre directement
                        // en lecture : c'est le seul mode qui tienne.
                        apercu = !prepare.editable,
                        blocs = blocs,
                    )
                }
            }
        } catch (e: OCnotesException) {
            _uiState.update { it.copy(chargement = false, erreur = e.texte()) }
        }
    }

    /**
     * Ouvre en saisie, dans l'encodage deviné, une note que la détection
     * n'osait pas affirmer. Le choix est retenu par le cache pour ce contenu :
     * il vaut aux ouvertures suivantes, jusqu'à ce que le fichier change
     * ailleurs.
     */
    fun ouvrirQuandMeme() {
        viewModelScope.launch {
            try {
                repository.forceEncoding(chemin)
            } catch (e: OCnotesException) {
                _uiState.update { it.copy(erreur = e.texte()) }
                return@launch
            }
            recharger()
        }
    }

    /**
     * Défait [ouvrirQuandMeme] : la note s'en remet de nouveau à la détection,
     * et rouvre en aperçu si celle-ci doutait.
     *
     * Les modifications en cours partent d'abord, dans l'encodage choisi :
     * recharger sans les écrire les perdrait. Si leur écriture est refusée —
     * un caractère que cet encodage ne sait pas écrire —, on s'arrête là, avec
     * le message ; rien n'est oublié.
     */
    fun revenirALaDetection(instantane: InstantaneEditeurNatif?) {
        viewModelScope.launch {
            if (instantane != null && doitEnregistrerInstantaneNatif(_uiState.value, _revisionNative.value, instantane)) {
                enregistrement?.cancel()
                ecrire(instantane.texte, instantane.revision)
                if (_uiState.value.modifie) return@launch
                syncScheduler.syncAfterLocalChange()
            }
            try {
                repository.resetEncoding(chemin)
            } catch (e: OCnotesException) {
                _uiState.update { it.copy(erreur = e.texte()) }
                return@launch
            }
            recharger()
        }
    }

    /**
     * Relit la note depuis le début, après un changement d'encodage.
     *
     * La session d'images est fermée d'abord : le texte relu en ouvrira une
     * neuve, et l'ancienne ne servirait plus à rien. La photo du champ est
     * oubliée avant et après le rechargement — le détachement de l'ancien
     * champ, qui a lieu entre les deux, la reposerait sinon.
     */
    private suspend fun recharger() {
        val session = sessionEdition
        verrouEcriture.withLock {
            if (session.isNotEmpty()) {
                sessionEdition = ""
                runCatching { repository.closeEdit(session) }
            }
            // La session native qui va suivre repart de la révision 0
            // (EditeurNatif.attacher). Sans cette remise à zéro, ces deux
            // filigranes resteraient au-dessus des révisions de la nouvelle
            // session et `ecrire` rejetterait en silence tout enregistrement
            // jusqu'à ce que la révision les rattrape.
            revisionEcrite = Long.MIN_VALUE
        }
        revisionNativeDeSortie = null
        instantaneNatifConserve = null
        _revisionNative.value = 0
        remplacerAnalyse(null)
        _uiState.update {
            it.copy(
                chargement = true,
                charge = false,
                modifie = false,
                brouillon = false,
                encodage = null,
                encodageForce = false,
                encodageForcable = null,
                chargements = it.chargements + 1,
            )
        }
        charger()
        instantaneNatifConserve = null
    }

    /**
     * Ouvre le fichier en aperçu seul, lu et rendu côté Go.
     *
     * Ni le contenu ni un champ de saisie ne traversent cette branche : seuls
     * les blocs d'affichage passent la frontière. [charge] reste vrai pour que
     * l'écran s'affiche, et [modifiable] faux ferme toute écriture — voir
     * [EditorUiState.enregistrable].
     */
    private suspend fun ouvrirEnApercu(raison: RaisonLectureSeule) {
        val blocs = repository.renderFile(chemin)
        val titre = repository.titleOf(nom, "")
        val encodageForcable = if (raison == RaisonLectureSeule.ENCODAGE) {
            repository.forcibleEncoding(chemin)
        } else {
            null
        }
        _uiState.update {
            it.copy(
                chargement = false,
                charge = true,
                titre = titre,
                modifiable = false,
                raisonLectureSeule = raison,
                apercu = true,
                blocs = blocs,
                encodageForcable = encodageForcable,
            )
        }
    }

    /**
     * Signal léger du TextWatcher : aucun texte complet ne traverse ici.
     *
     * Seule la première frappe d'une rafale change [uiState] : les suivantes
     * produisent un état égal, que le `StateFlow` ne republie pas.
     */
    fun signalerMutationNative(revision: Long) {
        if (!_uiState.value.enregistrable) return
        _uiState.update { it.copy(modifie = true, brouillon = !it.modeLocal) }
        _revisionNative.value = revision
    }

    /**
     * Dernière photographie immuable prise à une frontière de la session.
     *
     * Le ViewModel survit à une recréation d'activité, contrairement au
     * `remember` de l'écran. Il ne retient jamais le champ Android ni son
     * contexte : seulement la String, la sélection et le défilement nécessaires
     * pour reconstruire exactement la surface après une rotation.
     */
    fun instantaneNatifConserve(): InstantaneEditeurNatif? = instantaneNatifConserve

    private fun conserverInstantaneNatif(instantane: InstantaneEditeurNatif) {
        if (revisionNativeToujoursCourante(instantane.revision, _revisionNative.value)) {
            instantaneNatifConserve = instantane
        }
    }

    /**
     * Reçoit l'unique String immuable photographiée par la composition.
     *
     * [survivreEcran] réserve la portée applicative au retour et au détachement ;
     * l'expiration normale reste annulable avec le ViewModel.
     */
    fun enregistrerInstantaneNatif(
        instantane: InstantaneEditeurNatif,
        survivreEcran: Boolean,
    ) {
        conserverInstantaneNatif(instantane)
        val etat = _uiState.value
        if (!doitEnregistrerInstantaneNatif(etat, _revisionNative.value, instantane)) return
        // Le retour et le détachement portent la même photo à la même révision :
        // la seconde écriture pérenne n'a rien à faire. Ce court-circuit précède
        // `cancel()`, sinon la première serait tuée sans jamais être relancée.
        if (survivreEcran && revisionNativeDeSortie == instantane.revision) return
        if (survivreEcran) revisionNativeDeSortie = instantane.revision
        // Même photo déjà en cours d'écriture : rien à refaire.
        if (!survivreEcran &&
            enregistrementDejaEnCours(enregistrement?.isActive == true, revisionEnregistrement, instantane.revision)
        ) {
            return
        }

        enregistrement?.cancel()
        val portee = if (survivreEcran) applicationScope else viewModelScope
        val travail = portee.launch {
            ecrire(instantane.texte, instantane.revision)
            syncScheduler.syncAfterLocalChange()
        }
        if (survivreEcran) {
            ecritureDeSortie = travail
        } else {
            enregistrement = travail
            revisionEnregistrement = instantane.revision
        }
    }

    data class FormatNatifApplique(
        val revisionSource: Long,
        val remplacement: RemplacementNatif,
        val selection: SelectionEditeurNatif,
    )

    /** L'analyse de la note affichée, avec la révision du texte analysé. */
    internal class AnalyseCourante(
        val revision: Long,
        val note: AnalyseNote,
        val balises: Balises,
        /** Vide quand l'édition visuelle est désactivée. */
        val visuelle: CarteVisuelle,
    )

    private val _analyse = MutableStateFlow<AnalyseCourante?>(null)
    internal val analyse: StateFlow<AnalyseCourante?> = _analyse.asStateFlow()
    private val verrouAnalyse = Mutex()

    /**
     * Analyse le texte affiché, ou rend l'analyse déjà faite à cette révision.
     * `null` si le texte a changé entre-temps, ou s'il n'a pas pu être lu : la
     * note se passe alors de coloration, pas de saisie.
     */
    internal suspend fun analyser(texte: String, revision: Long): AnalyseCourante? = verrouAnalyse.withLock {
        val chargement = _uiState.value.chargements
        fun perimee() = revision != _revisionNative.value || chargement != _uiState.value.chargements
        if (perimee()) return@withLock null
        _analyse.value?.let { if (it.revision == revision) return@withLock it }

        val sansVisuel = _uiState.value.policeVisuelle == null
        // D'une traite hors du thread principal : à l'ouverture, la mise en
        // page le bloque longtemps, et chaque retour y attendrait son tour.
        // Le décodage d'une grosse note prendrait aussi une part d'image.
        val nouvelle = try {
            withContext(NonCancellable + Dispatchers.Default) {
                val note = repository.analyserNote(nom, texte)
                val visuelle = if (sansVisuel) CarteVisuelle.AUCUNE else CarteVisuelle.lire(note.carte)
                AnalyseCourante(revision, note, Balises.lire(note.carte), visuelle)
            }
        } catch (e: OCnotesException) {
            Log.w(TAG, "analyse impossible", e) // i18n-ok : trace de diagnostic
            return@withLock null
        }
        if (perimee()) {
            nouvelle.note.fermer()
            return@withLock null
        }
        nouvelle.also(::remplacerAnalyse)
    }

    private fun remplacerAnalyse(nouvelle: AnalyseCourante?) {
        val ancienne = _analyse.value
        _analyse.value = nouvelle
        ancienne?.note?.fermer()
    }

    /**
     * Applique une action de mise en forme au texte affiché, photographié dans
     * [instantane].
     *
     * Le calcul se fait sur l'analyse de la note, la même que celle de l'aperçu
     * et des boutons surlignés. Les bornes de sélection partent et reviennent
     * telles quelles : Android et Go comptent tous deux en unités UTF-16.
     */
    fun appliquer(
        action: FormatAction,
        instantane: InstantaneEditeurNatif,
        onAppliquer: (FormatNatifApplique) -> Unit,
    ) {
        viewModelScope.launch {
            try {
                val analyse = analyser(instantane.texte, instantane.revision) ?: return@launch
                val edition = repository.formater(
                    analyse.note,
                    start = instantane.selection.debut,
                    end = instantane.selection.fin,
                    action = action,
                )
                // Hors du thread principal : une action sur toute la note en
                // relit la plus grande part.
                val local = withContext(Dispatchers.Default) {
                    calculerRemplacementNatif(
                        instantane.texte.substring(edition.from, edition.to),
                        edition.text,
                    )
                }
                if (!revisionNativeToujoursCourante(instantane.revision, _revisionNative.value)) {
                    return@launch
                }
                onAppliquer(
                    FormatNatifApplique(
                        revisionSource = instantane.revision,
                        remplacement = RemplacementNatif(
                            debut = local.debut + edition.from,
                            fin = local.fin + edition.from,
                            texte = local.texte,
                        ),
                        selection = SelectionEditeurNatif(edition.start, edition.end),
                    ),
                )
            } catch (e: OCnotesException) {
                // Une frappe pendant le calcul a remplacé l'analyse : rien à dire.
                if (!revisionNativeToujoursCourante(instantane.revision, _revisionNative.value)) return@launch
                // Une action inconnue est un bug de version, pas une panne :
                // on le dit sans dramatiser et sans toucher au texte.
                _uiState.update { it.copy(erreur = e.texte()) }
            }
        }
    }

    /**
     * Bascule entre saisie et aperçu.
     *
     * Le rendu part du **texte affiché**, pas du fichier : l'aperçu montre donc
     * ce que l'utilisateur vient de taper, avant même que l'enregistrement
     * différé se déclenche. C'est aussi pourquoi il est refait à chaque
     * bascule plutôt que gardé en cache.
     *
     * `renderNote` ne touche ni réseau ni disque : l'aperçu s'ouvre hors
     * connexion comme le reste.
     */
    fun basculerApercu(instantane: InstantaneEditeurNatif?) {
        // Une note non modifiable n'a pas d'autre mode : la bascule ne mène
        // nulle part, et proposer un retour vers la saisie serait un piège.
        if (!_uiState.value.modifiable) return
        if (_uiState.value.apercu) {
            _uiState.update { it.copy(apercu = false) }
            return
        }
        if (instantane == null || instantane.revision != _revisionNative.value) return
        // Le champ survit à l'aperçu, masqué : aucun détachement n'enregistre
        // plus au passage. Sans cet appel, la frappe des 700 dernières
        // millisecondes attendrait le délai de l'enregistrement différé alors
        // qu'on vient de quitter la saisie.
        enregistrerInstantaneNatif(instantane, survivreEcran = false)
        rendreApercu(instantane)
    }

    /**
     * Une case de l'aperçu vient d'être basculée dans le champ, qui est passé à
     * [revision]. L'aperçu suit sans nouveau rendu ; l'enregistrement, lui,
     * part du signal de mutation du champ, comme pour une frappe.
     */
    fun caseBasculee(source: Int, revision: Long) {
        _uiState.update { courant ->
            if (!courant.apercu || !revisionNativeToujoursCourante(revision, _revisionNative.value)) {
                courant
            } else {
                courant.copy(
                    blocs = basculerTacheDansBlocs(courant.blocs, source),
                    revisionApercu = revision,
                )
            }
        }
    }

    /**
     * Refait le rendu de l'aperçu depuis le champ, quand une case touchée n'a
     * pas pu être écrite : le rendu affiché ne correspondait plus au texte.
     *
     * [apresRendu] reçoit les nouveaux blocs et leur révision, sur le thread
     * principal, une fois l'aperçu publié : l'écran y rejoue le toucher sur
     * la tâche retrouvée, pour qu'il ne soit pas perdu.
     */
    fun rafraichirApercu(
        instantane: InstantaneEditeurNatif?,
        apresRendu: ((List<NoteBlockDto>, Long) -> Unit)? = null,
    ) {
        if (!_uiState.value.apercu || !_uiState.value.modifiable) return
        if (instantane == null || instantane.revision != _revisionNative.value) return
        rendreApercu(instantane, apresRendu)
    }

    private fun rendreApercu(
        instantane: InstantaneEditeurNatif,
        apresRendu: ((List<NoteBlockDto>, Long) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            try {
                val blocs = repository.renderNote(nom, instantane.texte)
                var publie = false
                _uiState.update { courant ->
                    if (!revisionNativeToujoursCourante(instantane.revision, _revisionNative.value)) {
                        publie = false
                        courant
                    } else {
                        publie = true
                        courant.copy(
                            document = instantane.texte,
                            apercu = true,
                            blocs = blocs,
                            revisionApercu = instantane.revision,
                        )
                    }
                }
                // Rien n'est rejoué sur un rendu écarté : il ne décrit plus le champ.
                if (publie) apresRendu?.invoke(blocs, instantane.revision)
            } catch (e: OCnotesException) {
                _uiState.update { it.copy(erreur = e.texte()) }
            }
        }
    }

    /**
     * Ouvre le plan depuis l'aperçu : ses blocs sont déjà là, rien à rendre.
     * [elementVisible] est le premier élément visible de la liste, qui décide
     * de la section mise en évidence.
     */
    fun ouvrirPlanApercu(elementVisible: Int) {
        val etat = _uiState.value
        if (!etat.apercu || etat.texteBrut) return
        val entrees = planDepuisBlocs(etat.blocs)
        val reperes = entrees.map { indiceElement(etat.blocs, it.indiceBloc) }
        _plan.value = PlanOuvert(
            entrees = entrees,
            courante = sectionCourante(reperes, elementVisible),
            enApercu = true,
            revision = etat.revisionApercu,
        )
    }

    /**
     * Ouvre le plan depuis la saisie : Go analyse le texte du champ comme pour
     * la bascule vers l'aperçu, mais n'en renvoie que les titres
     * (`OutlineNoteJSON`), décodés hors du thread principal ; le plan n'est
     * publié que si le champ n'a pas bougé entre-temps. [repere] est la
     * position du champ où l'on se trouve (voir `SessionEditeurNatif.repereVisible`).
     *
     * Une entrée sans position n'est pas proposée : en saisie, on ne saurait
     * pas où sauter, et chercher le titre dans le texte serait une règle de
     * Markdown en Kotlin.
     */
    fun ouvrirPlanSaisie(instantane: InstantaneEditeurNatif?, repere: Int) {
        val etat = _uiState.value
        if (etat.apercu || !etat.modifiable || etat.texteBrut) return
        if (instantane == null || instantane.revision != _revisionNative.value) return
        calculPlan?.cancel()
        calculPlan = viewModelScope.launch {
            val debut = System.nanoTime()
            try {
                // Les titres seuls : le rendu complet faisait décoder ~1 100
                // blocs pour en garder 300, plus d'une demi-seconde sur 296 ko.
                val blocs = repository.outlineNote(nom, instantane.texte)
                if (!revisionNativeToujoursCourante(instantane.revision, _revisionNative.value)) return@launch
                val entrees = planDepuisBlocs(blocs).filter { it.source != null }
                Log.i(TAG, "plan en saisie : ${(System.nanoTime() - debut) / 1_000_000} ms, ${instantane.texte.length} caractères, ${entrees.size} titres") // i18n-ok : mesure
                _plan.value = PlanOuvert(
                    entrees = entrees,
                    courante = sectionCourante(entrees.map { it.source }, repere),
                    enApercu = false,
                    revision = instantane.revision,
                )
            } catch (e: OCnotesException) {
                _uiState.update { it.copy(erreur = e.texte()) }
            }
        }
    }

    /** Ferme la feuille du plan, et abandonne un rendu encore en cours. */
    fun fermerPlan() {
        calculPlan?.cancel()
        _plan.value = null
    }

    // --- Recherche dans la note --------------------------------------------
    //
    // Le ViewModel garde le terme, l'occurrence courante et leur nombre : ils
    // survivent à une rotation. Les occurrences elles-mêmes restent hors de
    // `uiState` — 5 000 plages n'ont pas à recomposer l'écran — et le texte
    // cherché n'est qu'une photo prise aux frontières (ouverture, terme
    // changé, calme après une frappe), jamais à chaque touche. Le terme n'est
    // ni journalisé ni versé au diagnostic.

    private val _recherche = MutableStateFlow<RechercheOuverte?>(null)

    /** La barre de recherche, `null` fermée. */
    val recherche: StateFlow<RechercheOuverte?> = _recherche.asStateFlow()

    private val _surlignageApercu = MutableStateFlow<SurlignageApercu?>(null)

    /** Les occurrences de l'aperçu par élément, que l'aperçu surligne à mesure qu'il dessine. */
    val surlignageApercu: StateFlow<SurlignageApercu?> = _surlignageApercu.asStateFlow()

    private var occurrencesSaisie: List<IntRange> = emptyList()
    private var occurrencesApercu: List<OccurrenceApercu> = emptyList()
    private var calculRecherche: Job? = null

    fun ouvrirRecherche() {
        if (_recherche.value == null) _recherche.value = RechercheOuverte()
    }

    /** Le terme tapé. Les résultats d'avant restent affichés jusqu'au calcul suivant. */
    fun changerTermeRecherche(terme: String) {
        _recherche.update { it?.copy(terme = terme) }
    }

    /**
     * Cherche le terme courant dans la photo [instantane] du champ, hors du
     * thread principal.
     *
     * L'occurrence courante est la première à partir de la courante d'avant —
     * on affine un terme sans être renvoyé en haut de la note —, ou, en
     * arrivant de l'aperçu, de [depuis], la position visible du champ.
     * Un résultat est écarté si le champ ou le terme ont bougé entre-temps :
     * l'écran recherche alors de lui-même.
     *
     * [defiler] faux : la recherche suit une frappe dans la note, le champ ne
     * doit pas sauter loin de là où l'on tape.
     */
    fun chercherSaisie(instantane: InstantaneEditeurNatif?, depuis: Int, defiler: Boolean = true) {
        val ouverte = _recherche.value ?: return
        if (instantane == null || instantane.revision != _revisionNative.value) return
        val terme = ouverte.terme
        val repere = (ouverte.plage?.takeIf { !ouverte.enApercu }?.first ?: depuis).toLong()
        calculRecherche?.cancel()
        calculRecherche = viewModelScope.launch {
            val (trouvees, fenetre) = withContext(Dispatchers.Default) {
                val depuisLeHaut = trouverOccurrences(instantane.texte, terme, MAX_OCCURRENCES + 1)
                // Au plafond, si l'on lit au-delà de la dernière occurrence
                // retenue, la fenêtre repart du repère : sans cela on était
                // renvoyé en haut, et la suite de la note restait hors d'atteinte.
                val derniere = depuisLeHaut.getOrNull(MAX_OCCURRENCES - 1)
                if (depuisLeHaut.size > MAX_OCCURRENCES && derniere != null && derniere.first < repere) {
                    trouverOccurrences(instantane.texte, terme, MAX_OCCURRENCES + 1, repere.toInt()) to true
                } else {
                    depuisLeHaut to false
                }
            }
            val courante = _recherche.value ?: return@launch
            if (courante.terme != terme) return@launch
            if (!revisionNativeToujoursCourante(instantane.revision, _revisionNative.value)) return@launch
            occurrencesSaisie = trouvees.take(MAX_OCCURRENCES)
            occurrencesApercu = emptyList()
            _surlignageApercu.value = null
            val indice = premiereApres(occurrencesSaisie, repere) { it.first.toLong() }
            _recherche.value = courante.copy(
                termeCherche = terme,
                total = occurrencesSaisie.size,
                // Une fenêtre partie du repère laisse des occurrences avant
                // elle : le compte est un minimum.
                plafond = fenetre || trouvees.size > MAX_OCCURRENCES,
                indice = indice,
                enApercu = false,
                revision = instantane.revision,
                plage = occurrencesSaisie.getOrNull(indice),
                occurrenceApercu = null,
                deplacement = courante.deplacement + 1,
                defiler = defiler,
            )
        }
    }

    /**
     * Cherche le terme courant dans les blocs affichés par l'aperçu, hors du
     * thread principal. [depuis] est le premier élément visible de la liste,
     * qui sert quand on arrive de la saisie.
     */
    fun chercherApercu(depuis: Int) {
        val ouverte = _recherche.value ?: return
        val etat = _uiState.value
        if (!etat.apercu) return
        val terme = ouverte.terme
        val blocs = etat.blocs
        val repere = ouverte.occurrenceApercu?.takeIf { ouverte.enApercu }
            ?.let { repereApercu(it.element, it.plage.first) }
            ?: repereApercu(depuis)
        calculRecherche?.cancel()
        calculRecherche = viewModelScope.launch {
            val (trouvees, fenetre) = withContext(Dispatchers.Default) {
                val depuisLeHaut = occurrencesApercu(blocs, terme, MAX_OCCURRENCES + 1)
                // Même fenêtre qu'en saisie : au plafond, on part du repère
                // s'il est au-delà de la dernière occurrence retenue.
                val derniere = depuisLeHaut.getOrNull(MAX_OCCURRENCES - 1)
                if (depuisLeHaut.size > MAX_OCCURRENCES && derniere != null &&
                    repereApercu(derniere.element, derniere.plage.first) < repere
                ) {
                    occurrencesApercu(blocs, terme, MAX_OCCURRENCES + 1, repere) to true
                } else {
                    depuisLeHaut to false
                }
            }
            val parElement = trouvees.take(MAX_OCCURRENCES).groupBy { it.element }
            val courante = _recherche.value ?: return@launch
            if (courante.terme != terme || _uiState.value.blocs !== blocs) return@launch
            occurrencesApercu = trouvees.take(MAX_OCCURRENCES)
            occurrencesSaisie = emptyList()
            val indice = premiereApres(occurrencesApercu, repere) { repereApercu(it.element, it.plage.first) }
            val occurrence = occurrencesApercu.getOrNull(indice)
            _surlignageApercu.value = SurlignageApercu(parElement, occurrence)
            _recherche.value = courante.copy(
                termeCherche = terme,
                total = occurrencesApercu.size,
                plafond = fenetre || trouvees.size > MAX_OCCURRENCES,
                indice = indice,
                enApercu = true,
                plage = null,
                occurrenceApercu = occurrence,
                deplacement = courante.deplacement + 1,
                defiler = true,
            )
        }
    }

    /** « Suivant » ([pas] = 1) ou « précédent » (-1), en boucle. */
    fun occurrenceVoisine(pas: Int) {
        val ouverte = _recherche.value ?: return
        val indice = indiceVoisin(ouverte.indice, ouverte.total, pas)
        if (indice < 0) return
        if (ouverte.enApercu) {
            val occurrence = occurrencesApercu.getOrNull(indice) ?: return
            _surlignageApercu.update { it?.copy(courante = occurrence) }
            _recherche.value = ouverte.copy(
                indice = indice,
                occurrenceApercu = occurrence,
                deplacement = ouverte.deplacement + 1,
                defiler = true,
            )
        } else {
            val plage = occurrencesSaisie.getOrNull(indice) ?: return
            _recherche.value = ouverte.copy(
                indice = indice,
                plage = plage,
                deplacement = ouverte.deplacement + 1,
                defiler = true,
            )
        }
    }

    /** Ferme la barre et rend ce qu'elle montrait, pour y laisser le curseur. */
    fun fermerRecherche(): RechercheOuverte? {
        calculRecherche?.cancel()
        val ouverte = _recherche.value
        _recherche.value = null
        _surlignageApercu.value = null
        occurrencesSaisie = emptyList()
        occurrencesApercu = emptyList()
        return ouverte
    }

    private suspend fun ecrire(contenu: String, revision: Long) {
        // Dernière garde avant le cache, et la seule qui compte : on n'écrit
        // que ce qu'on a su lire. Une note en lecture seule serait écrasée par
        // sa version allégée ; une note pas encore — ou jamais — chargée le
        // serait par une chaîne vide.
        if (!_uiState.value.enregistrable) return

        verrouEcriture.withLock {
            // Une écriture plus ancienne arrivée en retard ne recouvre jamais
            // une plus récente.
            if (revision <= revisionEcrite) return
            try {
                // La restitution n'est pas une commodité : sans elle, c'est le
                // texte à jetons qui partirait sur le serveur, et l'image serait
                // perdue dans la vraie note, en silence. Go la fait à partir de
                // la session, et refuse d'écrire s'il ne la connaît pas.
                repository.writeEditedNote(sessionEdition, chemin, contenu)
                revisionEcrite = revision
                _uiState.update {
                    if (_revisionNative.value == revision) {
                        val ecrit = it.copy(modifie = false)
                        ecrit.copy(brouillon = brouillonApres(ecrit, repository.pendingCount.value))
                    } else {
                        it
                    }
                }
            } catch (e: OCnotesException) {
                // Le réseau n'entre pas en jeu ici. Ce qui reste — un cache
                // illisible, un disque plein, un caractère que l'encodage du
                // fichier ne sait pas écrire — mérite d'être dit. La note reste
                // « modifiée » : rien n'est perdu, rien n'est écrit.
                val texte = if (e.code == CODE_NON_REPRESENTABLE) {
                    texteCaractereRefuse(contenu) ?: e.texte()
                } else {
                    e.texte()
                }
                _uiState.update { it.copy(erreur = texte) }
            }
        }
    }

    /**
     * Le message qui nomme le caractère que l'encodage du fichier refuse, ou
     * `null` si le texte n'en porte aucun.
     *
     * Go ne met pas ce caractère dans son code d'erreur, qui ne porte aucun
     * paramètre : on le lui redemande, et seulement après un refus.
     */
    private suspend fun texteCaractereRefuse(contenu: String): Texte? {
        val encodage = _uiState.value.encodage ?: return null
        val caractere = try {
            repository.unrepresentable(chemin, contenu)
        } catch (_: OCnotesException) {
            null
        } ?: return null
        return Texte.de(R.string.err_caractere_non_representable, caractere, encodage)
    }

    /** Vrai une fois la sortie accordée : un second appui ne la relance pas. */
    private var sortieAccordee = false

    /**
     * Enregistre puis quitte — sauf si le texte porte un caractère que
     * l'encodage du fichier ne sait pas écrire.
     *
     * La sortie n'attend pas son écriture, qui part dans `applicationScope` :
     * en UTF-8, elle ne peut pas échouer. Dans un fichier Windows-1252, un
     * emoji la ferait échouer **après** la fermeture de l'écran, et les
     * modifications non encore enregistrées seraient perdues sans un mot. Le
     * texte est donc vérifié d'abord, et l'utilisateur reste dans l'éditeur,
     * avec le message qui nomme le caractère.
     */
    fun quitter(instantane: InstantaneEditeurNatif?, sortir: () -> Unit) {
        if (sortieAccordee) return
        val etat = _uiState.value
        if (instantane == null || etat.encodage == null || !etat.modifie || !etat.enregistrable) {
            sortieAccordee = true
            instantane?.let { enregistrerInstantaneNatif(it, survivreEcran = true) }
            sortir()
            return
        }
        viewModelScope.launch {
            val refus = texteCaractereRefuse(instantane.texte)
            if (refus != null) {
                _uiState.update { it.copy(erreur = refus) }
                return@launch
            }
            if (sortieAccordee) return@launch
            sortieAccordee = true
            enregistrerInstantaneNatif(instantane, survivreEcran = true)
            sortir()
        }
    }

    fun erreurConsommee() = _uiState.update { it.copy(erreur = null) }

    override fun onCleared() {
        super.onCleared()
        remplacerAnalyse(null)
        // Filet de sécurité : l'écran peut disparaître autrement que par le
        // bouton retour (processus recyclé, navigation profonde). Le champ est
        // déjà détaché par `onRelease` : le dernier instantané conservé est
        // tout ce qu'il reste à écrire. Le garde de `revisionNativeDeSortie`
        // évite le doublon quand `quitter` vient de le faire ; l'écriture part
        // dans `applicationScope`, hors du scope du ViewModel déjà annulé.
        instantaneNatifConserve?.let {
            enregistrerInstantaneNatif(it, survivreEcran = true)
        }

        // Les images ne sont libérées qu'après la dernière écriture : Go
        // refuserait toute écriture qui suit, pour ne pas écrire le texte à
        // jetons. `applicationScope` est multithread, l'ordre de lancement ne
        // suffit pas : on attend explicitement l'écriture de sortie.
        val session = sessionEdition
        if (session.isNotEmpty()) {
            val derniere = ecritureDeSortie
            applicationScope.launch {
                derniere?.join()
                verrouEcriture.withLock { runCatching { repository.closeEdit(session) } }
            }
        }
    }

    companion object {
        /** Code Go d'un contenu qui n'est pas de l'UTF-8 (`mobile.CodeNotUTF8`). */
        private const val CODE_NON_UTF8 = "NOT_UTF8"

        /** Code Go d'un caractère que l'encodage du fichier ne sait pas écrire. */
        private const val CODE_NON_REPRESENTABLE = "ENCODING_UNREPRESENTABLE"

        /** Nom Go de l'UTF-8 (`charset.UTF8`), le seul à ne rien refuser. */
        private const val ENCODAGE_UTF8 = "UTF-8"

        /** Étiquette du journal pour la mesure d'ouverture du plan. */
        private const val TAG = "OCnotesEditeur"

        fun factory(container: AppContainer, chemin: String): ViewModelProvider.Factory =
            viewModelFactory {
                initializer {
                    EditorViewModel(
                        chemin = chemin,
                        repository = container.repository,
                        syncScheduler = container.syncScheduler,
                        applicationScope = container.applicationScope,
                        garderEcranAllumeLecture = container.preferencesAffichage.garderEcranAllumeLecture.value,
                        garderEcranAllumeEdition = container.preferencesAffichage.garderEcranAllumeEdition.value,
                        saisieAutomatique = container.preferencesAffichage.saisieAutomatiqueEdition.value,
                        policeVisuelle = container.preferencesAffichage.run {
                            policeInterface.value.takeIf { editionVisuelle.value }
                        },
                    )
                }
            }
    }
}

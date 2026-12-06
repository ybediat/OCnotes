package eu.ocnotes.ui.browser

import android.os.SystemClock
import androidx.annotation.PluralsRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import eu.ocnotes.AppContainer
import eu.ocnotes.R
import eu.ocnotes.data.AppMode
import eu.ocnotes.data.FolderEntryDto
import eu.ocnotes.data.FolderListingDto
import eu.ocnotes.data.FolderRefDto
import eu.ocnotes.data.OCnotesException
import eu.ocnotes.data.OCnotesRepository
import eu.ocnotes.data.PreferencesAffichage
import eu.ocnotes.data.RechercheTexteDto
import eu.ocnotes.data.ResultatTexteDto
import eu.ocnotes.ui.common.cibleLibre
import eu.ocnotes.ui.common.preparerDossierPartage
import eu.ocnotes.ui.common.Texte
import eu.ocnotes.ui.common.texte
import eu.ocnotes.sync.SyncScheduler
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class BrowserUiState(
    /**
     * Nom du dossier de notes, uniquement pour l'affichage du titre.
     *
     * Ce n'est PAS un chemin utilisable : `state.root` est relatif à l'espace,
     * alors que tous les chemins de la façade sont relatifs au dossier de
     * notes. Les confondre fait demander « Notes » là où le serveur attend la
     * racine, donc chercher « Notes/Notes ».
     */
    val nomRacine: String = "Notes",
    /** Chemin courant, relatif au dossier de notes. Vide = sa racine. */
    val cheminCourant: String = "",
    val entrees: List<FolderEntryDto> = emptyList(),
    val chargement: Boolean = true,
    /** Le listing vient du cache : le réseau manquait. */
    val depuisCache: Boolean = false,
    val erreur: Texte? = null,
    val enAttente: Int = 0,
    /** Une passe de synchronisation distante est en train de s'exécuter. */
    val synchronisationEnCours: Boolean = false,
    /** Ordre des notes. Les dossiers restent en tête, toujours alphabétiques. */
    val tri: Tri = Tri.DEFAUT,
    /** Filtre sur les noms affichés : ce dossier, ou toute la bibliothèque. */
    val recherche: String = "",
    /**
     * Dernière réponse de Go à la recherche dans le texte, pour la portée
     * affichée ; nulle tant qu'aucune n'est arrivée. Elle reste pendant la
     * frappe, le temps que la suivante arrive : elle peut donc porter sur une
     * requête précédente (voir [rechercheTexteAJour]).
     */
    val rechercheTexte: RechercheTexteDto? = null,
    /** Une recherche dans le texte est attendue (150 ms de calme) ou en cours. */
    val rechercheTexteEnCours: Boolean = false,
    /** Arborescence ou liste plate. */
    val mode: ModeAffichage = ModeAffichage.DEFAUT,
    /** Dossiers proposés à la création d'une note. */
    val dossiers: List<FolderRefDto> = emptyList(),
    /** Dernier dossier de création, pour le mode liste plate. */
    val dernierDossier: String = "",
    /**
     * Chemins des entrées cochées en sélection multiple.
     *
     * Des chemins, pas des [FolderEntryDto] : une entrée peut être remplacée
     * par un rechargement (nouveau `modTime`, pastille qui tombe) sans que la
     * sélection doive sauter. [recharger] élague ce qui n'existe plus.
     */
    val selection: Set<String> = emptySet(),
    /** Les suppressions sont définitives : aucune copie serveur n'existe. */
    val modeLocal: Boolean = false,
    /** Capacités du dossier actuellement affiché. */
    val canCreateFile: Boolean = true,
    val canCreateFolder: Boolean = true,
    /**
     * Occupation des notes, en octets, quand elle dépasse le seuil d'alerte
     * du mode local ; nul sinon. C'est la seule chose que ce seuil fait : il
     * n'évince rien. Un nombre et non un [Texte] : la taille se met en forme
     * dans le composable, qui a le `Context`.
     */
    val seuilDepasse: Long? = null,
    /** Chemins des notes épinglées du profil actif. */
    val epingles: Set<String> = emptySet(),
    /**
     * Inventaire complet des notes, d'où la rubrique du tiroir tire le nom et
     * la date des épinglées d'autres dossiers. En liste plate, c'est le
     * listing lui-même ; en arborescence, il n'est chargé que s'il y a au
     * moins une épingle. `null` tant qu'il n'est pas arrivé.
     */
    val inventaire: List<FolderEntryDto>? = null,
) {
    val enListePlate: Boolean get() = mode == ModeAffichage.LISTE

    /** Une sélection multiple est en cours : la barre de titre devient contextuelle. */
    val modeSelection: Boolean get() = selection.isNotEmpty()

    /**
     * La sélection contient au moins un dossier.
     *
     * Le déplacement groupé ne couvre que les notes — un dossier déplacé
     * localement ne met à jour que ses notes déjà chargées, même règle de
     * cache que le menu par ligne, qui n'offre pas « Déplacer » sur un
     * dossier. La suppression, elle, l'accepte.
     */
    val selectionContientDossier: Boolean
        get() = entrees.any { it.isDir && it.path in selection }

    /**
     * La sélection contient au moins un fichier en lecture seule (`.docx`,
     * `.odt`, `.yaml`…). La façade refuse d'en copier les octets — un PUT les
     * corromprait — d'où le retrait de « Copier ». Un déplacement, lui, ne
     * touche pas au contenu et reste permis.
     */
    val selectionContientDocument: Boolean
        get() = entrees.any { it.readOnly && it.path in selection }

    /** Le déplacement groupé est proposable : une sélection, et aucune n'est un dossier. */
    val peutDeplacerSelection: Boolean
        get() = modeSelection && !selectionContientDossier && entrees
            .filter { it.path in selection }
            .all { it.canMove } && peutRecevoirNote

    /** La copie groupée est proposable : que des notes modifiables, ni dossier ni document. */
    val peutCopierSelection: Boolean
        get() = modeSelection && !selectionContientDossier && !selectionContientDocument &&
            peutRecevoirNote

    /**
     * La copie vers un autre profil est proposable : des notes modifiables,
     * ni dossier ni document. Le dossier courant n'a pas à accepter de note —
     * c'est le profil cible qui reçoit.
     */
    val peutCopierVersCompteSelection: Boolean
        get() = modeSelection && !selectionContientDossier && !selectionContientDocument

    /**
     * Le partage groupé est proposable dans les mêmes conditions que le
     * déplacement : aucune entrée n'est un dossier, qui n'a pas de contenu à
     * joindre. Un document `.docx`/`.odt` part tel quel — le cœur Go le recopie
     * octet pour octet, sans qu'il traverse la façade.
     */
    val peutPartagerSelection: Boolean get() = modeSelection && !selectionContientDossier

    /**
     * Le geste d'épinglage de la barre contextuelle : `null` s'il n'a pas
     * lieu d'être (un dossier est coché, et seules les notes s'épinglent),
     * vrai pour « Épingler », faux pour « Désépingler » quand toutes les
     * notes cochées le sont déjà.
     */
    val epinglageSelection: Boolean?
        get() = if (!modeSelection || selectionContientDossier) {
            null
        } else {
            !epingles.containsAll(selection)
        }

    /**
     * Rubrique « Épinglées » du tiroir, triée comme la liste. Vide tant que
     * l'inventaire n'est pas là : elle se remplit à son arrivée, sans retarder
     * l'affichage du dossier.
     */
    val epingleesTiroir: List<EpingleeTiroir> by lazy {
        lignesTiroir(sectionEpinglees(epingles, inventaire.orEmpty(), tri), nomRacine)
    }

    val peutSupprimerSelection: Boolean
        get() = modeSelection && entrees.filter { it.path in selection }.all { it.canDelete }

    val peutCreerNote: Boolean
        get() = if (enListePlate) dossiers.any { it.canCreateFile } else canCreateFile

    val peutCreerDossier: Boolean
        get() = if (enListePlate) dossiers.any { it.canCreateFolder } else canCreateFolder

    /** Au moins un dossier peut recevoir une note copiée ou déplacée. */
    val peutRecevoirNote: Boolean get() = dossiers.any { it.canCreateFile }

    /**
     * Ce que la liste montre réellement : [entrees] filtré puis ordonné.
     *
     * Calculé une fois par état plutôt qu'à chaque accès — un état est
     * immuable, et la composition lit cette propriété plusieurs fois par
     * dessin.
     */
    val entreesAffichees: List<FolderEntryDto> by lazy { classer(entrees, recherche, tri) }

    /**
     * Résultats de la recherche dans le texte, répartis entre les lignes déjà
     * listées par leur nom (qui gagnent leur extrait) et la section « Dans le
     * texte ».
     */
    val repartition: RepartitionRecherche by lazy {
        val repartition = repartirRecherche(entreesAffichees, rechercheTexte?.results.orEmpty())
        // Une réponse à une requête précédente ne prête pas son extrait aux
        // lignes trouvées par leur nom : le gras y tomberait sur l'ancien
        // terme. Ses lignes « Dans le texte » restent, estompées par l'écran.
        if (rechercheTexteAJour) repartition else repartition.copy(extraits = emptyMap())
    }

    /**
     * Vrai si [rechercheTexte] répond à la requête affichée. Faux pendant la
     * frappe, tant que la réponse à la nouvelle requête n'est pas arrivée.
     */
    val rechercheTexteAJour: Boolean
        get() = rechercheTexte == null || rechercheTexte.query == recherche

    /**
     * Le dossier a du contenu, mais la recherche n'en retient rien : ni par
     * le nom, ni dans le texte une fois Go revenu.
     *
     * Distinguer ce cas du dossier vide compte : le premier se corrige en
     * effaçant le champ, le second en créant une note.
     */
    val rechercheSansResultat: Boolean
        get() = entrees.isNotEmpty() && entreesAffichees.isEmpty() &&
            repartition.dansLeTexte.isEmpty() && !rechercheTexteEnCours

    /**
     * Le dossier de notes est le plancher de la navigation : on ne remonte
     * jamais au-dessus, même si l'espace contient d'autres dossiers. Y être
     * se reconnaît à un chemin vide.
     */
    val peutRemonter: Boolean get() = !enListePlate && cheminCourant.isNotEmpty()

    /**
     * Titre de la barre.
     *
     * En liste plate il n'y a pas de dossier courant : le nom de la
     * bibliothèque est ce qui décrit le mieux ce qu'on regarde.
     */
    val titre: String
        get() = if (enListePlate) nomRacine else cheminCourant.substringAfterLast('/').ifBlank { nomRacine }

    /**
     * Dossier proposé à la création d'une note.
     *
     * En arborescence, celui qu'on regarde : c'est ce que l'application
     * faisait déjà, en silence. En liste plate il n'y en a pas, d'où le
     * dernier utilisé — « toujours la racine » entasserait tout au même
     * endroit et viderait les dossiers de leur intérêt.
     */
    val dossierPropose: String
        get() = if (enListePlate) dernierDossier else cheminCourant

    /**
     * Portée de la recherche dans le texte, au sens de la façade : vide pour
     * toute la bibliothèque (liste plate), le dossier affiché sinon — Go y
     * ajoute ses sous-dossiers.
     */
    val porteeRecherche: String
        get() = if (enListePlate) "" else cheminCourant
}

/** Ce que la vue doit faire une fois une opération terminée. */
sealed interface BrowserEvent {
    data class OuvrirNote(val chemin: String) : BrowserEvent
    data class Message(val texte: Texte) : BrowserEvent

    /**
     * Ouvrir le sélecteur de partage avec ces fichiers en pièce jointe.
     *
     * Les copies sont déjà écrites : ne reste que l'intent, du ressort de la
     * vue, qui seule a un `Context`. [avertissement] porte le cas d'un lot dont
     * une partie n'a pas pu être lue hors connexion — les autres partent quand
     * même, et le message le dit après coup.
     */
    data class Partager(
        val fichiers: List<File>,
        val avertissement: Texte? = null,
    ) : BrowserEvent
}

/**
 * Navigateur de l'arborescence de notes.
 *
 * La navigation dans les sous-dossiers ne crée pas d'entrée dans la pile de
 * navigation Compose : le chemin courant est un état, et le retour arrière se
 * déduit du chemin lui-même. Une pile parallèle n'apporterait rien et pourrait
 * diverger du chemin réel après un renommage.
 */
class BrowserViewModel(
    private val repository: OCnotesRepository,
    private val syncScheduler: SyncScheduler,
    private val preferences: PreferencesAffichage,
    /** `cacheDir/partage/`, le seul dossier que le `FileProvider` expose. */
    private val dossierPartage: File,
    private val container: AppContainer,
    /** Profil dont ce navigateur montre les notes : celui des épingles. */
    private val idProfil: String,
) : ViewModel() {

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState.asStateFlow()

    private val _evenements = MutableStateFlow<BrowserEvent?>(null)
    val evenements: StateFlow<BrowserEvent?> = _evenements.asStateFlow()

    // Déclarés avant `init` : ses coroutines démarrent aussitôt et les lisent,
    // et un initialiseur placé plus bas les remettrait à zéro après coup.
    /**
     * Vrai quand l'inventaire ne reflète plus la bibliothèque : une note a été
     * renommée, déplacée, supprimée depuis cet écran, ou l'utilisateur a
     * demandé un rafraîchissement. Le prochain [chargerInventaireSiBesoin] le
     * relit.
     */
    private var inventairePerime = false

    /** Chargement d'inventaire en cours : un seul à la fois. */
    private var inventaireJob: Job? = null

    /**
     * Décide quelles épingles absentes retirer : jamais sur un inventaire
     * lancé avant un renommage, et seulement après deux absences espacées.
     */
    private val elagage = ElagageEpingles()

    init {
        viewModelScope.launch {
            val etat = repository.state()
            _uiState.update {
                it.copy(
                    // Le dernier segment suffit à titrer : « Mes notes » pour
                    // une racine « Documents/Mes notes ».
                    nomRacine = etat.root.substringAfterLast('/').ifBlank { "Notes" },
                    // `lastPath` ramène l'utilisateur là où il était, ce que
                    // la façade a mémorisé pour nous. Vide, il désigne la
                    // racine du dossier de notes — surtout pas `etat.root`,
                    // qui est exprimé dans un autre référentiel.
                    cheminCourant = etat.lastPath,
                    modeLocal = etat.mode == AppMode.LOCAL,
                )
            }
            recharger()
        }

        viewModelScope.launch {
            var precedent = repository.mode.value
            repository.mode.collect { mode ->
                val change = precedent.isNotBlank() && mode.isNotBlank() && mode != precedent
                precedent = mode
                _uiState.update { it.copy(modeLocal = mode == AppMode.LOCAL) }
                if (change) recharger()
            }
        }

        // Les réglages d'affichage viennent d'un flux : le mode se change
        // depuis le tiroir, qui ne connaît pas ce ViewModel. Le premier
        // relisting est déclenché par le changement de mode, pas ici.
        viewModelScope.launch {
            preferences.tri.collect { valeur ->
                _uiState.update { it.copy(tri = Tri.depuis(valeur)) }
            }
        }

        viewModelScope.launch {
            preferences.dernierDossier.collect { valeur ->
                _uiState.update { it.copy(dernierDossier = valeur.orEmpty()) }
            }
        }

        viewModelScope.launch {
            var premier = true
            preferences.mode.collect { valeur ->
                val mode = ModeAffichage.depuis(valeur)
                if (!premier && mode == _uiState.value.mode) return@collect
                premier = false
                arreterRechercheTexte()
                _uiState.update { it.copy(mode = mode).sansRechercheNiSelection() }
                recharger()
            }
        }

        // Les épingles viennent d'un flux, comme le tri : une seule source,
        // et l'écran se redessine dès qu'elles changent.
        viewModelScope.launch {
            preferences.epingles(idProfil).collect { epingles ->
                _uiState.update { it.copy(epingles = epingles) }
                // Une épingle d'une note absente de l'inventaire (créée depuis
                // son chargement) demande de le relire pour l'afficher.
                val inventaire = _uiState.value.inventaire
                if (inventaire != null && epingles.any { chemin -> inventaire.none { it.path == chemin } }) {
                    inventairePerime = true
                }
                // Pendant le premier chargement, c'est [recharger] qui s'en
                // occupera, une fois le dossier affiché.
                if (!_uiState.value.chargement) chargerInventaireSiBesoin()
            }
        }

        viewModelScope.launch {
            repository.pendingCount.collect { n -> _uiState.update { it.copy(enAttente = n) } }
        }
        viewModelScope.launch {
            repository.syncInProgress.collect { active ->
                _uiState.update { it.copy(synchronisationEnCours = active) }
            }
        }

        // Le premier listing peut venir du cache : `Restore` ouvre la session
        // sans réseau, et la validation du token se termine après coup. Quand
        // elle aboutit, la vue est rechargée depuis le serveur.
        //
        // La valeur courante est ignorée — un `StateFlow` la rejoue à la
        // souscription et on rechargerait le listing qu'on vient de demander.
        viewModelScope.launch {
            var premier = true
            repository.sessionValidee.collect { valide ->
                if (premier) {
                    premier = false
                } else if (valide) {
                    inventairePerime = true
                    recharger()
                }
            }
        }
    }

    // --- Navigation --------------------------------------------------------

    fun ouvrir(entree: FolderEntryDto) {
        if (entree.isDir && !_uiState.value.enListePlate) {
            arreterRechercheTexte()
            _uiState.update { it.copy(cheminCourant = entree.path).sansRechercheNiSelection() }
            recharger()
        } else {
            _evenements.value = BrowserEvent.OuvrirNote(entree.path)
        }
    }

    fun remonter() {
        val etat = _uiState.value
        if (!etat.peutRemonter) return
        arreterRechercheTexte()
        _uiState.update {
            it.copy(cheminCourant = etat.cheminCourant.substringBeforeLast('/', ""))
                .sansRechercheNiSelection()
        }
        recharger()
    }

    fun recharger() {
        _uiState.update { it.copy(chargement = true, erreur = null) }

        viewModelScope.launch {
            try {
                val etat = _uiState.value
                // Pris avant la requête : un renommage fait pendant qu'elle
                // tourne rend sa réponse impropre à l'élagage.
                val jeton = elagage.jeton(SystemClock.elapsedRealtime())
                // Deux sources, un seul état : la liste plate est un listing
                // comme un autre, simplement sans dossier et sans chemin.
                val listing = if (etat.enListePlate) {
                    repository.listAll()
                } else {
                    repository.listFolder(etat.cheminCourant)
                }

                val cheminsPresents = listing.entries.mapTo(HashSet()) { entree -> entree.path }
                _uiState.update {
                    it.copy(
                        chargement = false,
                        // `path` est le chemin nettoyé par Go : on adopte le
                        // sien plutôt que de garder notre concaténation. En
                        // liste plate il est vide, et le chemin courant ne
                        // doit pas bouger — il sert au retour en arborescence.
                        cheminCourant = if (it.enListePlate) it.cheminCourant else listing.path,
                        entrees = listing.entries,
                        depuisCache = listing.fromCache,
                        canCreateFile = listing.canCreateFile,
                        canCreateFolder = listing.canCreateFolder,
                        // Une entrée déplacée ou supprimée disparaît du listing :
                        // la retirer de la sélection referme la barre contextuelle
                        // toute seule quand un lot a été traité, et évite qu'un
                        // rechargement de synchro garde des chemins fantômes.
                        selection = it.selection intersect cheminsPresents,
                        // En liste plate, le listing est l'inventaire complet.
                        inventaire = if (it.enListePlate) listing.entries else it.inventaire,
                    )
                }
                if (etat.enListePlate) {
                    elaguerEpingles(listing, jeton)
                }
                repository.refreshPending()
                rechargerDossiers()
                verifierSeuil()
                // Une note a pu changer (retour de l'éditeur, synchro) : la
                // recherche dans le texte se refait, sans effacer l'ancienne
                // réponse, qui porte sur la même requête, d'ici là.
                lancerRechercheTexte(delai = 0)
                // Après le dossier, jamais avant : la rubrique du tiroir se
                // remplit quand l'inventaire arrive, la liste n'attend pas.
                chargerInventaireSiBesoin()
            } catch (e: OCnotesException) {
                _uiState.update { it.copy(chargement = false, erreur = e.texte()) }
            }
        }
    }

    // --- Épingles ----------------------------------------------------------

    /**
     * Charge l'inventaire en arborescence, s'il y a au moins une épingle à
     * montrer et qu'il manque ou est périmé. En liste plate, [recharger] s'en
     * charge déjà : le listing est l'inventaire.
     *
     * Une seule fois par écran sinon : `listAll` interroge tout le dossier de
     * notes, et le refaire à chaque changement de dossier coûterait un aller
     * et retour complet au serveur pour un tiroir fermé la plupart du temps.
     */
    private fun chargerInventaireSiBesoin() {
        val etat = _uiState.value
        if (etat.enListePlate || etat.epingles.isEmpty()) return
        if (etat.inventaire != null && !inventairePerime) return
        if (inventaireJob?.isActive == true) return
        inventaireJob = viewModelScope.launch {
            // Une lecture qui a croisé un renommage ou un rafraîchissement est
            // refaite aussitôt, au plus trois fois de suite : sans cela, le
            // signal « périmé » posé pendant la lecture serait perdu, et la
            // rubrique resterait sur l'état d'avant le geste.
            repeat(3) {
                inventairePerime = false
                val jeton = elagage.jeton(SystemClock.elapsedRealtime())
                val listing = try {
                    repository.listAll()
                } catch (_: OCnotesException) {
                    // Sans inventaire, la rubrique reste vide : le dossier
                    // affiché n'en souffre pas, et un message pour un tiroir
                    // fermé serait du bruit. Le prochain rechargement
                    // réessaiera.
                    inventairePerime = true
                    return@launch
                }
                // Passé en liste plate entre-temps : c'est [recharger] qui
                // tient l'inventaire, ne pas l'écraser.
                if (_uiState.value.enListePlate) return@launch
                _uiState.update { it.copy(inventaire = listing.entries) }
                elaguerEpingles(listing, jeton)
                if (!inventairePerime && elagage.estAJour(jeton)) return@launch
            }
        }
    }

    /**
     * Retire les épingles dont la note n'existe plus — renommée ou supprimée
     * depuis le web, par exemple.
     *
     * Jamais sur un inventaire qui peut manquer des notes (voir
     * [inventairePeutElaguer]) : il masque les orphelines sans rien effacer. Sur un
     * inventaire venu du serveur ou du mode local (`fromCache` y est toujours
     * faux), [ElagageEpingles] n'efface qu'une épingle absente deux fois, et
     * jamais sur une lecture lancée avant un renommage.
     */
    private fun elaguerEpingles(listing: FolderListingDto, jeton: JetonInventaire) {
        if (!inventairePeutElaguer(listing)) return
        val connues = listing.entries.mapTo(HashSet()) { it.path }
        modifierEpingles { elagage.appliquer(it, connues, jeton) }
    }

    /**
     * Applique une règle aux épingles du profil et l'enregistre. La règle part
     * de la valeur **courante** du flux, pas de l'état d'écran, qui peut
     * avoir une image de retard.
     */
    private fun modifierEpingles(regle: (Set<String>) -> Set<String>) {
        val avant = preferences.epingles(idProfil).value
        val apres = regle(avant)
        if (apres != avant) preferences.definirEpingles(idProfil, apres)
    }

    /** Épingle ou désépingle une note depuis le menu « ⋮ » de sa ligne. */
    fun basculerEpingle(entree: FolderEntryDto) {
        if (entree.isDir) return
        modifierEpingles { if (entree.path in it) it - entree.path else it + entree.path }
    }

    /**
     * Épingle toutes les notes cochées, ou les désépingle toutes si elles
     * l'étaient déjà — le libellé de la barre dit lequel des deux.
     *
     * La sélection reste ouverte, contrairement aux autres gestes groupés :
     * le bouton devient alors « Désépingler », et un second appui défait le
     * premier. C'est aussi le moyen de tout désépingler d'une sélection
     * mélangée — épingler tout, puis désépingler tout.
     */
    fun basculerEpinglesSelection() {
        val etat = _uiState.value
        val epingler = etat.epinglageSelection ?: return
        val notes = etat.selection
        modifierEpingles { if (epingler) it + notes else it - notes }
    }

    /** Vrai si le chemin désigne un dossier du listing affiché. */
    private fun estDossier(chemin: String): Boolean =
        _uiState.value.entrees.any { it.path == chemin && it.isDir }

    /**
     * Compare l'occupation au seuil d'alerte, en mode local seulement.
     *
     * En mode serveur, dépasser le quota ne demande rien à l'utilisateur :
     * l'éviction s'en charge, et ce qui déborde attend la synchronisation.
     *
     * Appelé à chaque rechargement **et** à chaque retour sur l'écran : la
     * liste ne se recharge pas en revenant des réglages, où le seuil se
     * relève, ni de l'éditeur, où une note grossit. Un échec ne doit rien
     * casser : sans mesure, pas d'alerte.
     */
    fun verifierSeuil() {
        if (!_uiState.value.modeLocal) {
            _uiState.update { it.copy(seuilDepasse = null) }
            return
        }
        viewModelScope.launch {
            val cache = try {
                repository.cacheState()
            } catch (_: OCnotesException) {
                return@launch
            }
            _uiState.update { it.copy(seuilDepasse = cache.usage.takeIf { cache.overQuota }) }
        }
    }

    /**
     * Rafraîchit la liste des destinations possibles.
     *
     * Elle vient du cache, donc sans réseau, et son échec ne doit rien casser :
     * un sélecteur incomplet vaut mieux qu'une liste qui refuse de s'ouvrir.
     */
    private suspend fun rechargerDossiers() {
        val dossiers = try {
            repository.folders()
        } catch (_: OCnotesException) {
            return
        }
        _uiState.update { it.copy(dossiers = dossiers) }
    }

    /** Geste de rafraîchissement explicite : on relit ET on pousse. */
    fun rafraichir() {
        inventairePerime = true
        syncScheduler.syncNow()
        recharger()
    }

    // --- Affichage ---------------------------------------------------------

    /**
     * Bascule l'ordre des notes, et le retient.
     *
     * L'écriture de la préférence n'est pas attendue : la liste se réordonne
     * dans l'image suivante, et un disque lent ne doit pas se voir sur un
     * appui de bouton.
     */
    fun changerTri() {
        preferences.definirTri(_uiState.value.tri.suivant().name)
    }

    fun effacerRecherche() {
        arreterRechercheTexte()
        _uiState.update { it.sansRecherche() }
    }

    /**
     * Arrête la recherche dans le texte en attente ou en cours : la coroutine,
     * et la passe Go, qui sinon finissait de lire toutes les notes pour une
     * réponse que plus personne n'attend.
     */
    private fun arreterRechercheTexte() {
        val job = rechercheTexteJob ?: return
        rechercheTexteJob = null
        if (job.isActive) {
            job.cancel()
            repository.cancelSearch()
        }
    }

    override fun onCleared() {
        arreterRechercheTexte()
        super.onCleared()
    }

    /**
     * La frappe filtre les noms tout de suite ; la recherche dans le texte
     * attend 150 ms de calme, et chaque frappe annule celle qui attendait.
     */
    fun chercher(texte: String) {
        _uiState.update { it.copy(recherche = texte) }
        lancerRechercheTexte(delai = DELAI_FRAPPE_MS)
    }

    /** Ouvre une note trouvée par son texte : comme un appui sur sa ligne. */
    fun ouvrirResultat(resultat: ResultatTexteDto) {
        _evenements.value = BrowserEvent.OuvrirNote(resultat.path)
    }

    /** Recherche dans le texte en attente, annulée par la frappe suivante. */
    private var rechercheTexteJob: Job? = null

    /** Constante du cœur, lue une fois : en dessous, seuls les noms sont filtrés. */
    private val longueurMinTexte by lazy { repository.searchMinLength() }

    /**
     * Lance la recherche dans le texte pour la requête et la portée affichées.
     *
     * La portée suit le mode : toute la bibliothèque en liste plate, le
     * dossier affiché et ses sous-dossiers en arborescence.
     *
     * La réponse précédente reste affichée jusqu'à la suivante, même à la
     * frappe : la vider à chaque touche faisait disparaître puis réapparaître
     * la section « Dans le texte », ce qui se lisait comme une recherche qui
     * peine. La roue de « en cours » dit qu'elle va changer.
     *
     * Une réponse n'est retenue que si la requête et la portée sont encore
     * celles de l'écran : Go peut répondre après une frappe ou un changement
     * de dossier, et son compteur de génération n'annule que les passes qu'il
     * voit se chevaucher.
     */
    private fun lancerRechercheTexte(delai: Long) {
        arreterRechercheTexte()
        val etat = _uiState.value
        val requete = etat.recherche
        val utile = requete.trim().let { it.codePointCount(0, it.length) } >= longueurMinTexte
        if (!utile) {
            _uiState.update { it.copy(rechercheTexte = null, rechercheTexteEnCours = false) }
            return
        }
        val portee = etat.porteeRecherche
        _uiState.update {
            it.copy(rechercheTexteEnCours = true)
        }
        rechercheTexteJob = viewModelScope.launch {
            delay(delai)
            val reponse = try {
                repository.search(requete, portee)
            } catch (_: OCnotesException) {
                // Sans réponse, la recherche par nom reste : rien n'est perdu,
                // et un message pour une aide facultative serait du bruit.
                null
            }
            if (reponse?.cancelled == true) return@launch
            _uiState.update {
                if (it.recherche != requete || it.porteeRecherche != portee) {
                    it
                } else {
                    it.copy(rechercheTexte = reponse, rechercheTexteEnCours = false)
                }
            }
        }
    }

    /**
     * La recherche ne survit pas à un changement de dossier.
     *
     * Elle porte sur le dossier affiché — c'est ce que son invite annonce.
     * La laisser en place en changeant de dossier ferait apparaître un dossier
     * fraîchement ouvert comme presque vide, sans que rien ne l'explique.
     */
    private fun BrowserUiState.sansRecherche(): BrowserUiState =
        copy(recherche = "", rechercheTexte = null, rechercheTexteEnCours = false)

    /**
     * Changer de dossier ou de mode d'affichage vide aussi la sélection : ses
     * chemins ne désignent plus rien d'affiché, et une action groupée porterait
     * sur des lignes que l'utilisateur ne voit plus.
     */
    private fun BrowserUiState.sansRechercheNiSelection(): BrowserUiState =
        sansRecherche().copy(selection = emptySet())

    // --- Sélection multiple ----------------------------------------------------

    /** Coche ou décoche une ligne. Le premier appui ouvre la barre contextuelle. */
    fun basculerSelection(entree: FolderEntryDto) {
        _uiState.update {
            val s = it.selection
            it.copy(selection = if (entree.path in s) s - entree.path else s + entree.path)
        }
    }

    /** Sort du mode sélection sans rien faire d'autre. */
    fun viderSelection() {
        _uiState.update { it.copy(selection = emptySet()) }
    }

    // --- Actions -----------------------------------------------------------

    /**
     * Crée une note à partir d'un titre saisi.
     *
     * Le titre passe par `SuggestName`, qui produit un nom de fichier valide —
     * la logique de nommage est en Go, testée, et tient compte de ce que le
     * cache local sait écrire. La note s'ouvre aussitôt : on ne crée pas une
     * note pour la regarder dans une liste.
     */
    fun creerNote(titre: String, dossier: String) {
        viewModelScope.launch {
            try {
                val nom = repository.suggestName(titre)
                val contenu = if (titre.isBlank()) "" else "# ${titre.trim()}\n\n"
                val note = repository.createNote(dossier, nom, contenu)
                // Retenu pour la prochaine création en liste plate, où
                // aucun dossier courant ne peut servir de proposition.
                preferences.definirDernierDossier(dossier)
                recharger()
                syncScheduler.syncAfterLocalChange()
                _evenements.value = BrowserEvent.OuvrirNote(note.path)
            } catch (e: OCnotesException) {
                _evenements.value = BrowserEvent.Message(e.texte())
            }
        }
    }

    fun creerDossier(nom: String, dossierParent: String) {
        viewModelScope.launch {
            try {
                repository.createFolder(dossierParent, nom.trim())
                recharger()
                syncScheduler.syncAfterLocalChange()
            } catch (e: OCnotesException) {
                _evenements.value = BrowserEvent.Message(e.texte())
            }
        }
    }

    fun renommer(entree: FolderEntryDto, nouveauNom: String) {
        viewModelScope.launch {
            try {
                val nouveau = repository.rename(entree.path, nouveauNom.trim())
                elagage.gesteLocal()
                // Après le succès seulement : un renommage refusé ne doit pas
                // détacher l'épingle de sa note.
                modifierEpingles { apresRenommage(it, entree.path, nouveau, entree.isDir) }
                inventairePerime = true
                recharger()
                syncScheduler.syncAfterLocalChange()
            } catch (e: OCnotesException) {
                _evenements.value = BrowserEvent.Message(e.texte())
            }
        }
    }

    /**
     * Déplace une note vers un autre dossier.
     *
     * `entree.path` reste celui d'avant le déplacement : si l'utilisateur
     * regardait ce dossier en arborescence, la note doit en disparaître au
     * rechargement, ce que le nouveau chemin lu depuis le serveur garantit
     * déjà — inutile de la retirer de la liste ici.
     */
    fun deplacer(entree: FolderEntryDto, dossier: String) {
        viewModelScope.launch {
            try {
                val nouveau = repository.move(entree.path, dossier)
                elagage.gesteLocal()
                modifierEpingles { apresRenommage(it, entree.path, nouveau, entree.isDir) }
                inventairePerime = true
                recharger()
                syncScheduler.syncAfterLocalChange()
                _evenements.value = BrowserEvent.Message(Texte.de(R.string.browser_deplace, entree.display))
            } catch (e: OCnotesException) {
                _evenements.value = BrowserEvent.Message(e.texte())
            }
        }
    }

    fun supprimer(entree: FolderEntryDto) {
        viewModelScope.launch {
            try {
                repository.delete(entree.path)
                elagage.gesteLocal()
                modifierEpingles { apresSuppression(it, entree.path, entree.isDir) }
                inventairePerime = true
                recharger()
                syncScheduler.syncAfterLocalChange()
                _evenements.value = BrowserEvent.Message(Texte.de(R.string.browser_supprime, entree.display))
            } catch (e: OCnotesException) {
                _evenements.value = BrowserEvent.Message(e.texte())
            }
        }
    }

    /**
     * Partage une note ou un document en pièce jointe.
     *
     * La copie passe par le cache (`exportFile`) : elle aboutit hors connexion
     * si le fichier a déjà été ouvert, et échoue proprement sinon —
     * `[CONTENT_NOT_CACHED]`, formulé par la couche d'erreur. L'intent est
     * laissé à la vue.
     */
    fun partager(entree: FolderEntryDto) {
        viewModelScope.launch {
            try {
                val dossier = preparerDossierPartage(dossierPartage)
                val cible = cibleLibre(dossier, entree.name, mutableSetOf())
                repository.exportFile(entree.path, cible)
                _evenements.value = BrowserEvent.Partager(listOf(cible))
            } catch (e: OCnotesException) {
                _evenements.value = BrowserEvent.Message(e.texte())
            }
        }
    }

    // --- Actions groupées ----------------------------------------------------

    /** Déplace toutes les entrées sélectionnées vers un même dossier. */
    fun deplacerLot(dossier: String) =
        executerLot(R.plurals.browser_lot_deplaces) { chemin ->
            val dossierDeplace = estDossier(chemin)
            val nouveau = repository.move(chemin, dossier)
            elagage.gesteLocal()
            // Chaque épingle suit sa note dès que son déplacement a réussi :
            // un échec plus loin dans le lot ne la détache pas.
            modifierEpingles { apresRenommage(it, chemin, nouveau, dossierDeplace) }
        }

    /** Copie toutes les notes sélectionnées vers un même dossier. */
    private var copieVersCompteEnCours = false

    fun copierLot(dossier: String) =
        executerLot(R.plurals.browser_lot_copies) { repository.copy(it, dossier) }

    /**
     * Copie une seule note, depuis le menu « ⋮ » de sa ligne.
     *
     * Même chemin que la copie groupée, mais sur la note donnée : la sélection,
     * vide hors du mode sélection, n'est ni lue ni touchée.
     */
    fun copier(entree: FolderEntryDto, dossier: String) =
        executerLot(R.plurals.browser_lot_copies, listOf(entree.path)) { repository.copy(it, dossier) }

    /**
     * Copie les notes sélectionnées vers un autre profil, sans rien supprimer.
     *
     * La sélection n'est vidée que si tout est passé : un échec reste coché
     * pour une nouvelle tentative, comme pour les autres actions groupées.
     * [nomCompte] est le nom du profil cible tel qu'affiché, pour le message.
     *
     * La copie elle-même tourne hors de ce ViewModel (voir
     * `AppContainer.copierVersCompte`) : quitter l'écran n'en perd que le
     * bilan. Une seconde demande pendant la première est ignorée — la
     * sélection reste cochée tant que la copie attend une passe de synchro, et
     * la relancer créerait des doublons.
     */
    fun copierVersCompte(destinationId: String, dossier: String, nomCompte: String) =
        lancerCopieVersCompte(_uiState.value.selection.toList(), destinationId, dossier, nomCompte, viderApres = true)

    /**
     * Copie une seule note vers un autre profil, depuis le menu « ⋮ » de sa
     * ligne. La sélection n'est pas concernée : elle n'est donc pas vidée.
     */
    fun copierVersCompte(entree: FolderEntryDto, destinationId: String, dossier: String, nomCompte: String) =
        lancerCopieVersCompte(listOf(entree.path), destinationId, dossier, nomCompte, viderApres = false)

    /**
     * Tronc commun des deux copies vers un autre profil.
     *
     * [viderApres] : vider la sélection quand tout est passé — vrai seulement
     * quand les [cibles] viennent de la sélection.
     */
    private fun lancerCopieVersCompte(
        cibles: List<String>,
        destinationId: String,
        dossier: String,
        nomCompte: String,
        viderApres: Boolean,
    ) {
        if (cibles.isEmpty() || copieVersCompteEnCours) return
        copieVersCompteEnCours = true
        viewModelScope.launch {
            val bilan = try {
                container.copierVersCompte(repository, cibles, destinationId, dossier) {
                    _evenements.value = BrowserEvent.Message(
                        Texte.de(R.string.browser_copier_compte_attente, nomCompte),
                    )
                }
            } finally {
                copieVersCompteEnCours = false
            }
            val fait = Texte.pluriel(R.plurals.browser_copier_compte_fait, bilan.copiees, nomCompte)
            _evenements.value = BrowserEvent.Message(
                when {
                    bilan.cibleDisparue -> Texte.de(R.string.browser_copier_compte_disparu, nomCompte)
                    bilan.echecs == 0 -> fait
                    bilan.copiees == 0 -> bilan.premiereErreur?.texte()
                        ?: Texte.pluriel(R.plurals.browser_copier_compte_ecart, bilan.echecs)
                    else -> Texte.Liste(
                        listOf(fait, Texte.pluriel(R.plurals.browser_lot_echecs, bilan.echecs)),
                        R.string.sync_separateur,
                    )
                },
            )
            if (viderApres && bilan.echecs == 0) viderSelection()
        }
    }

    /** Supprime toutes les entrées sélectionnées. */
    fun supprimerLot() =
        executerLot(R.plurals.browser_lot_supprimes) { chemin ->
            val dossierSupprime = estDossier(chemin)
            repository.delete(chemin)
            elagage.gesteLocal()
            modifierEpingles { apresSuppression(it, chemin, dossierSupprime) }
        }

    /**
     * Recopie chaque fichier sélectionné et émet un [BrowserEvent.Partager].
     *
     * Ce n'est pas un [executerLot] : rien n'est écrit sur le serveur ni
     * synchronisé, et le résultat n'est pas un résumé mais une liste de
     * fichiers à joindre. Un fichier illisible hors connexion est retiré du
     * lot — les autres partent, et l'avertissement porté par l'événement le
     * signale. Si aucun n'a pu être lu, on ne montre que l'erreur.
     */
    fun partagerLot() {
        val cibles = _uiState.value.selection.toList()
        if (cibles.isEmpty()) return
        viewModelScope.launch {
            val dossier = preparerDossierPartage(dossierPartage)
            val nomsPris = mutableSetOf<String>()
            val fichiers = mutableListOf<File>()
            val echecs = mutableListOf<OCnotesException>()
            for (chemin in cibles) {
                val entree = _uiState.value.entrees.firstOrNull { it.path == chemin } ?: continue
                try {
                    val cible = cibleLibre(dossier, entree.name, nomsPris)
                    repository.exportFile(chemin, cible)
                    fichiers += cible
                } catch (e: OCnotesException) {
                    echecs += e
                }
            }
            if (fichiers.isEmpty()) {
                echecs.firstOrNull()?.let { _evenements.value = BrowserEvent.Message(it.texte()) }
                return@launch
            }
            _evenements.value = BrowserEvent.Partager(
                fichiers = fichiers,
                avertissement = if (echecs.isEmpty()) {
                    null
                } else {
                    Texte.pluriel(R.plurals.browser_partager_echecs, echecs.size)
                },
            )
            viderSelection()
        }
    }

    /**
     * Rejoue une opération sur chaque entrée sélectionnée, une par une.
     *
     * Chaque opération est indépendante : un échec — conflit, note disparue,
     * contenu absent hors connexion — n'interrompt pas les autres. Le résumé
     * dit ce qui est passé et ce qui a échoué ; [recharger] retire ensuite de
     * la sélection ce qui a effectivement changé, laissant les échecs cochés
     * pour une nouvelle tentative, et refermant la barre contextuelle quand
     * tout a abouti. Un seul rechargement et une seule passe de synchro à la
     * fin, pas un par élément.
     */
    private fun executerLot(
        @PluralsRes succes: Int,
        // Par défaut la sélection ; une action du menu « ⋮ » passe sa seule note.
        cibles: List<String> = _uiState.value.selection.toList(),
        operation: suspend (chemin: String) -> Unit,
    ) {
        if (cibles.isEmpty()) return
        viewModelScope.launch {
            var reussis = 0
            val echecs = mutableListOf<OCnotesException>()
            for (chemin in cibles) {
                try {
                    operation(chemin)
                    reussis++
                } catch (e: OCnotesException) {
                    echecs += e
                }
            }
            inventairePerime = true
            recharger()
            syncScheduler.syncAfterLocalChange()
            _evenements.value = BrowserEvent.Message(resumeLot(succes, reussis, echecs))
        }
    }

    /**
     * Résumé d'une action groupée, sur le même modèle que celui de la synchro :
     * des morceaux `<plurals>` joints par `sync_separateur` et clos par
     * `sync_resume`. Quand rien n'a abouti, le vrai message d'erreur — hors
     * connexion, conflit — en dit plus qu'un « 0 déplacé ».
     */
    private fun resumeLot(
        @PluralsRes succes: Int,
        reussis: Int,
        echecs: List<OCnotesException>,
    ): Texte = when {
        echecs.isEmpty() -> Texte.de(R.string.sync_resume, Texte.pluriel(succes, reussis))
        reussis == 0 -> echecs.first().texte()
        else -> Texte.de(
            R.string.sync_resume,
            Texte.Liste(
                listOf(
                    Texte.pluriel(succes, reussis),
                    Texte.pluriel(R.plurals.browser_lot_echecs, echecs.size),
                ),
                R.string.sync_separateur,
            ),
        )
    }

    fun evenementConsomme() {
        _evenements.value = null
    }

    companion object {
        /**
         * Calme attendu après la dernière frappe avant de fouiller le texte.
         * 150 ms depuis que le cœur garde le texte replié des notes : une
         * passe ne coûte plus qu'un parcours, l'attente était le plus long.
         */
        private const val DELAI_FRAPPE_MS = 150L

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                BrowserViewModel(
                    container.repository,
                    container.syncScheduler,
                    container.preferencesAffichage,
                    container.dossierPartage,
                    container,
                    // La génération affichée est celle de ce profil : le
                    // ViewModel est détruit avec elle quand on en change.
                    container.activeSession.value.profile.id,
                )
            }
        }
    }
}

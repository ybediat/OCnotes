package eu.ocnotes.ui.login

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import eu.ocnotes.AppContainer
import eu.ocnotes.data.AppMode
import eu.ocnotes.data.AppStateDto
import eu.ocnotes.data.AuthMode
import eu.ocnotes.data.CompteDejaPresentException
import eu.ocnotes.data.ConversionVersCompteExistantException
import eu.ocnotes.data.ErrorCategory
import eu.ocnotes.data.OCnotesException
import eu.ocnotes.data.OCnotesRepository
import eu.ocnotes.data.TokenStore
import eu.ocnotes.data.auth.OidcConnexion
import eu.ocnotes.data.auth.OidcManager
import eu.ocnotes.ui.common.Texte
import eu.ocnotes.ui.common.texte
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Où l'écran de connexion doit mener une fois `Connect` réussi.
 *
 * La façade répond elle-même à la question : si `hasWorkspace` est vrai après
 * `Connect`, la bibliothèque a été remontée dans la foulée et l'utilisateur
 * retrouve ses notes sans repasser par la sélection d'espace.
 */
enum class SuiteConnexion { CHOIX_ESPACE, NAVIGATEUR }

/** L'IdP désigné par le serveur est ailleurs : l'utilisateur doit le reconnaître. */
data class ConfirmationIdp(val hoteServeur: String, val hotesIdp: List<String>)

data class LoginUiState(
    val serverUrl: String = "",
    val username: String = "",
    val appToken: String = "",
    val enCours: Boolean = false,
    /** Message d'erreur affiché sous le formulaire, s'il y en a un. */
    val erreur: Texte? = null,
    /** L'action OIDC ne peut démarrer sans adresse : l'erreur vise ce champ. */
    val erreurAdresse: Boolean = false,
    /**
     * Distingue « identifiants refusés » d'un « serveur injoignable ».
     *
     * Un refus vise les champs — c'est le token ou le nom d'utilisateur qui
     * est faux. Un problème réseau ne vise personne : le bouton devient
     * « Réessayer » et rien n'est à corriger.
     */
    val erreurEstAuth: Boolean = false,
    /** L'écran a été ouvert depuis des notes locales déjà existantes. */
    val depuisModeLocal: Boolean = false,
    /** Un compte existe déjà : le passage local sécurisé se fait dans les réglages. */
    val serveurEnregistre: Boolean = false,
    val configurationChargee: Boolean = false,
    val suite: SuiteConnexion? = null,
    /** Non nul tant que l'utilisateur n'a pas accepté un IdP d'un autre hôte. */
    val confirmationIdp: ConfirmationIdp? = null,
) {
    val peutValider: Boolean
        get() = !enCours &&
            serverUrl.isNotBlank() &&
            username.isNotBlank() &&
            appToken.isNotBlank()

    /**
     * Le bouton « navigateur » ne demande que l'adresse : grisé tant que le
     * champ est vide ou ne contient que des blancs (espaces insécables
     * compris, que `isBlank` reconnaît).
     */
    val peutOuvrirNavigateur: Boolean
        get() = !enCours && serverUrl.isNotBlank()
}

class LoginViewModel(
    private val repository: OCnotesRepository,
    private val tokenStore: TokenStore,
    private val oidcManager: OidcManager,
    private val savedStateHandle: SavedStateHandle,
    private val surCompteDejaPresent: (CompteDejaPresentException) -> Unit,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()
    private val _ouvrirNavigateurOidc = MutableSharedFlow<Intent>(extraBufferCapacity = 1)
    val ouvrirNavigateurOidc: SharedFlow<Intent> = _ouvrirNavigateurOidc
    private var serveurOidcEnCours: String?
        get() = savedStateHandle[KEY_OIDC_SERVER]
        set(value) { savedStateHandle[KEY_OIDC_SERVER] = value }

    /**
     * Demande prête, retenue le temps de la confirmation. Elle n'est pas mise
     * dans l'état sauvegardé : après une mort du processus, l'utilisateur
     * relance simplement la connexion.
     */
    private var intentEnAttente: Intent? = null

    /**
     * Vrai après une connexion par navigateur qui a ramené un autre compte que
     * celui du profil : le navigateur garde la session de ce compte (ajouté
     * ailleurs, par exemple), et la relance sans `prompt=login` le
     * ramènerait en silence. La tentative suivante redemande donc les
     * identifiants.
     */
    private var saisieImposeeApresRefus = false

    init {
        // Repré-remplissage : après un token expiré ou un démarrage hors
        // connexion, l'utilisateur ne doit pas ressaisir l'URL et son login.
        // Le token aussi est repris — il est peut-être encore bon, l'échec
        // pouvait venir du réseau.
        viewModelScope.launch {
            val etat = runCatching { repository.state() }.getOrNull()
            val token = runCatching { tokenStore.appToken() }.getOrNull()
            _uiState.update {
                it.copy(
                    serverUrl = it.serverUrl.ifBlank { etat?.serverUrl.orEmpty() },
                    // Jamais le subject OIDC : voir nomPreRempli.
                    username = it.username.ifBlank { nomPreRempli(etat) },
                    appToken = it.appToken.ifBlank { token.orEmpty() },
                    depuisModeLocal = etat?.mode == AppMode.LOCAL,
                    serveurEnregistre = etat?.mode == AppMode.SERVER,
                    configurationChargee = true,
                )
            }
        }
        repository.acknowledgeSessionExpired()
    }

    fun onServerUrlChange(valeur: String) = _uiState.update {
        it.copy(serverUrl = valeur, erreur = null, erreurAdresse = false)
    }

    fun onUsernameChange(valeur: String) = _uiState.update { it.copy(username = valeur, erreur = null) }

    fun onAppTokenChange(valeur: String) = _uiState.update { it.copy(appToken = valeur, erreur = null) }

    /**
     * Ouvre la session.
     *
     * `Connect` valide vraiment les identifiants auprès du serveur : à ce
     * stade, un `AUTH` veut dire refusé, tout le reste veut dire injoignable.
     * On ne réessaie jamais automatiquement sur un `AUTH` — le token est
     * mauvais, insister ne le rendra pas bon.
     */
    fun connecter() {
        val etat = _uiState.value
        if (!etat.peutValider) return

        _uiState.update { it.copy(enCours = true, erreur = null, erreurEstAuth = false) }

        viewModelScope.launch {
            try {
                repository.connect(etat.serverUrl, etat.username, etat.appToken)

                // La façade a pu remonter la bibliothèque toute seule si un
                // espace était déjà enregistré.
                val apres = repository.state()
                _uiState.update {
                    it.copy(
                        enCours = false,
                        suite = if (apres.hasWorkspace) {
                            SuiteConnexion.NAVIGATEUR
                        } else {
                            SuiteConnexion.CHOIX_ESPACE
                        },
                    )
                }
            } catch (_: ConversionVersCompteExistantException) {
                refuserConversion()
            } catch (e: CompteDejaPresentException) {
                _uiState.update { it.copy(enCours = false) }
                surCompteDejaPresent(e)
            } catch (e: OCnotesException) {
                _uiState.update {
                    it.copy(
                        enCours = false,
                        erreur = e.texte(),
                        erreurEstAuth = e.category == ErrorCategory.AUTH,
                    )
                }
            }
        }
    }

    /** Découvre l'IdP puis confie Authorization Code + PKCE au navigateur. */
    fun connecterAvecNavigateur() {
        val etat = _uiState.value
        if (etat.enCours) return
        if (etat.serverUrl.isBlank()) {
            _uiState.update { it.copy(erreur = null, erreurAdresse = true) }
            return
        }
        _uiState.update {
            it.copy(enCours = true, erreur = null, erreurAdresse = false, erreurEstAuth = false)
        }

        viewModelScope.launch {
            try {
                serveurOidcEnCours = etat.serverUrl
                // Lu au moment du geste : l'état chargé à l'ouverture de
                // l'écran a pu changer depuis (déconnexion, autre profil).
                val actuel = try {
                    repository.state()
                } catch (_: OCnotesException) {
                    null
                }
                val demande = oidcManager.authorizationRequest(
                    etat.serverUrl,
                    forcerSaisie = saisieImposeeApresRefus || saisieIdentifiantsImposee(actuel),
                )
                if (demande.hotesEtrangers.isEmpty()) {
                    _ouvrirNavigateurOidc.emit(demande.intent)
                } else {
                    intentEnAttente = demande.intent
                    _uiState.update {
                        it.copy(confirmationIdp = ConfirmationIdp(demande.hoteServeur, demande.hotesEtrangers))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                serveurOidcEnCours = null
                _uiState.update {
                    it.copy(enCours = false, erreur = Texte.de(eu.ocnotes.R.string.login_oidc_erreur))
                }
            }
        }
    }

    /** L'utilisateur reconnaît l'IdP d'un autre hôte : on ouvre le navigateur. */
    fun confirmerIdp() {
        val intent = intentEnAttente ?: return annulerIdp()
        intentEnAttente = null
        _uiState.update { it.copy(confirmationIdp = null) }
        _ouvrirNavigateurOidc.tryEmit(intent)
    }

    /** Refus de l'IdP proposé : rien n'est parti vers le navigateur. */
    fun annulerIdp() {
        intentEnAttente = null
        serveurOidcEnCours = null
        _uiState.update { it.copy(confirmationIdp = null, enCours = false) }
    }

    /** Reçoit le deep link AppAuth, échange le code et valide LibreGraph. */
    fun terminerConnexionOidc(data: Intent?) {
        val server = serveurOidcEnCours ?: _uiState.value.serverUrl
        if (data == null) {
            serveurOidcEnCours = null
            _uiState.update {
                it.copy(enCours = false, erreur = Texte.de(eu.ocnotes.R.string.login_oidc_annulee))
            }
            return
        }

        viewModelScope.launch {
            // Gardée hors du `try` : en cas de refus, ses jetons sont révoqués.
            var connexion: OidcConnexion? = null
            try {
                connexion = oidcManager.finishAuthorization(data)
                repository.connectOidc(
                    serverUrl = server,
                    subject = connexion.accountId,
                    accessToken = connexion.accessToken,
                    serializedState = connexion.serializedState,
                )
                val apres = repository.state()
                _uiState.update {
                    it.copy(
                        enCours = false,
                        suite = if (apres.hasWorkspace) {
                            SuiteConnexion.NAVIGATEUR
                        } else {
                            SuiteConnexion.CHOIX_ESPACE
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: ConversionVersCompteExistantException) {
                refuserConversion()
            } catch (e: CompteDejaPresentException) {
                _uiState.update { it.copy(enCours = false) }
                surCompteDejaPresent(e)
            } catch (e: OCnotesException) {
                if (estRefusAutreCompte(e)) {
                    // Session d'un compte dont ce profil ne veut pas : on ne
                    // la garde pas côté IdP, et la relance redemandera les
                    // identifiants au lieu de rouvrir ce même compte.
                    saisieImposeeApresRefus = true
                    connexion?.let { oidcManager.revoquerEnArrierePlan(it.serializedState) }
                    _uiState.update {
                        it.copy(enCours = false, erreur = Texte.de(eu.ocnotes.R.string.login_oidc_autre_compte))
                    }
                } else {
                    _uiState.update {
                        it.copy(enCours = false, erreur = Texte.de(eu.ocnotes.R.string.login_oidc_erreur))
                    }
                }
            } catch (_: Throwable) {
                _uiState.update {
                    it.copy(enCours = false, erreur = Texte.de(eu.ocnotes.R.string.login_oidc_erreur))
                }
            } finally {
                serveurOidcEnCours = null
            }
        }
    }

    /**
     * Démarre sans serveur, ou abandonne un branchement sans toucher aux notes.
     *
     * [nom] : nom du nouveau profil local, déjà complété par l'écran (saisi,
     * ou numéroté si le champ est resté vide). `null` quand on reste en mode
     * local : le profil garde le nom qu'il a déjà.
     */
    fun continuerEnLocal(nom: String? = null) {
        if (_uiState.value.enCours) return
        _uiState.update { it.copy(enCours = true, erreur = null, erreurEstAuth = false) }

        viewModelScope.launch {
            try {
                demarrerProfilLocal(nom, repository::startLocal, repository::nommerLocal)
                _uiState.update { it.copy(enCours = false, suite = SuiteConnexion.NAVIGATEUR) }
            } catch (e: OCnotesException) {
                _uiState.update { it.copy(enCours = false, erreur = e.texte()) }
            }
        }
    }

    /**
     * Le compte visé est déjà ouvert dans un autre profil : la conversion est
     * abandonnée, le profil local et ses notes restent tels quels. L'écran
     * reste ouvert, avec « Rester en mode local » pour revenir aux notes.
     */
    private fun refuserConversion() {
        _uiState.update {
            it.copy(
                enCours = false,
                erreur = Texte.de(eu.ocnotes.R.string.conversion_compte_deja_present),
                erreurEstAuth = false,
            )
        }
    }

    /** Consommé par l'écran après la navigation, pour ne pas naviguer deux fois. */
    fun suiteConsommee() = _uiState.update { it.copy(suite = null) }

    companion object {
        private const val KEY_OIDC_SERVER = "oidc_server"

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                LoginViewModel(
                    container.repository,
                    container.tokenStore,
                    container.oidcManager,
                    createSavedStateHandle(),
                    surCompteDejaPresent = { e ->
                        container.lancerGesteCompte { adopterCompteExistant(e.existantId, e.nouveauId) }
                    },
                )
            }
        }
    }
}

/**
 * Passe le profil en mode local puis lui donne [nom] (`null` : garder le nom
 * actuel).
 *
 * L'ordre compte : c'est [demarrer] (`startLocal`) qui fait passer le profil
 * en « local » dans le registre, et `renommerLocal` ignore un profil serveur.
 * Nommer avant ferait perdre le nom sans erreur. Si [demarrer] échoue, le
 * profil n'est pas nommé. Testé dans `NommageProfilLocalTest`.
 */
internal suspend fun demarrerProfilLocal(
    nom: String?,
    demarrer: suspend () -> Unit,
    nommer: suspend (String) -> Unit,
) {
    demarrer()
    if (nom != null) nommer(nom)
}

/** Mode d'authentification comparé après normalisation (casse, blancs). */
private fun estOidc(etat: AppStateDto): Boolean = etat.authMode.trim().lowercase() == AuthMode.OIDC

/**
 * Nom d'utilisateur à pré-remplir dans le formulaire App Token. Vide pour une
 * session OIDC : `username` y est le subject, un identifiant opaque que
 * l'utilisateur ne reconnaîtrait pas, et qu'il enverrait comme login s'il
 * passait ensuite par un App Token.
 */
internal fun nomPreRempli(etat: AppStateDto?): String =
    if (etat == null || estOidc(etat)) "" else etat.username.trim()

/**
 * Vrai si l'IdP doit redemander les identifiants (`prompt=login`) au lieu de
 * rouvrir la session du navigateur. Seule exception : la reconnexion d'un
 * profil déjà lié à une session OIDC de ce serveur (jeton expiré), où le même
 * compte est attendu. Profil neuf, déconnecté, local ou en App Token : on
 * veut pouvoir choisir un autre compte que celui du navigateur.
 */
internal fun saisieIdentifiantsImposee(etat: AppStateDto?): Boolean =
    etat == null || etat.serverUrl.isBlank() || !estOidc(etat)

/** Code du cœur Go quand l'identité ne correspond pas au profil (`CodeAccountMismatch`). */
private const val CODE_COMPTE_DIFFERENT = "ACCOUNT_MISMATCH"

/** Vrai si le cœur a refusé la connexion parce qu'elle ouvre un autre compte que celui du profil. */
internal fun estRefusAutreCompte(e: OCnotesException): Boolean =
    e.code.trim().uppercase() == CODE_COMPTE_DIFFERENT

package eu.ocnotes.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import eu.ocnotes.data.auth.OidcManager
import eu.ocnotes.data.auth.renouvellementPassager
import eu.ocnotes.data.auth.renouvellementRefuse
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mobile.Mobile
import mobile.App as GoApp
import net.openid.appauth.AuthorizationException
import java.io.File
import java.security.ProviderException

/**
 * Issue d'une tentative de remontée de session hors ligne.
 */
enum class RestoreOutcome {
    /** Rien d'enregistré, ou pas de token : écran de connexion. */
    AUCUNE_SESSION,

    /** Bibliothèque montée, l'utilisateur peut aller à ses notes. */
    PRETE,

    /** Le stockage local est prêt ; aucun token ni serveur n'est nécessaire. */
    LOCALE,

    /**
     * Un compte est enregistré mais aucun espace n'a été choisi. Il faut
     * `Connect` puis la sélection d'espace — et donc du réseau.
     */
    SANS_ESPACE,
}

/** Issue de la validation en ligne du token. */
enum class ValidationSession {
    VALIDEE,

    /** Le serveur a refusé le token : il faut une nouvelle saisie. */
    TOKEN_REFUSE,

    /** Serveur injoignable. Sans conséquence : le cache prend le relais. */
    HORS_LIGNE,
}

/**
 * Seul point de contact avec la façade Go.
 *
 * Trois responsabilités, et rien d'autre :
 *
 *  - **basculer sur [Dispatchers.IO]** — tous les appels de la façade sont
 *    bloquants, y compris ceux qui parlent au réseau ;
 *  - **traduire le JSON** en objets Kotlin (voir `Dto.kt`), hors du thread
 *    principal lui aussi — jamais `json.decodeFromString(call { … })`, qui
 *    décode au retour, sur le thread de l'appelant : passer par [callJson] ;
 *  - **normaliser les erreurs** en [OCnotesException], catégorie comprise.
 *
 * Aucune règle métier ici : elle vit en Go, sous `internal/`, où elle est
 * testée. Aucun ViewModel ne touche `mobile.App` directement.
 */
class OCnotesRepository(
    private val dataDir: String,
    private val accountId: String,
    private val accountRegistry: AccountRegistry,
    private val tokenStore: TokenStore,
    private val oidcManager: OidcManager,
    private val preferences: PreferencesAffichage,
) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val initMutex = Mutex()
    private val sessionMutex = Mutex()
    /** Empêche une passe WorkManager de chevaucher une transition de stockage. */
    private val operationMutex = Mutex()
    /**
     * Sérialise le renouvellement OIDC : deux appels concurrents
     * dérouleraient `freshToken` en parallèle, dépenseraient le même refresh
     * token et — avec la rotation activée côté OpenCloud — invalideraient la
     * session.
     */
    private val oidcRefreshMutex = Mutex()

    /** Dernier access token OIDC poussé au cœur Go, pour ne pas le repasser en boucle. */
    @Volatile
    private var oidcTokenPousseAuCoeur: String? = null

    @Volatile
    private var goApp: GoApp? = null

    /**
     * Vrai quand la façade Go est utilisable : bibliothèque distante montée,
     * ou Store ouvert comme stockage définitif en mode local.
     *
     * Distinct de `AppStateDto.connected`, qui signifie seulement qu'un
     * serveur et un compte sont enregistrés : après un redémarrage, il faut
     * toujours repasser le token à la façade.
     */
    @Volatile
    var sessionOpen: Boolean = false
        private set

    private val _sessionValidee = MutableStateFlow(false)

    /**
     * Vrai une fois le token vérifié auprès du serveur par `Connect`.
     *
     * `Restore` ouvre une session utilisable sans réseau, mais sans preuve que
     * le token soit encore bon. Les écrans surveillent ce drapeau pour se
     * rafraîchir quand la validation finit par aboutir.
     */
    val sessionValidee: StateFlow<Boolean> = _sessionValidee.asStateFlow()

    private val _pendingCount = MutableStateFlow(0)

    /** Nombre d'opérations en attente, observable par les écrans. */
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    private val _syncInProgress = MutableStateFlow(false)

    /** Vrai uniquement pendant une passe de synchronisation réellement exécutée. */
    val syncInProgress: StateFlow<Boolean> = _syncInProgress.asStateFlow()

    private val _lastSync = MutableStateFlow<SyncResultDto?>(null)

    /** Résultat de la dernière passe de synchronisation, quelle qu'en soit l'issue. */
    val lastSync: StateFlow<SyncResultDto?> = _lastSync.asStateFlow()

    private val _sessionExpired = MutableStateFlow(false)

    private val _mode = MutableStateFlow(AppMode.UNSET)

    /** Mode courant, partagé par les écrans qui doivent adapter leurs gestes. */
    val mode: StateFlow<String> = _mode.asStateFlow()

    /**
     * Passe à vrai quand le serveur a refusé le token en arrière-plan.
     *
     * L'interface le surveille pour ramener l'utilisateur à l'écran de
     * connexion : un token expiré ne se répare pas en réessayant.
     */
    val sessionExpired: StateFlow<Boolean> = _sessionExpired.asStateFlow()

    /**
     * Recopie dans le registre ce que le cœur Go sait du compte : le tiroir
     * liste les profils sans ouvrir leur cœur. Le nom vient de LibreGraph, lu
     * par le cœur à chaque connexion ; vide, il ne remplace pas celui qu'on a.
     */
    private suspend fun enregistrerCompte() {
        val current = state()
        if (current.mode != AppMode.SERVER) return
        accountRegistry.recordAuthenticated(
            accountId, current.serverUrl, current.username, current.authMode, current.identityKey,
            displayName = current.displayName.ifBlank { null },
        )
    }

    /**
     * Même chose après une restauration ou une revalidation, où la session est
     * déjà acquise : un registre qu'on n'a pas pu tenir à jour ne la remet pas
     * en cause, la prochaine passe s'en chargera.
     */
    private suspend fun enregistrerCompteSansEchec() {
        try {
            enregistrerCompte()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Marque la session comme perdue. Ne touche pas au token enregistré :
     * l'écran de connexion le repropose, le nom d'utilisateur et l'URL avec. */
    fun invalidateSession(origine: String = "inconnue") {
        journal("session invalidée (origine=$origine)") // i18n-ok : trace de diagnostic
        sessionOpen = false
        oidcTokenPousseAuCoeur = null
        _sessionValidee.value = false
        _sessionExpired.value = true
    }

    /** Acquitte le signal, une fois l'utilisateur ramené à l'écran de connexion. */
    fun acknowledgeSessionExpired() {
        _sessionExpired.value = false
    }

    // --- Plomberie ---------------------------------------------------------

    /**
     * Ouvre l'application Go, une seule fois pour la vie du processus.
     *
     * `NewApp` lit le cache et la configuration sur disque : c'est du travail
     * bloquant, jamais du réseau.
     */
    private suspend fun app(): GoApp {
        goApp?.let { return it }
        return initMutex.withLock {
            goApp ?: withContext(Dispatchers.IO) {
                try {
                    Mobile.newApp(dataDir)
                } catch (t: Throwable) {
                    throw OCnotesException.from(t)
                }
            }.also {
                // Le réglage appartient aux préférences Android, jamais au
                // compte. Il est appliqué dès l'ouverture du cache.
                // Un cache déjà rempli de brouillons peut rester au-dessus
                // d'un quota abaissé : l'application doit tout de même
                // démarrer pour laisser l'utilisateur synchroniser ce travail.
                runCatching { it.setCacheQuota(preferences.quotaCache.value) }
                goApp = it
            }
        }
    }

    /** Exécute un appel de la façade hors du thread principal, erreur normalisée. */
    private suspend fun <T> call(block: (GoApp) -> T): T {
        val instance = app()
        return withContext(Dispatchers.IO) {
            try {
                block(instance)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                throw OCnotesException.from(t)
            }
        }
    }

    /** Renouvelle OIDC avant un geste susceptible de joindre le serveur. */
    private suspend fun <T> authenticatedCall(block: (GoApp) -> T): T {
        refreshOidcToken(allowStaleOnFailure = true)
        return call(block)
    }

    /**
     * [call], puis décodage de la réponse JSON — **hors du thread principal
     * lui aussi**.
     *
     * Décoder une réponse de la façade n'est pas gratuit : `prepareEdit` sur
     * une note de 285 ko prenait 139 ms sur le thread principal du téléphone,
     * 418 ms quand la note porte une image (section 7 bis
     * d'`ARCHITECTURE.md`). Un appel Go déporté sur `IO` dont on décode le
     * résultat au retour ne déporte que la moitié du travail.
     *
     * Une erreur de décodage garde son type : elle n'est pas une erreur du
     * cœur et ne passe pas par [OCnotesException.from].
     */
    private suspend inline fun <reified T> callJson(noinline block: (GoApp) -> String): T {
        val brut = call(block)
        return withContext(Dispatchers.Default) { json.decodeFromString<T>(brut) }
    }

    /** [callJson] derrière un renouvellement OIDC, comme [authenticatedCall]. */
    private suspend inline fun <reified T> authenticatedCallJson(noinline block: (GoApp) -> String): T {
        val brut = authenticatedCall(block)
        return withContext(Dispatchers.Default) { json.decodeFromString<T>(brut) }
    }

    /** Encode une requête pour la façade hors du thread principal. */
    private suspend inline fun <reified T> encoder(valeur: T): String =
        withContext(Dispatchers.Default) { json.encodeToString(valeur) }

    // --- État et session ---------------------------------------------------

    suspend fun state(): AppStateDto {
        val result: AppStateDto = callJson { it.stateJSON() }
        _mode.value = result.mode
        return result
    }

    suspend fun cacheState(): CacheStateDto =
        callJson { it.cacheStateJSON() }

    suspend fun setCacheQuota(quota: Long) {
        call { it.setCacheQuota(quota) }
    }

    suspend fun pruneCache() {
        call { it.pruneCache() }
    }

    /**
     * Donne son nom au profil local qu'on vient de créer. Libellé Android
     * seulement (voir `AccountRegistry.renommerLocal`).
     */
    suspend fun nommerLocal(nom: String) {
        accountRegistry.renommerLocal(accountId, nom)
    }

    /** Choisit le stockage exclusivement local au premier lancement. */
    suspend fun startLocal() {
        call { it.startLocal() }
        sessionOpen = true
        _sessionValidee.value = false
        _sessionExpired.value = false
        _pendingCount.value = 0
        _lastSync.value = null
        _mode.value = AppMode.LOCAL
        reconcileLocalMetadata()
    }

    /**
     * Ouvre une session et enregistre le token.
     *
     * `Connect` fait un appel réseau réel pour valider les identifiants : une
     * erreur `AUTH` signifie que le token est refusé, une erreur `HTTP` que le
     * serveur n'a pas répondu. Le token n'est écrit qu'en cas de succès.
     */
    suspend fun connect(serverUrl: String, username: String, appToken: String) {
        val token = appToken.trim()
        call { it.connect(serverUrl.trim(), username.trim(), token) }
        refuserDoublon()
        enregistrerSecret { tokenStore.saveAppToken(token) }
        // La connexion est acquise : un registre en panne (disque plein,
        // profil retiré entre-temps) ne doit ni la faire échouer ni faire
        // planter l'écran. Le prochain restore le remettra à jour.
        enregistrerCompteSansEchec()
        sessionOpen = true
        _sessionValidee.value = true
        _sessionExpired.value = false
        refreshPending()
    }

    /**
     * Refuse d'enregistrer une identité qu'un autre profil porte déjà.
     *
     * Deux profils sur le même compte auraient chacun leur cache et leur
     * synchronisation, et pousseraient les mêmes notes l'un contre l'autre.
     * Appelé avant d'écrire le secret : rien n'est gardé de cette connexion.
     * Le profil vide, lui, est retiré par l'appelant (`adopterCompteExistant`).
     *
     * Sauf conversion d'un profil local : ses notes n'ont pas d'autre copie, le
     * profil n'est jamais retiré. `Connect` n'a rien persisté en mode local ;
     * `startLocal` défait le client qu'il a posé en mémoire, comme le bouton
     * « Rester en mode local ».
     */
    private suspend fun refuserDoublon() {
        val etat = state()
        val existant = accountRegistry.profilDeMemeIdentite(etat.identityKey, sauf = accountId)
            ?: return
        journal("connexion refusée : identité déjà portée par ${existant.id.take(8)}") // i18n-ok : trace de diagnostic
        if (etat.mode == AppMode.LOCAL) {
            try {
                call { it.startLocal() }
            } catch (_: OCnotesException) {
                // « Rester en mode local », sur l'écran de connexion, refera
                // l'annulation : les notes, elles, n'ont pas bougé.
            }
            throw ConversionVersCompteExistantException()
        }
        throw CompteDejaPresentException(existant.id, accountId)
    }

    /**
     * Écrit le secret d'une connexion validée. Le Keystore et les préférences
     * lèvent des exceptions hors de [OCnotesException] (ProviderException,
     * IllegalStateException) : non converties, elles traversaient l'écran de
     * connexion et faisaient planter l'application.
     */
    private suspend inline fun enregistrerSecret(crossinline ecriture: suspend () -> Unit) {
        try {
            ecriture()
        } catch (e: CancellationException) {
            throw e
        } catch (e: OCnotesException) {
            throw e
        } catch (e: Exception) {
            journal("secret non enregistré (${e.javaClass.simpleName})") // i18n-ok : trace de diagnostic
            throw OCnotesException(ErrorCategory.LOCAL, CODE_STOCKAGE, e.javaClass.simpleName, e)
        }
    }

    /**
     * Termine le parcours navigateur et ouvre le même espace qu'une session classique.
     *
     * [subject] est l'identifiant OIDC du compte, à ne pas confondre avec
     * `accountId`, l'UUID du profil local : sous le même nom, le paramètre
     * masquait la propriété et le registre recevait le subject.
     */
    suspend fun connectOidc(
        serverUrl: String,
        subject: String,
        accessToken: String,
        serializedState: String,
    ) {
        call { it.connectOIDC(serverUrl.trim(), subject, accessToken) }
        refuserDoublon()
        enregistrerSecret { tokenStore.saveOidcState(serializedState) }
        // Même règle qu'en App Token : le registre se répare au restore.
        enregistrerCompteSansEchec()
        sessionOpen = true
        _sessionValidee.value = true
        _sessionExpired.value = false
        refreshPending()
    }

    /**
     * Remonte la session depuis la configuration, **sans aucun appel réseau**.
     *
     * C'est le chemin de démarrage normal, et il fonctionne hors connexion :
     * `Restore` reconstruit le client et la bibliothèque à partir de ce que la
     * configuration a retenu, sans rien demander au serveur. L'utilisateur
     * ouvre ses notes dans le métro.
     *
     * Ne jamais démarrer par [connect] : celui-ci valide les identifiants en
     * ligne, échoue sans réseau, et laisse alors la bibliothèque nulle — ce
     * qui fait échouer jusqu'aux appels capables de se replier sur le cache.
     */
    suspend fun restore(): RestoreOutcome = sessionMutex.withLock {
        if (sessionOpen) {
            return@withLock if (_mode.value == AppMode.LOCAL) {
                RestoreOutcome.LOCALE
            } else {
                RestoreOutcome.PRETE
            }
        }

        // Un cœur qui ne s'ouvre pas (NewApp en échec) levait ici, hors de
        // tout `try`, et faisait planter le démarrage à chaque lancement.
        val current = try {
            state()
        } catch (e: OCnotesException) {
            journal("restore : état du cœur illisible (${e.category}/${e.code})") // i18n-ok : trace de diagnostic
            return@withLock RestoreOutcome.AUCUNE_SESSION
        }
        if (current.mode == AppMode.LOCAL) {
            // NewApp a déjà rouvert le Store persistant. Le mode local n'a ni
            // bibliothèque distante à monter, ni secret à récupérer. Il
            // répare aussi un nettoyage Android interrompu après le commit Go.
            sessionOpen = true
            _sessionValidee.value = false
            _sessionExpired.value = false
            _pendingCount.value = 0
            reconcileLocalMetadata()
            return@withLock RestoreOutcome.LOCALE
        }
        if (!current.connected && registreDitLocal()) {
            // Le registre Android connaît ce profil comme local, mais le cœur
            // répond « mode vide ». Une configuration perdue seule n'arrive
            // plus ici — le cœur se reconnaît à son cache (`recoverLocalMode`)
            // — : il a fallu perdre l'index avec elle, et le drapeau du cache
            // avec lui. Les notes sont toujours là ; relancer le mode local ne
            // risque rien, alors que l'écran de connexion laisserait croire à
            // un profil neuf.
            journal("restore : profil local sans configuration, mode local relancé") // i18n-ok : trace de diagnostic
            return@withLock try {
                call { it.startLocal() }
                sessionOpen = true
                _sessionValidee.value = false
                _sessionExpired.value = false
                _pendingCount.value = 0
                _mode.value = AppMode.LOCAL
                reconcileLocalMetadata()
                RestoreOutcome.LOCALE
            } catch (e: CancellationException) {
                throw e
            } catch (e: OCnotesException) {
                journal("restore : relance du mode local refusée (${e.category}/${e.code})") // i18n-ok : trace de diagnostic
                RestoreOutcome.AUCUNE_SESSION
            }
        }
        if (!current.connected) {
            journal("restore : aucune session (connected=false, mode=${current.mode}, auth=${current.authMode})") // i18n-ok : trace de diagnostic
            return@withLock RestoreOutcome.AUCUNE_SESSION
        }

        try {
            if (current.authMode == AuthMode.OIDC) {
                // L'état AppAuth suffit : un access token vide ou expiré ouvre
                // quand même le cache, et le premier appel en ligne déclenchera
                // son renouvellement.
                val serialized = tokenStore.oidcState()
                    ?: return@withLock RestoreOutcome.AUCUNE_SESSION.also {
                        journal("restore : connecté côté Go mais état OIDC absent du TokenStore") // i18n-ok : trace de diagnostic
                    }
                call { it.restoreOIDC(oidcManager.lastAccessToken(serialized).orEmpty()) }
            } else {
                val token = tokenStore.appToken()
                    ?: return@withLock RestoreOutcome.AUCUNE_SESSION.also {
                        journal("restore : connecté côté Go mais App Token absent du TokenStore") // i18n-ok : trace de diagnostic
                    }
                call { it.restore(token) }
            }
            sessionOpen = true
            _sessionExpired.value = false
            refreshPending()
            enregistrerCompteSansEchec()
            RestoreOutcome.PRETE
        } catch (e: CancellationException) {
            throw e
        } catch (e: OCnotesException) {
            if (e.secretIndisponible) {
                // Keystore momentanément muet : le secret n'est ni lu ni
                // effacé. Sans lui, pas de session à remonter ; rien ne dit
                // pour autant qu'il manque un espace.
                journal("restore : Keystore indisponible") // i18n-ok : trace de diagnostic
                return@withLock RestoreOutcome.AUCUNE_SESSION
            }
            // Aucun réseau n'entre en jeu ici : le seul échec possible est
            // l'absence d'espace enregistré. Il faut alors passer par Connect
            // puis la sélection d'espace.
            journal("restore : sans espace (${e.category}/${e.code})") // i18n-ok : trace de diagnostic
            RestoreOutcome.SANS_ESPACE
        }
    }

    /** Vrai si le registre classe le profil de ce dépôt parmi les profils locaux. */
    private fun registreDitLocal(): Boolean =
        accountRegistry.accounts.firstOrNull { it.id == accountId }?.kind == "local"

    /**
     * Valide le token auprès du serveur, en arrière-plan.
     *
     * Appelé après un [restore] réussi. Un refus `AUTH` est le seul cas qui
     * mérite d'interrompre l'utilisateur ; une panne réseau se laisse ignorer,
     * l'application reste utilisable sur le cache.
     *
     * Un `Connect` réussi remonte aussi la bibliothèque côté Go : les listings
     * suivants repartent du serveur.
     */
    suspend fun validerSession(): ValidationSession {
        return try {
            // Dans le `try` : un cœur illisible vaut « pas de verdict », pas un plantage.
            val current = state()
            if (current.authMode == AuthMode.OIDC) {
                // Sans forcer : un access token encore valide suffit à la
                // validation, le renouvellement n'a lieu que s'il est dû.
                // Le refus du serveur, plus bas, est le seul cas qui force.
                val token = refreshOidcToken(allowStaleOnFailure = false)
                    ?: return ValidationSession.TOKEN_REFUSE.also {
                        journal("validation : aucun état OIDC à renouveler") // i18n-ok : trace de diagnostic
                    }
                try {
                    call { it.connectOIDC(current.serverUrl, current.username, token) }
                } catch (e: OCnotesException) {
                    if (!e.isAuth) throw e
                    // Jeton refusé avant son échéance (révoqué, IdP
                    // redémarré) : un renouvellement forcé peut encore
                    // sauver la session. Son refus, lui, est définitif.
                    journal("validation : jeton refusé, renouvellement forcé") // i18n-ok : trace de diagnostic
                    val neuf = try {
                        refreshOidcToken(allowStaleOnFailure = false, force = true)
                    } catch (echec: OCnotesException) {
                        // Seule une panne passagère (réseau, Keystore muet)
                        // laisse un doute (« hors ligne »). Pas de refresh token, état inutilisable :
                        // le refus du serveur reste le verdict.
                        if (echec.secretIndisponible || echecPassager(echec)) throw echec
                        throw e
                    } ?: throw e
                    call { it.connectOIDC(current.serverUrl, current.username, neuf) }
                }
            } else {
                val token = tokenStore.appToken()
                    ?: return ValidationSession.TOKEN_REFUSE.also {
                        journal("validation : App Token absent du TokenStore") // i18n-ok : trace de diagnostic
                    }
                call { it.connect(current.serverUrl, current.username, token) }
            }
            sessionOpen = true
            _sessionValidee.value = true
            _sessionExpired.value = false
            refreshPending()
            enregistrerCompteSansEchec()
            ValidationSession.VALIDEE
        } catch (e: CancellationException) {
            throw e
        } catch (e: OCnotesException) {
            if (e.category == ErrorCategory.AUTH) {
                journal("validation refusée (${e.category}/${e.code})") // i18n-ok : trace de diagnostic
                invalidateSession("validation")
                ValidationSession.TOKEN_REFUSE
            } else {
                // Keystore indisponible compris : LOCAL, donc pas de verdict.
                // L'utilisateur garde ses notes, la session n'est pas touchée.
                journal("validation sans verdict (${e.category}/${e.code})") // i18n-ok : trace de diagnostic
                ValidationSession.HORS_LIGNE
            }
        }
    }

    /**
     * Après un refus `AUTH` du serveur : en OIDC, tente un renouvellement
     * forcé. Vrai si un nouvel access token a été obtenu et poussé au cœur :
     * l'appelant peut alors rejouer son geste une fois avant de déclarer la
     * session perdue. Toujours faux en App Token, qu'aucun renouvellement ne
     * répare.
     *
     * Relance l'erreur [secretIndisponible] : un Keystore momentanément muet
     * ne prouve pas que la session soit perdue, l'appelant doit réessayer
     * plus tard au lieu de l'invalider.
     */
    suspend fun renouvelerApresRefus(): Boolean = try {
        if (state().authMode != AuthMode.OIDC) {
            false
        } else {
            journal("refus du serveur : renouvellement forcé") // i18n-ok : trace de diagnostic
            refreshOidcToken(allowStaleOnFailure = false, force = true) != null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: OCnotesException) {
        if (e.secretIndisponible) throw e
        false
    }

    /**
     * Garantit que la bibliothèque est montée, sans propager d'échec.
     *
     * Forme adaptée aux tâches de fond. Elle ne passe pas par `Connect` : la
     * synchronisation n'a besoin que d'une bibliothèque montée, et `Restore`
     * la lui donne sans aller-retour réseau supplémentaire.
     */
    suspend fun ensureSession(): Boolean = try {
        restore() == RestoreOutcome.PRETE
    } catch (e: CancellationException) {
        throw e
    } catch (_: OCnotesException) {
        false
    }

    /**
     * Efface session, configuration, cache **et** token.
     *
     * Le token part après `disconnect()` : si l'effacement côté Go échoue, on
     * n'a pas laissé une configuration orpheline sans secret pour s'y
     * reconnecter.
     */
    suspend fun disconnect() {
        operationMutex.withLock {
            journal("déconnexion demandée") // i18n-ok : trace de diagnostic
            // Sous le verrou du renouvellement : aucun refresh ne peut finir
            // entre la lecture de l'état et son effacement, ni réécrire un
            // secret effacé, et l'état lu est le dernier (rotation comprise).
            val etatOidc = oidcRefreshMutex.withLock {
                // Lu avant l'effacement, pour la révocation. Illisible : tant
                // pis, la déconnexion locale passe avant tout.
                val etat = try {
                    tokenStore.oidcState()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                call { it.disconnect() }
                // Le cœur est vidé : à partir d'ici, plus rien ne doit faire
                // échouer la déconnexion. Un Keystore ou un registre en panne
                // laissait l'appli planter, secret en place et tiroir périmé.
                bestEffortLocalCleanup { tokenStore.clear() }
                bestEffortLocalCleanup { accountRegistry.recordDisconnected(accountId) }
                etat
            }
            // Après le nettoyage local et sans l'attendre : une appli tuée
            // pendant la requête ne laisse plus de secret derrière elle.
            etatOidc?.let { oidcManager.revoquerEnArrierePlan(it) }
            sessionOpen = false
            oidcTokenPousseAuCoeur = null
            _sessionValidee.value = false
            _pendingCount.value = 0
            _lastSync.value = null
            _mode.value = AppMode.UNSET
        }
    }

    // --- Espaces -----------------------------------------------------------

    suspend fun listDrives(): List<DriveDto> =
        authenticatedCallJson { it.listDrivesJSON() }

    suspend fun selectWorkspace(driveId: String, root: String) {
        authenticatedCall { it.selectWorkspace(driveId, root) }
    }

    /** Termine le branchement commencé par [connect] depuis le mode local. */
    suspend fun attach(driveId: String, root: String, adopt: Boolean): AttachResultDto {
        return operationMutex.withLock {
            val request = encoder(AttachRequestDto(driveId, root, adopt))
            val result: AttachResultDto = authenticatedCallJson { it.attachJSON(request) }
            sessionOpen = true
            _sessionValidee.value = true
            _sessionExpired.value = false
            _mode.value = AppMode.SERVER
            refreshPending()
            // Le cœur a déjà commis le mode serveur. Une panne du registre ne
            // doit pas transformer ce succès en faux échec ; restore réparera.
            enregistrerCompteSansEchec()
            result
        }
    }

    suspend fun detachPlan(): DetachPlanDto = operationMutex.withLock {
        authenticatedCallJson { it.detachPlanJSON() }
    }

    suspend fun downloadBatch(max: Int = 25): DownloadReportDto = operationMutex.withLock {
        authenticatedCallJson { it.downloadBatchJSON(max.toLong()) }
    }

    /** Coupe le serveur une fois les écritures poussées et les contenus rapatriés. */
    suspend fun detach(): DetachResultDto {
        return operationMutex.withLock {
            journal("détachement vers le mode local") // i18n-ok : trace de diagnostic
            val result: DetachResultDto = authenticatedCallJson { it.detachJSON() }
            sessionOpen = true
            oidcTokenPousseAuCoeur = null
            _sessionValidee.value = false
            _sessionExpired.value = false
            _pendingCount.value = 0
            _lastSync.value = null
            _mode.value = AppMode.LOCAL
            // DetachJSON est le point de commit. Les trois écritures Android
            // suivantes sont du nettoyage réparable, jamais une raison de
            // réannoncer l'échec d'une transition déjà accomplie.
            reconcileLocalMetadata()
            result
        }
    }

    private suspend fun reconcileLocalMetadata() {
        bestEffortLocalCleanup { retainCoreQuota() }
        bestEffortLocalCleanup { tokenStore.clear() }
        bestEffortLocalCleanup { accountRegistry.recordLocal(accountId) }
    }

    private suspend inline fun bestEffortLocalCleanup(crossinline operation: suspend () -> Unit) {
        try {
            operation()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Le mode durable du cœur fait foi. Le prochain restore rejoue les
            // nettoyages sans exposer une session serveur depuis le mode local.
        }
    }

    /**
     * Le cœur relève le seuil à l'entrée en mode local. Sans recopier cette
     * valeur, le prochain démarrage réappliquerait l'ancienne préférence
     * Android (250 Mio par défaut) et annulerait silencieusement ce garde-fou.
     */
    private suspend fun retainCoreQuota() {
        val adjusted = cacheState().quota
        if (preferences.quotaCache.value != adjusted) {
            preferences.definirQuotaCache(adjusted)
        }
    }

    /** Nom de dossier proposé au premier démarrage (`Notes`). */
    suspend fun defaultRoot(): String = withContext(Dispatchers.IO) { Mobile.defaultRoot() }

    // --- Navigation --------------------------------------------------------

    /**
     * Contenu d'un dossier, dossiers d'abord — l'ordre vient de Go, on ne le
     * retrie pas.
     *
     * Un `fromCache` à vrai signale un listing servi hors connexion.
     */
    suspend fun listFolder(dir: String): FolderListingDto =
        authenticatedCallJson { it.listFolderJSON(dir) }

    /**
     * Inventaire complet, à plat : toutes les notes, aucun dossier.
     *
     * Le dossier de chaque note se lit dans son `path`, dont il est le
     * préfixe — la façade n'ajoute pas de champ pour ça.
     */
    suspend fun listAll(): FolderListingDto =
        authenticatedCallJson { it.listAllJSON() }

    /**
     * Reconstruit l'inventaire sans rien renvoyer.
     *
     * Pour le travailleur de synchronisation : il vient de pousser, donc
     * l'inventaire du serveur a changé, mais personne ne regarde l'écran.
     * Un échec ne remonte pas — l'inventaire précédent reste valable, et une
     * synchronisation réussie ne doit pas être rapportée en échec pour ça.
     */
    suspend fun refreshIndex() {
        try {
            authenticatedCall { it.refreshIndex() }
        } catch (_: OCnotesException) {
            // Sans conséquence : le prochain affichage réessaiera.
        }
    }

    /**
     * Tous les dossiers connus, pour choisir une destination.
     *
     * Servi depuis le cache, sans réseau : un sélecteur doit s'ouvrir tout de
     * suite. La première entrée, de chemin vide, est le dossier de notes.
     */
    suspend fun folders(): List<FolderRefDto> =
        callJson { it.foldersJSON() }

    /**
     * Cherche [query] dans le texte des notes de [dir] et de ses sous-dossiers
     * ([dir] vide : toute la bibliothèque). Sans réseau : seules les notes
     * déjà sur l'appareil sont lues, les autres sont comptées dans `skipped`.
     */
    suspend fun search(query: String, dir: String): RechercheTexteDto {
        val debut = System.nanoTime()
        val reponse: RechercheTexteDto = callJson { it.searchJSON(query, dir) }
        // Durée et volume seulement : ni le terme ni les extraits ne vont au
        // journal. Sert à la mesure sur téléphone (seuil de 500 ms).
        Log.i(TAG, "recherche texte : ${(System.nanoTime() - debut) / 1_000_000} ms, ${reponse.results.size} trouvées, ${reponse.skipped} non fouillées, annulée=${reponse.cancelled}") // i18n-ok : mesure
        return reponse
    }

    /**
     * Abandonne la recherche dans le texte en cours côté Go : elle revient
     * annulée au lieu de finir de lire toutes les notes pour rien. Un simple
     * compteur atomique, sans blocage : appelable depuis le thread principal.
     * Rien à faire si l'application Go n'est pas encore ouverte.
     */
    fun cancelSearch() {
        goApp?.cancelSearch()
    }

    /**
     * Rend la mémoire que le cœur garde pour accélérer la recherche dans le
     * texte (jusqu'à 32 Mo, tous profils confondus). La recherche suivante
     * relit les notes, comme à froid. Un simple vidage de table, appelable
     * depuis le thread principal ; rien à faire si le cœur n'est pas ouvert,
     * et surtout pas l'ouvrir pour cela.
     */
    fun oublierTextesPrepares() {
        goApp?.oublierTextesPrepares()
    }

    /** Longueur de requête à partir de laquelle [search] fouille le texte. */
    fun searchMinLength(): Int = Mobile.searchMinLength().toInt()

    /** Droits connus d'un chemin, servis depuis l'index local sans réseau. */
    suspend fun capabilities(path: String): CapabilitiesDto =
        callJson { it.capabilitiesJSON(path) }

    suspend fun readNote(notePath: String): String = authenticatedCall { it.readNote(notePath) }

    /**
     * Enregistre une note.
     *
     * **Ne peut pas échouer faute de réseau** : l'écriture va dans le cache
     * local et l'opération est empilée dans une file persistée. Ne jamais
     * afficher d'erreur réseau ici — il n'y en a pas.
     */
    suspend fun writeNote(notePath: String, content: String) {
        call { it.writeNote(notePath, content) }
        refreshPending()
    }

    suspend fun refreshNote(notePath: String) {
        authenticatedCall { it.refreshNote(notePath) }
    }

    suspend fun createNote(dir: String, name: String, content: String): NoteRefDto =
        callJson { it.createNoteJSON(dir, name, content) }

    suspend fun createFolder(dir: String, name: String): NoteRefDto =
        callJson { it.createFolderJSON(dir, name) }

    /** Renomme et renvoie le **nouveau chemin**, que l'appelant doit adopter. */
    suspend fun rename(itemPath: String, newName: String): String =
        call { it.rename(itemPath, newName) }

    /** Déplace vers un autre dossier et renvoie le **nouveau chemin**. */
    suspend fun move(itemPath: String, targetDir: String): String =
        call { it.move(itemPath, targetDir) }

    /**
     * Duplique une note vers un autre dossier et renvoie la copie créée.
     *
     * Réservé aux notes côté façade : un dossier ou un document est refusé. Le
     * contenu copié est celui que l'utilisateur voit — sa version locale non
     * synchronisée le cas échéant. Une copie dans le dossier d'origine reçoit
     * un suffixe « (2) », comme une création qui bute sur un nom pris.
     */
    suspend fun copy(itemPath: String, targetDir: String): NoteRefDto =
        callJson { it.copyJSON(itemPath, targetDir) }

    suspend fun delete(itemPath: String) {
        call { it.delete(itemPath) }
        refreshPending()
    }

    /** Transforme un titre saisi en nom de fichier valide. */
    suspend fun suggestName(title: String): String = call { it.suggestName(title) }

    /** Titre à afficher : celui écrit dans le contenu, sinon le nom du fichier. */
    suspend fun titleOf(name: String, content: String): String =
        call { it.titleOf(name, content) }

    // --- Synchronisation ---------------------------------------------------

    /**
     * Exécute une passe de synchronisation.
     *
     * **Une panne réseau n'est pas une exception** : elle arrive dans le champ
     * `error` du résultat, à côté de ce qui a tout de même été propagé. Seule
     * l'absence d'espace de travail fait lever.
     */
    suspend fun sync(): SyncResultDto {
        return operationMutex.withLock {
            _syncInProgress.value = true
            try {
                refreshOidcToken(allowStaleOnFailure = true)
                val result: SyncResultDto = callJson { it.syncJSON() }
                _lastSync.value = result
                _pendingCount.value = result.remaining
                result
            } finally {
                _syncInProgress.value = false
            }
        }
    }

    /**
     * Renouvelle l'access token si AppAuth le juge nécessaire, puis le pousse
     * dans le client Go. Hors connexion, le dernier token reste en place afin
     * que le cœur puisse constater la panne réseau et servir son cache.
     */
    private suspend fun refreshOidcToken(
        allowStaleOnFailure: Boolean,
        force: Boolean = false,
    ): String? {
        if (state().authMode != AuthMode.OIDC) return null
        val serialized = lireEtatOidc(allowStaleOnFailure) ?: return null

        // Chemin rapide : jeton encore valide, aucun verrou, aucune écriture.
        if (!force) oidcManager.accessTokenIfFresh(serialized)?.let { return pousserAuCoeur(it) }

        return oidcRefreshMutex.withLock {
            // Un autre appel a pu renouveler pendant l'attente du verrou. Un
            // état disparu veut dire déconnexion : renouveler l'ancien le
            // réécrirait dans le TokenStore qu'on vient de vider.
            val courant = lireEtatOidc(allowStaleOnFailure) ?: return@withLock null
            if (!force) {
                oidcManager.accessTokenIfFresh(courant)?.let { return@withLock pousserAuCoeur(it) }
            }
            try {
                val fresh = oidcManager.freshToken(courant, forcer = force)
                if (fresh.serializedState != courant) tokenStore.saveOidcState(fresh.serializedState)
                pousserAuCoeur(fresh.accessToken)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                journal("renouvellement du jeton échoué (${descriptionRenouvellement(t)}, force=$force, tolérant=$allowStaleOnFailure)") // i18n-ok : trace de diagnostic
                if (!allowStaleOnFailure) throw exceptionRenouvellement(t)
                oidcManager.lastAccessToken(courant)?.let { pousserAuCoeur(it) }
            }
        }
    }

    /** Vrai si le renouvellement a échoué sur une panne réseau ou serveur passagère. */
    private fun echecPassager(e: OCnotesException): Boolean {
        val cause = e.cause
        return cause is AuthorizationException && renouvellementPassager(cause.type, cause.code, cause.error)
    }

    /**
     * Lit l'état OIDC. Keystore indisponible : un geste tolérant (synchro,
     * listing) continue avec le jeton déjà poussé au cœur, comme hors
     * connexion ; un appel qui exige un jeton frais reçoit l'erreur.
     */
    private suspend fun lireEtatOidc(tolerant: Boolean): String? = try {
        tokenStore.oidcState()
    } catch (e: OCnotesException) {
        if (!tolerant || !e.secretIndisponible) throw e
        journal("état OIDC illisible pour l'instant (Keystore indisponible)") // i18n-ok : trace de diagnostic
        null
    }

    /**
     * Un refus de l'IdP (refresh token expiré ou révoqué) devient une erreur
     * `AUTH` : il faut se reconnecter. Classé `LOCAL` par [OCnotesException.from],
     * il faisait conclure « hors ligne » au démarrage. Une panne réseau garde
     * son classement d'avant.
     */
    private fun exceptionRenouvellement(t: Throwable): OCnotesException = when {
        t is AuthorizationException && renouvellementRefuse(t.type, t.error) ->
            OCnotesException(ErrorCategory.AUTH, CODE_AUTH, t.error.orEmpty(), t)
        // Keystore muet à l'écriture du nouvel état : même règle qu'à la lecture.
        t is ProviderException -> erreurSecretIndisponible(t)
        else -> OCnotesException.from(t)
    }

    /**
     * Ni message ni URL : le type d'exception et, pour AppAuth, le couple
     * type/code numérique, qui suffisent à distinguer un refus du serveur
     * d'une panne réseau.
     */
    private fun descriptionRenouvellement(t: Throwable): String =
        if (t is AuthorizationException) "AppAuth type=${t.type} code=${t.code}" // i18n-ok : trace de diagnostic
        else t.javaClass.simpleName

    /** Trace de diagnostic sur la perte de session : jamais de secret ni de message d'exception. */
    private fun journal(evenement: String) {
        Log.i(TAG, "[session ${accountId.take(8)}] $evenement") // i18n-ok : trace de diagnostic
    }

    /** Ne traverse la frontière Go que si le cœur n'a pas déjà cet access token. */
    private suspend fun pousserAuCoeur(token: String): String {
        if (sessionOpen && token != oidcTokenPousseAuCoeur) {
            call { it.updateOIDCAccessToken(token) }
            oidcTokenPousseAuCoeur = token
        }
        return token
    }

    /** Conflits ouverts, conservés par le cœur Go au-delà d'une passe Sync. */
    suspend fun conflicts(): List<ConflictDto> =
        callJson { it.conflictsJSON() }

    /** Applique une décision explicite, protégée côté Go par l'ETag mémorisé. */
    suspend fun resolveConflict(id: String, resolution: String): ResolveConflictResultDto {
        return operationMutex.withLock {
            val request = encoder(ResolveConflictRequestDto(id, resolution))
            authenticatedCallJson { it.resolveConflictJSON(request) }
        }
    }

    suspend fun refreshPending() {
        _pendingCount.value = call { it.pendingCount().toInt() }
    }

    // --- Mise en forme -----------------------------------------------------

    /**
     * Liste des actions de la barre d'outils, dans l'ordre voulu par Go.
     *
     * L'interface ne code aucune action en dur : ajouter une action côté Go
     * suffit à la faire apparaître.
     */
    suspend fun formatActions(): List<FormatAction> {
        val ids: List<String> = callJson { it.formatActionsJSON() }
        return ids.map(::FormatAction)
    }

    /**
     * Analyse une note Markdown pour la saisie. À fermer quand une autre la
     * remplace ([AnalyseNote.fermer]).
     *
     * Non annulable : une analyse abandonnée en route resterait en mémoire
     * côté Go sans que personne ne puisse la fermer.
     */
    suspend fun analyserNote(name: String, content: String): AnalyseNote = withContext(NonCancellable) {
        call {
            val analyse = it.analyzeNote(name, content)
            AnalyseNote(analyse, analyse.visualMap() ?: ByteArray(0))
        }
    }

    /**
     * Calcule une action de mise en forme sur la sélection `[start, end)`, en
     * unités de code UTF-16. Une sélection inversée (glissée de droite à
     * gauche) est remise à l'endroit par le cœur Go.
     */
    suspend fun formater(analyse: AnalyseNote, start: Int, end: Int, action: FormatAction): FormatEditDto =
        callJson { analyse.formater(start, end, action) }

    // --- Aperçu -------------------------------------------------------------

    /**
     * Blocs d'affichage d'une note, pour l'aperçu en lecture seule.
     *
     * Appel **pur** : ni réseau, ni cache, ni session. L'aperçu marche donc
     * hors connexion, et sur un brouillon que l'utilisateur vient de taper
     * sans l'avoir enregistré — on passe le texte affiché, pas le chemin.
     *
     * Le [name] compte autant que le contenu : c'est lui qui décide si le
     * texte est interprété comme du Markdown ou rendu tel quel.
     */
    suspend fun renderNote(name: String, content: String): List<NoteBlockDto> =
        callJson { it.renderNoteJSON(name, content) }

    /**
     * Les seuls titres d'une note, pour son plan ouvert depuis la saisie : la
     * même analyse que [renderNote], sans les autres blocs. Décoder ceux-ci
     * pour les jeter coûtait plus d'une demi-seconde sur 296 ko.
     */
    suspend fun outlineNote(name: String, content: String): List<NoteBlockDto> =
        callJson { it.outlineNoteJSON(name, content) }

    /**
     * Blocs d'affichage d'un document Office, lu et analysé côté Go.
     *
     * Le fichier ne traverse jamais la frontière comme une chaîne : un .docx
     * ou un .odt est une archive binaire. Comme [readNote], cet appel relit le
     * serveur quand il est disponible et retombe sur le cache hors connexion.
     */
    suspend fun renderFile(filePath: String): List<NoteBlockDto> =
        authenticatedCallJson { it.renderFileJSON(filePath) }

    /**
     * Recopie une note ou un document vers `destination`, pour le joindre à
     * un partage.
     *
     * Le contenu ne traverse pas la frontière : Go lit et écrit lui-même, et
     * les octets sont exactement ceux du cache. Même repli hors connexion que
     * [readNote] — `CONTENT_NOT_CACHED` pour un fichier jamais téléchargé.
     */
    suspend fun exportFile(filePath: String, destination: File) {
        authenticatedCall { it.exportFile(filePath, destination.absolutePath) }
    }

    /**
     * Écrit toutes les notes locales dans une archive zip à `destination`.
     *
     * Mode local seulement : sinon `EXPORT_REQUIRES_LOCAL`, rien n'est écrit.
     * Le contenu ne traverse pas la frontière — Go écrit le fichier, l'appelant
     * le copie ailleurs (voir [ExportLocal]). Pas d'`authenticatedCall` : il
     * n'y a pas de serveur à joindre.
     */
    suspend fun exportZip(destination: File): ExportResultatDto =
        callJson { it.exportZip(destination.absolutePath) }

    /**
     * Vrai pour un fichier affiché tel quel, sans interprétation.
     *
     * La question se pose avant qu'il y ait des blocs à regarder — un fichier
     * vide n'en produit aucun — d'où cet appel séparé. La liste des extensions
     * reste en Go : la redériver ici la ferait diverger au premier format
     * ajouté. Appel synchrone et sans effet, il ne touche ni disque ni réseau.
     */
    fun isPlainText(name: String): Boolean = Mobile.isPlainText(name)

    /** Vrai pour un document Office lisible, mais jamais modifiable. */
    fun isDocument(name: String): Boolean = Mobile.isDocument(name)

    /**
     * Vrai pour tout fichier lisible mais jamais modifiable : un document, ou
     * un fichier texte de configuration ou de données. Il s'ouvre par
     * [renderFile], jamais par [readNote].
     */
    fun isReadOnly(name: String): Boolean = Mobile.isReadOnly(name)

    /**
     * Allège une note avant de l'ouvrir dans un champ de saisie.
     *
     * Une image insérée depuis l'interface web d'OpenCloud est un
     * `data:image/jpeg;base64,…` de plusieurs dizaines de milliers de
     * caractères **sans une espace**. Confié tel quel à un `TextField`, ce
     * pavé fait tuer l'application par le système : le moteur de retour à la
     * ligne d'Android cherche des points de coupure là où il n'y en a aucun,
     * en mémoire native, hors du tas Java — d'où une mort de processus sans la
     * moindre exception à lire.
     *
     * Le résultat doit toujours repartir par [restoreImages] avant écriture.
     */
    suspend fun prepareEdit(name: String, content: String): PreparedEditDto =
        callJson { it.prepareEditJSON(name, content) }

    /**
     * Ouvre une note en saisie en gardant ses images **côté Go**.
     *
     * Remplace le couple [prepareEdit] / [restoreImages] pour l'éditeur : une
     * photo de quelques Mo n'a plus à traverser la frontière à chaque
     * enregistrement. Le titre vient avec, sans second passage du texte.
     */
    suspend fun openEdit(name: String, content: String): OpenedEditDto =
        callJson { it.openEditJSON(name, content) }

    /**
     * Écrit une note ouverte par [openEdit], images restituées par Go.
     *
     * Une session inconnue est refusée sans rien écrire : c'est ce qui empêche
     * le texte à jetons d'atteindre la vraie note.
     */
    suspend fun writeEditedNote(session: String, notePath: String, text: String) {
        call { it.writeEditedNote(session, notePath, text) }
        refreshPending()
    }

    /**
     * Encodage dans lequel la note sera écrite — « UTF-8 », « windows-1252 »,
     * « UTF-16LE » ou « UTF-16BE ». Sans réseau ; à demander après [readNote],
     * qui le retient.
     */
    suspend fun noteEncoding(notePath: String): String = call { it.noteEncoding(notePath) }

    /**
     * Premier caractère de [text] que l'encodage de la note ne sait pas écrire,
     * ou `null` s'il n'y en a aucun. Sans réseau, sans rien écrire.
     */
    suspend fun unrepresentable(notePath: String, text: String): String? =
        call { it.unrepresentable(notePath, text) }.ifEmpty { null }

    /**
     * Encodage dans lequel une note refusée par [readNote] (`NOT_UTF8`) peut
     * s'ouvrir quand même si l'utilisateur le demande, ou `null` s'il n'y en a
     * aucun. Sans réseau : la note doit être en cache, ce qu'a fait son aperçu.
     */
    suspend fun forcibleEncoding(notePath: String): String? =
        call { it.forcibleEncoding(notePath) }.ifEmpty { null }

    /** Retient cet encodage pour le contenu actuel : [readNote] l'ouvre ensuite. */
    suspend fun forceEncoding(notePath: String) {
        call { it.forceEncoding(notePath) }
    }

    /**
     * Vrai quand l'encodage de la note vient d'un choix retenu par le cache que
     * la détection seule ne ferait pas — la condition pour proposer
     * [resetEncoding]. Sans réseau.
     */
    suspend fun encodingOverridden(notePath: String): Boolean =
        call { it.encodingOverridden(notePath) }

    /** Oublie l'encodage retenu : [readNote] s'en remet de nouveau à la détection. */
    suspend fun resetEncoding(notePath: String) {
        call { it.resetEncoding(notePath) }
    }

    /** Libère les images d'une session, **après** sa dernière écriture. */
    suspend fun closeEdit(session: String) {
        if (session.isNotEmpty()) call { it.closeEdit(session) }
    }

    /**
     * Remet les données en ligne à la place de leurs jetons.
     *
     * **À appeler avant chaque écriture.** Un jeton effacé par l'utilisateur ne
     * revient pas : supprimer le repère d'une image, c'est supprimer l'image,
     * et c'est le seul geste dont il dispose pour ça depuis un téléphone.
     */
    suspend fun restoreImages(text: String, images: List<String>): String {
        if (images.isEmpty()) return text
        val encodees = encoder(images)
        return call { it.restoreImages(text, encodees) }
    }

    private companion object {
        const val TAG = "OCnotesSession"
        /** Codes du cœur Go, repris pour les erreurs nées côté Android. */
        const val CODE_AUTH = "AUTH"
        const val CODE_STOCKAGE = "STORAGE_IO"
    }
}

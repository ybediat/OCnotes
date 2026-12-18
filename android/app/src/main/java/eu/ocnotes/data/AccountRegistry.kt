package eu.ocnotes.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Profil de stockage local, identifié par un UUID sans rapport avec le serveur. */
@Serializable
data class AccountProfile(
    val id: String,
    val kind: String,
    val serverUrl: String = "",
    val username: String = "",
    val authMode: String = "",
    val identityKey: String = "",
    /**
     * Nom lisible du compte. `username` ne convient pas à l'affichage : en
     * OIDC, c'est le subject, un identifiant opaque. Vide tant qu'aucune
     * connexion ne l'a fourni.
     */
    val displayName: String = "",
)

/** Longueur maximale du nom d'un profil local. */
const val MAX_NOM_LOCAL = 40

/**
 * Nom donné à un profil local créé sans nom : [base] (« Notes locales ») s'il
 * est libre, sinon « base 2 », « base 3 »… le plus petit numéro libre.
 *
 * [nomsPris] : les noms affichés des autres profils locaux (un nom vide compte
 * comme [base], c'est ce que le tiroir affiche). La comparaison est
 * normalisée — casse, espaces en trop, espace insécable, forme Unicode —
 * pour que « notes  locales » saisi à la main occupe bien « Notes locales ».
 */
fun nomLocalParDefaut(base: String, nomsPris: Collection<String>): String {
    val pris = nomsPris.map { normaliserNomCompte(it.ifBlank { base }) }.toSet()
    if (normaliserNomCompte(base) !in pris) return base
    var numero = 2
    // i18n-ok : le libellé traduit [base] suivi d'un numéro, pas une phrase.
    while (normaliserNomCompte("$base $numero") in pris) numero++ // i18n-ok
    return "$base $numero" // i18n-ok
}

/** Clé de comparaison d'un nom de compte : NFC, espaces unifiés, minuscules. */
internal fun normaliserNomCompte(nom: String): String =
    java.text.Normalizer.normalize(nom, java.text.Normalizer.Form.NFC)
        .replace('\u00A0', ' ')
        .replace('\u202F', ' ')
        .trim()
        .replace(Regex("\\s+"), " ")
        .lowercase()

/** Un profil ne doit réveiller WorkManager que s'il désigne un serveur utilisable. */
internal val AccountProfile.syncEnabled: Boolean
    get() = kind == "server" && serverUrl.isNotBlank()

/**
 * Profil qu'aucune connexion n'a rempli : tout juste ajouté, ou vidé par une
 * déconnexion. Seul un tel profil peut être retiré sans que l'utilisateur l'ait
 * demandé — un profil local porte la seule copie de ses notes.
 */
internal val AccountProfile.vierge: Boolean
    get() = kind == "server" && serverUrl.isBlank() && identityKey.isBlank()

/**
 * Ce que la suppression d'un profil détruirait, selon son cœur Go : toutes ses
 * notes s'il est [local], sinon ses [enAttente] opérations jamais envoyées.
 */
data class EnjeuSuppression(
    val local: Boolean,
    val enAttente: Int,
)

data class AccountRegistryState(
    val active: AccountProfile,
    val accounts: List<AccountProfile>,
)

/**
 * Registre des profils de l'appareil.
 *
 * Chaque compte garde sa configuration et son cache derrière une frontière
 * par UUID. Le registre retient tous les profils et lequel est actif.
 */
class AccountRegistry(private val filesDir: File) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Volatile
    var active: AccountProfile
        private set

    @Volatile
    var accounts: List<AccountProfile>
        private set

    private lateinit var mutableState: MutableStateFlow<AccountRegistryState>
    val state: StateFlow<AccountRegistryState> get() = mutableState.asStateFlow()

    /**
     * Vrai si ce processus a créé le registre : première installation, ou
     * passage depuis le schéma sans profils. C'est le seul lancement où les
     * restes de l'ancien schéma — travaux WorkManager sans UUID — sont à
     * nettoyer.
     */
    var vientDeMigrer: Boolean = false
        private set

    init {
        filesDir.mkdirs()
        val registry = loadRegistry() ?: migrateOrCreate()
        active = registry.active
        accounts = registry.accounts
        accounts.forEach { profileDir(it.id).mkdirs() }
        // Profils nommés avant que le nom ne soit aussi gardé dans leur
        // dossier : on l'y recopie une fois, pour qu'une reconstruction du
        // registre le retrouve.
        accounts.filter { it.kind == KIND_LOCAL && it.displayName.isNotBlank() }
            .filterNot { File(profileDir(it.id), NAME_FILE).isFile }
            .forEach { runCatching { retenirNomLocal(it) } }
        mutableState = MutableStateFlow(AccountRegistryState(active, accounts))
    }

    fun profileDir(id: String = active.id): File {
        require(isProfileId(id)) { "Identifiant de profil invalide" } // i18n-ok
        val accounts = File(filesDir, ACCOUNTS_DIR)
        val result = File(accounts, id)
        require(result.canonicalFile.parentFile == accounts.canonicalFile) { "Dossier de profil invalide" } // i18n-ok
        return result
    }

    suspend fun recordAuthenticated(
        accountId: String,
        serverUrl: String,
        username: String,
        authMode: String,
        identityKey: String,
        displayName: String? = null,
    ) =
        withContext(Dispatchers.IO) {
            updateAccount(accountId) {
                it.copy(
                    kind = KIND_SERVER,
                    serverUrl = serverUrl,
                    username = username,
                    authMode = authMode,
                    identityKey = identityKey,
                    displayName = displayName ?: it.displayName,
                )
            }
        }

    /**
     * Autre profil déjà connecté à la même identité, ou `null`.
     *
     * Une clé vide ne désigne personne : un profil vierge, local ou déconnecté
     * n'a pas d'identité à comparer. La clé est opaque, on ne fait que
     * l'égaler.
     */
    fun profilDeMemeIdentite(identityKey: String, sauf: String): AccountProfile? =
        if (identityKey.isBlank()) null
        else accounts.firstOrNull { it.id != sauf && it.identityKey == identityKey }

    suspend fun recordLocal(accountId: String) = withContext(Dispatchers.IO) {
        updateAccount(accountId) {
            it.copy(
                kind = KIND_LOCAL,
                serverUrl = "",
                username = "",
                authMode = "",
                identityKey = "",
                // Appelé à chaque démarrage local : le nom choisi par
                // l'utilisateur ne doit pas s'y perdre. Un profil qui
                // devient local (débranchement) repart sans nom.
                displayName = if (it.kind == KIND_LOCAL) it.displayName else "",
            )
        }
    }

    /**
     * Nomme un profil local. Libellé Android pur, jamais transmis au cœur Go ;
     * vide, le tiroir retombe sur « Notes locales ». Sans effet sur un profil
     * serveur, dont le nom vient de la session.
     */
    suspend fun renommerLocal(accountId: String, nom: String) = withContext(Dispatchers.IO) {
        updateAccount(accountId) {
            if (it.kind == KIND_LOCAL) it.copy(displayName = nom.trim().take(MAX_NOM_LOCAL)) else it
        }
    }

    suspend fun recordDisconnected(accountId: String) = withContext(Dispatchers.IO) {
        updateAccount(accountId) {
            it.copy(
                kind = KIND_SERVER,
                serverUrl = "",
                username = "",
                authMode = "",
                identityKey = "",
                displayName = "",
            )
        }
    }

    /** Crée un profil vierge et le rend actif sans toucher aux profils existants. */
    suspend fun createAndActivate(): AccountProfile = withContext(Dispatchers.IO) {
        createAndActivateLocked()
    }

    /** Rend actif un profil existant. Ses fichiers et son secret restent intacts. */
    suspend fun activate(id: String): AccountProfile = withContext(Dispatchers.IO) {
        activateLocked(id)
    }

    /**
     * Retire un profil du registre et renvoie le profil qui doit rester actif.
     * Si c'était le dernier, un profil vierge est créé : l'application garde
     * toujours un emplacement valide vers lequel revenir.
     */
    suspend fun remove(id: String): AccountProfile = withContext(Dispatchers.IO) {
        removeLocked(id)
    }

    /**
     * Marque le dossier d'un profil comme « à supprimer », juste avant de le
     * retirer du registre.
     *
     * Sans ce marqueur, un profil retiré du registre dont le dossier n'avait
     * pas encore été effacé — appli tuée entre les deux, effacement en échec —
     * laissait ses notes sur l'appareil pour toujours, et une reconstruction du
     * registre le faisait revenir. Le marqueur dit qu'on peut finir le travail
     * au lancement suivant ([suppressionsInachevees]). Un dossier sans marqueur
     * absent du registre n'est jamais effacé : ce peut être une restauration
     * de sauvegarde pas encore inscrite.
     */
    suspend fun marquerSuppression(id: String) = withContext(Dispatchers.IO) {
        writeAtomically(File(profileDir(id), DELETION_MARKER), id)
    }

    /** Retire le marqueur posé par [marquerSuppression] : la suppression n'a pas eu lieu. */
    suspend fun annulerSuppression(id: String) = withContext(Dispatchers.IO) {
        File(profileDir(id), DELETION_MARKER).delete()
        Unit
    }

    /**
     * Profils dont la suppression a commencé sans finir : dossier marqué
     * ([marquerSuppression]) et absent du registre.
     */
    fun suppressionsInachevees(): List<String> =
        File(filesDir, ACCOUNTS_DIR).listFiles()
            ?.filter { dossier ->
                dossier.isDirectory && isProfileId(dossier.name) &&
                    File(dossier, DELETION_MARKER).isFile &&
                    accounts.none { it.id == dossier.name }
            }
            ?.map { it.name }
            .orEmpty()

    /**
     * Efface le dossier d'un profil retiré du registre et renvoie vrai si tout
     * est parti.
     *
     * Le marqueur part en dernier : un effacement interrompu ou en échec
     * laisse un dossier encore marqué, que le lancement suivant reprendra.
     * Refusé pour un profil encore inscrit au registre.
     */
    suspend fun effacerDossierSupprime(id: String): Boolean = withContext(Dispatchers.IO) {
        if (accounts.any { it.id == id }) return@withContext false
        val dossier = profileDir(id)
        if (!dossier.exists()) return@withContext true
        dossier.listFiles()
            ?.filter { it.name != DELETION_MARKER }
            ?.forEach { it.deleteRecursively() }
        val reste = dossier.listFiles()?.filter { it.name != DELETION_MARKER }.orEmpty()
        if (reste.isNotEmpty()) return@withContext false
        File(dossier, DELETION_MARKER).delete()
        dossier.delete() || !dossier.exists()
    }

    @Synchronized
    private fun updateAccount(id: String, transform: (AccountProfile) -> AccountProfile) {
        val current = accounts.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("Profil inconnu") // i18n-ok
        val updated = transform(current)
        check(updated.id == id) { "L'identifiant du profil ne peut pas changer" } // i18n-ok
        // Rien à écrire : la revalidation de chaque démarrage repasse ici.
        if (updated == current) return
        val updatedAccounts = accounts.map { if (it.id == id) updated else it }
        writeRegistry(active.id, updatedAccounts)
        accounts = updatedAccounts
        if (active.id == id) active = updated
        publishState()
        if (updated.kind != current.kind || updated.displayName != current.displayName) {
            // Le registre fait foi : un échec ici ne coûte que le nom, et
            // seulement si le registre est un jour reconstruit.
            runCatching { retenirNomLocal(updated) }
        }
    }

    /**
     * Garde le nom d'un profil local dans son propre dossier ([NAME_FILE]).
     *
     * `config.json` appartient au cœur Go et ne connaît pas ce nom, purement
     * Android : sans cette copie, une reconstruction du registre rebaptisait
     * le profil « Notes locales ». Un profil serveur ou sans nom n'en a pas,
     * son nom vient de la session.
     */
    private fun retenirNomLocal(profile: AccountProfile) {
        val fichier = File(profileDir(profile.id), NAME_FILE)
        if (profile.kind == KIND_LOCAL && profile.displayName.isNotBlank()) {
            writeAtomically(fichier, profile.displayName)
        } else {
            fichier.delete()
        }
    }

    /**
     * Nom retenu par [retenirNomLocal] pour le profil de ce dossier, vide si
     * aucun. Lu comme une saisie : forme Unicode NFC, espaces insécables
     * unifiés, bornes retirées, longueur limitée.
     */
    private fun nomLocalRetenu(dossier: File): String {
        val fichier = File(dossier, NAME_FILE)
        if (!fichier.isFile) return ""
        val brut = runCatching { fichier.readText(Charsets.UTF_8) }.getOrNull() ?: return ""
        return java.text.Normalizer.normalize(brut, java.text.Normalizer.Form.NFC)
            .replace('\u00A0', ' ')
            .replace('\u202F', ' ')
            .trim()
            .take(MAX_NOM_LOCAL)
    }

    @Synchronized
    private fun createAndActivateLocked(): AccountProfile {
        val profile = AccountProfile(id = UUID.randomUUID().toString(), kind = KIND_SERVER)
        val directory = profileDir(profile.id)
        check(directory.mkdirs()) { "Création du dossier de profil impossible" } // i18n-ok
        val updatedAccounts = accounts + profile
        try {
            writeRegistry(profile.id, updatedAccounts)
        } catch (error: Exception) {
            // Le dossier est encore vide : ne pas laisser un faux profil que
            // la reconstruction prendrait pour un compte réel.
            directory.delete()
            throw error
        }
        accounts = updatedAccounts
        active = profile
        publishState()
        return profile
    }

    @Synchronized
    private fun activateLocked(id: String): AccountProfile {
        require(isProfileId(id)) { "Identifiant de profil invalide" } // i18n-ok
        val profile = accounts.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("Profil inconnu") // i18n-ok
        if (profile.id == active.id) return profile
        check(profileDir(profile.id).isDirectory) { "Dossier de profil absent" } // i18n-ok
        writeRegistry(profile.id, accounts)
        active = profile
        publishState()
        return profile
    }

    @Synchronized
    private fun removeLocked(id: String): AccountProfile {
        require(isProfileId(id)) { "Identifiant de profil invalide" } // i18n-ok
        require(accounts.any { it.id == id }) { "Profil inconnu" } // i18n-ok

        val remaining = accounts.filterNot { it.id == id }.toMutableList()
        var replacementDirectory: File? = null
        if (remaining.isEmpty()) {
            val replacement = AccountProfile(UUID.randomUUID().toString(), KIND_SERVER)
            val directory = profileDir(replacement.id)
            check(directory.mkdirs()) { "Création du dossier de profil impossible" } // i18n-ok
            replacementDirectory = directory
            remaining += replacement
        }
        val nextActive = if (active.id == id) remaining.first() else active
        try {
            writeRegistry(nextActive.id, remaining)
        } catch (error: Exception) {
            replacementDirectory?.delete()
            throw error
        }
        accounts = remaining.toList()
        active = nextActive
        publishState()
        return nextActive
    }

    private fun publishState() {
        if (::mutableState.isInitialized) {
            mutableState.value = AccountRegistryState(active, accounts)
        }
    }

    /**
     * Le profil actif, ou `null` si le registre n'existe pas encore.
     *
     * Ce code tourne dans `Application.onCreate` : une exception y ferait une
     * boucle de plantage dont on ne sort qu'en effaçant les données de
     * l'application, file d'attente hors ligne comprise. Un registre présent
     * mais illisible est donc reconstruit, jamais fatal.
     */
    private fun loadRegistry(): LoadedRegistry? {
        val file = File(filesDir, REGISTRY_FILE)
        if (!file.isFile) return null
        return readRegistry(file) ?: rebuildRegistry(file)
    }

    private fun readRegistry(file: File): LoadedRegistry? = runCatching {
        val registry = json.decodeFromString<RegistryDocument>(file.readText(Charsets.UTF_8))
        val ids = registry.accounts.map { it.id }
        val valid = registry.version == VERSION &&
            registry.accounts.isNotEmpty() &&
            ids.distinct().size == ids.size &&
            ids.all(::isProfileId)
        if (!valid) return@runCatching null
        val active = registry.accounts.firstOrNull { it.id == registry.activeAccountId }
            ?: return@runCatching null
        LoadedRegistry(active, registry.accounts)
    }.getOrNull()

    /**
     * Reconstruit le registre depuis les dossiers de profil.
     *
     * Le dossier porte l'UUID, donc aussi le secret et les travaux qui en
     * dépendent : le reprendre tel quel garde la session. L'original est mis de
     * côté plutôt qu'écrasé — un registre d'une version future reste ainsi
     * récupérable après un retour en arrière.
     */
    private fun rebuildRegistry(file: File): LoadedRegistry {
        runCatching { file.copyTo(File(filesDir, "$REGISTRY_FILE$UNREADABLE_SUFFIX"), overwrite = true) }
        // Un dossier marqué « à supprimer » n'est plus un profil : le
        // reprendre ferait revenir un compte que l'utilisateur a supprimé.
        val directories = File(filesDir, ACCOUNTS_DIR).listFiles()
            ?.filter { it.isDirectory && isProfileId(it.name) && !File(it, DELETION_MARKER).exists() }
            ?.takeIf { it.isNotEmpty() }
            ?: return migrateOrCreate()
        val profiles = directories.map { dossier ->
            val profil = profileFromConfig(dossier.name, File(dossier, CONFIG_FILE))
            // Le nom d'un profil local n'est pas dans config.json : il vit à
            // côté, dans le dossier du profil (voir retenirNomLocal).
            if (profil.kind == KIND_LOCAL) profil.copy(displayName = nomLocalRetenu(dossier)) else profil
        }
        val activeDirectory = directories.maxByOrNull { File(it, CONFIG_FILE).lastModified() }
            ?: return migrateOrCreate()
        val active = profiles.first { it.id == activeDirectory.name }
        migrateLegacyFiles(active)
        // Un échec d'écriture n'empêche pas de démarrer : le profil est connu,
        // et la reconstruction se refera au lancement suivant.
        runCatching { writeRegistry(active.id, profiles) }
        return LoadedRegistry(active, profiles)
    }

    private fun migrateOrCreate(): LoadedRegistry {
        val profile = pendingMigration() ?: legacyProfile()
        migrateLegacyFiles(profile)
        writeRegistry(profile.id, listOf(profile))
        File(profileDir(profile.id), MIGRATION_MARKER).delete()
        vientDeMigrer = true
        return LoadedRegistry(profile, listOf(profile))
    }

    /**
     * Reprend une migration interrompue avant l'écriture du registre. Un
     * marqueur tronqué ne perd que ses métadonnées : l'UUID est le nom du
     * dossier, et la configuration dit le reste.
     */
    private fun pendingMigration(): AccountProfile? {
        val directory = File(filesDir, ACCOUNTS_DIR).listFiles()
            ?.firstOrNull { isProfileId(it.name) && File(it, MIGRATION_MARKER).isFile }
            ?: return null
        return runCatching {
            json.decodeFromString<AccountProfile>(File(directory, MIGRATION_MARKER).readText(Charsets.UTF_8))
        }.getOrNull()?.takeIf { it.id == directory.name }
            ?: profileFromConfig(
                directory.name,
                File(filesDir, CONFIG_FILE).takeIf { it.isFile } ?: File(directory, CONFIG_FILE),
            )
    }

    private fun legacyProfile(): AccountProfile {
        val profile = profileFromConfig(UUID.randomUUID().toString(), File(filesDir, CONFIG_FILE))
        val directory = profileDir(profile.id)
        check(directory.mkdirs() || directory.isDirectory) { "Création du dossier de profil impossible" } // i18n-ok
        writeAtomically(File(directory, MIGRATION_MARKER), json.encodeToString(profile))
        return profile
    }

    /** Profil décrit par un `config.json` du cœur Go ; illisible, il reste vierge. */
    private fun profileFromConfig(id: String, config: File): AccountProfile {
        val metadata = if (config.isFile) runCatching {
            json.parseToJsonElement(config.readText(Charsets.UTF_8)).jsonObject
        }.getOrNull() else null
        fun field(name: String): String = metadata?.get(name)?.jsonPrimitive?.contentOrNull.orEmpty()
        return AccountProfile(
            id = id,
            kind = if (field("mode") == KIND_LOCAL) KIND_LOCAL else KIND_SERVER,
            serverUrl = field("serverUrl"),
            username = field("username"),
            authMode = field("authMode"),
            identityKey = field("identityKey"),
        )
    }

    private fun isProfileId(id: String): Boolean =
        runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)

    private fun migrateLegacyFiles(profile: AccountProfile) {
        val destination = profileDir(profile.id)
        moveIfPresent(File(filesDir, CONFIG_FILE), File(destination, CONFIG_FILE))
        moveIfPresent(File(filesDir, CACHE_DIR), File(destination, CACHE_DIR))
    }

    private fun moveIfPresent(source: File, destination: File) {
        if (!source.exists() || destination.exists()) return
        destination.parentFile?.mkdirs()
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(source.toPath(), destination.toPath())
        }
    }

    private fun writeRegistry(activeAccountId: String, accounts: List<AccountProfile>) {
        val registry = RegistryDocument(
            version = VERSION,
            activeAccountId = activeAccountId,
            accounts = accounts,
        )
        writeAtomically(File(filesDir, REGISTRY_FILE), json.encodeToString(registry))
    }

    private fun writeAtomically(target: File, content: String) {
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(temporary).use { stream ->
            stream.write(content.toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        try {
            Files.move(
                temporary.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Exception) {
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Format de `accounts.json`, partagé avec la sauvegarde Android ([SauvegardeProfils]). */
    @Serializable
    internal data class RegistryDocument(
        val version: Int,
        val activeAccountId: String,
        val accounts: List<AccountProfile>,
    )

    private data class LoadedRegistry(
        val active: AccountProfile,
        val accounts: List<AccountProfile>,
    )

    internal companion object {
        const val VERSION = 1
        const val REGISTRY_FILE = "accounts.json"
        const val UNREADABLE_SUFFIX = ".illisible"
        const val ACCOUNTS_DIR = "accounts"
        const val MIGRATION_MARKER = "migration.pending"
        const val DELETION_MARKER = "suppression.demandee"
        const val CONFIG_FILE = "config.json"
        const val NAME_FILE = "nom.txt"
        const val CACHE_DIR = "cache"
        const val KIND_LOCAL = "local"
        const val KIND_SERVER = "server"
    }
}

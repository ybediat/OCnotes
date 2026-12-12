package eu.ocnotes.data

import mobile.Mobile

/**
 * Catégorie d'erreur remontée par la façade Go.
 *
 * `gomobile` ne transmet qu'un message : l'erreur typée ne franchit pas la
 * frontière. Le client Go préfixe donc ses messages par une étiquette entre
 * crochets (`opencloud: [AUTH] …`), et la façade expose des prédicats pour la
 * lire. **On ne cherche jamais de texte français dans le message.**
 */
enum class ErrorCategory {
    /** Token invalide ou expiré : redemander la saisie, ne pas réessayer. */
    AUTH,

    /** Le compte est authentifié mais ne possède pas le droit demandé. */
    FORBIDDEN,

    /** Le serveur a une version plus récente. */
    CONFLICT,

    /** Note ou dossier absent. */
    NOT_FOUND,

    /** Le serveur n'a pas pu être joint : la requête n'a jamais abouti. */
    OFFLINE,

    /** Autre erreur serveur. */
    HTTP,

    /** Erreur du cœur : validation de nom, cache, état local. */
    LOCAL,
}

/**
 * La connexion d'un nouveau profil a révélé une identité déjà enregistrée dans
 * un autre profil. Sans message : l'interface n'a besoin que des deux
 * identifiants, tous deux des UUID locaux.
 */
class CompteDejaPresentException(
    val existantId: String,
    val nouveauId: String,
) : Exception()

/**
 * La conversion d'un profil local a révélé une identité déjà portée par un
 * autre profil. Le branchement est défait et rien n'est supprimé : les notes
 * locales n'ont pas d'autre copie.
 */
class ConversionVersCompteExistantException : Exception()

/**
 * Erreur normalisée de la couche Go, telle que l'interface la manipule.
 *
 * [rawMessage] garde le message d'origine, utile en journalisation et comme
 * repli d'affichage ; [category] pilote la réaction de l'interface ; [code]
 * porte l'étiquette exacte, plus fine que la catégorie, qui sert à choisir la
 * formulation.
 */
class OCnotesException(
    val category: ErrorCategory,
    val code: String,
    val rawMessage: String,
    cause: Throwable? = null,
) : Exception(rawMessage, cause) {

    val isAuth: Boolean get() = category == ErrorCategory.AUTH

    /** Vrai quand réessayer plus tard a une chance d'aboutir. */
    val isRetryable: Boolean
        get() = category == ErrorCategory.HTTP || category == ErrorCategory.OFFLINE

    companion object {
        /**
         * Classe une exception venue du binding gomobile.
         *
         * Une exception déjà normalisée est renvoyée telle quelle, pour que
         * l'appel puisse être encapsulé sans perdre la catégorie.
         */
        fun from(t: Throwable): OCnotesException {
            if (t is OCnotesException) return t
            val message = t.message.orEmpty()
            val code = Mobile.errorCode(message)
            return OCnotesException(categorieDuCode(code), code, message, t)
        }
    }
}

/**
 * Code d'une lecture de secret impossible parce que le Keystore Android est
 * momentanément indisponible (ProviderException). Le secret est toujours là :
 * ce n'est ni une session perdue ni un secret absent, il suffit de réessayer.
 */
const val CODE_SECRET_INDISPONIBLE = "KEYSTORE_UNAVAILABLE"

/** Vrai si l'erreur vient d'un Keystore momentanément indisponible. */
val OCnotesException.secretIndisponible: Boolean
    get() = code == CODE_SECRET_INDISPONIBLE

/** Erreur levée par le TokenStore quand le Keystore ne répond pas. */
fun erreurSecretIndisponible(cause: Throwable): OCnotesException =
    OCnotesException(ErrorCategory.LOCAL, CODE_SECRET_INDISPONIBLE, cause.javaClass.simpleName, cause)

/**
 * Traduit un code d'étiquette en catégorie.
 *
 * Sert au champ `errorCode` de `SyncJSON`, où l'incident arrive dans une
 * réponse réussie plutôt que dans une exception. Tout ce qui n'est pas un code
 * de transport est local : la façade renvoie aussi les étiquettes du cœur
 * (`NAME_TOO_LONG`, `STORAGE_IO`…), qui n'ont pas de catégorie propre.
 */
fun categorieDuCode(code: String): ErrorCategory = when (code) {
    "AUTH" -> ErrorCategory.AUTH
    "FORBIDDEN", "PERMISSION_DENIED" -> ErrorCategory.FORBIDDEN
    "CONFLICT" -> ErrorCategory.CONFLICT
    "NOTFOUND" -> ErrorCategory.NOT_FOUND
    "OFFLINE" -> ErrorCategory.OFFLINE
    // Verrou (423) et espace plein (507) : des refus du serveur qui passeront
    // plus tard, donc des erreurs HTTP réessayables. Seule leur formulation
    // diffère (voir ErreurTexte).
    "HTTP", "LOCKED", "QUOTA_EXCEEDED" -> ErrorCategory.HTTP
    else -> ErrorCategory.LOCAL
}

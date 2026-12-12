package eu.ocnotes.data.auth

import net.openid.appauth.AuthorizationException

/**
 * Erreurs OAuth qu'un serveur peut renvoyer sur un incident passager : le
 * refresh token n'y est pour rien, il ne faut pas en conclure à une session
 * perdue.
 */
private val ERREURS_PASSAGERES = setOf("server_error", "temporarily_unavailable")

/**
 * Vrai si l'échec d'un renouvellement est un refus de l'IdP : réponse OAuth
 * du point d'accès des jetons (`invalid_grant` pour un refresh token expiré ou
 * révoqué, `invalid_client`…), hors incident passager. Une panne réseau est
 * une erreur générale d'AppAuth (`TYPE_GENERAL_ERROR`), jamais un refus.
 *
 * [type] et [erreur] sont les champs `type` et `error` de
 * [AuthorizationException] : pris à part pour se tester sans Android.
 */
internal fun renouvellementRefuse(type: Int, erreur: String?): Boolean {
    if (type != AuthorizationException.TYPE_OAUTH_TOKEN_ERROR) return false
    // Code normalisé : la casse et les blancs ne changent pas le verdict.
    val code = erreur.orEmpty().trim().lowercase()
    return code !in ERREURS_PASSAGERES
}

/** Codes AppAuth des erreurs générales réseau (`NETWORK_ERROR`) et serveur (`SERVER_ERROR`). */
private const val CODE_ERREUR_RESEAU = 3
private const val CODE_ERREUR_SERVEUR = 4

/**
 * Vrai si l'échec d'un renouvellement tient à une panne passagère (réseau
 * coupé, serveur en erreur) : réessayer plus tard peut aboutir. Faux pour un
 * refus de l'IdP, mais aussi pour l'absence de refresh token ou un état
 * AppAuth inutilisable, qu'aucune attente ne répare.
 *
 * [type], [code] et [erreur] sont les champs de [AuthorizationException].
 */
internal fun renouvellementPassager(type: Int, code: Int, erreur: String?): Boolean = when (type) {
    AuthorizationException.TYPE_GENERAL_ERROR -> code == CODE_ERREUR_RESEAU || code == CODE_ERREUR_SERVEUR
    AuthorizationException.TYPE_OAUTH_TOKEN_ERROR -> erreur.orEmpty().trim().lowercase() in ERREURS_PASSAGERES
    else -> false
}

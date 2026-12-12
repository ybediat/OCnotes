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

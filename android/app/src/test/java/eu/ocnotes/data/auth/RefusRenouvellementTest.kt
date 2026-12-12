package eu.ocnotes.data.auth

import net.openid.appauth.AuthorizationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Refus de l'IdP contre panne passagère, au renouvellement du jeton OIDC. */
class RefusRenouvellementTest {

    private val erreurJeton = AuthorizationException.TYPE_OAUTH_TOKEN_ERROR

    @Test
    fun `refresh token expire ou revoque est un refus`() {
        assertTrue(renouvellementRefuse(erreurJeton, "invalid_grant"))
        assertTrue(renouvellementRefuse(erreurJeton, "invalid_client"))
        // Réponse OAuth sans code lisible : le serveur a tout de même refusé.
        assertTrue(renouvellementRefuse(erreurJeton, null))
    }

    @Test
    fun `le code est compare apres normalisation`() {
        assertTrue(renouvellementRefuse(erreurJeton, " INVALID_GRANT "))
        assertFalse(renouvellementRefuse(erreurJeton, " Temporarily_Unavailable "))
    }

    @Test
    fun `un incident passager du serveur n est pas un refus`() {
        assertFalse(renouvellementRefuse(erreurJeton, "server_error"))
        assertFalse(renouvellementRefuse(erreurJeton, "temporarily_unavailable"))
    }

    @Test
    fun `une panne reseau n est jamais un refus`() {
        assertFalse(renouvellementRefuse(AuthorizationException.TYPE_GENERAL_ERROR, null))
        assertFalse(renouvellementRefuse(AuthorizationException.TYPE_GENERAL_ERROR, "invalid_grant"))
    }

    @Test
    fun `panne reseau ou serveur est passagere`() {
        val generale = AuthorizationException.TYPE_GENERAL_ERROR
        assertTrue(renouvellementPassager(generale, 3, null))
        assertTrue(renouvellementPassager(generale, 4, null))
        assertTrue(renouvellementPassager(erreurJeton, 2000, " Server_Error "))
    }

    @Test
    fun `refus, absence de refresh token ou etat inutilisable ne sont pas passagers`() {
        assertFalse(renouvellementPassager(erreurJeton, 2002, "invalid_grant"))
        // Pas de refresh token : AppAuth lève CLIENT_ERROR des erreurs d'autorisation.
        assertFalse(renouvellementPassager(AuthorizationException.TYPE_OAUTH_AUTHORIZATION_ERROR, 1007, null))
        // Réponse illisible (JSON_DESERIALIZATION_ERROR).
        assertFalse(renouvellementPassager(AuthorizationException.TYPE_GENERAL_ERROR, 5, null))
    }
}

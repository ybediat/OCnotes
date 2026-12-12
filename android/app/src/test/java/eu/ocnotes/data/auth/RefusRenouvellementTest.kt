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
}

package eu.ocnotes.ui.login

import eu.ocnotes.data.AppStateDto
import eu.ocnotes.data.AuthMode
import eu.ocnotes.data.ErrorCategory
import eu.ocnotes.data.OCnotesException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Écran de connexion : pas de subject OIDC affiché, saisie imposée hors reconnexion. */
class PreRemplissageConnexionTest {

    private val subject = "6f1c2a9e-4b7d-4c1e-9a3f-2d8e5b0c7a11"
    private val serveur = "https://cloud.exemple.fr"

    @Test
    fun `le subject OIDC n est jamais pre-rempli`() {
        val etat = AppStateDto(serverUrl = serveur, username = subject, authMode = AuthMode.OIDC)
        assertEquals("", nomPreRempli(etat))
        // Mode comparé après normalisation.
        assertEquals("", nomPreRempli(etat.copy(authMode = " OIDC ")))
    }

    @Test
    fun `le login App Token reste pre-rempli`() {
        val etat = AppStateDto(serverUrl = serveur, username = " ybediat ", authMode = AuthMode.APP_TOKEN)
        assertEquals("ybediat", nomPreRempli(etat))
        assertEquals("", nomPreRempli(null))
    }

    @Test
    fun `la reconnexion d un profil OIDC garde la session du navigateur`() {
        val etat = AppStateDto(serverUrl = serveur, username = subject, authMode = AuthMode.OIDC)
        assertFalse(saisieIdentifiantsImposee(etat))
    }

    @Test
    fun `un profil neuf, deconnecte ou App Token impose la saisie`() {
        // Profil neuf ou déconnecté : aucun serveur enregistré.
        assertTrue(saisieIdentifiantsImposee(AppStateDto()))
        assertTrue(saisieIdentifiantsImposee(AppStateDto(authMode = AuthMode.OIDC)))
        // Profil App Token qui passe à OIDC : un autre compte peut être visé.
        assertTrue(saisieIdentifiantsImposee(AppStateDto(serverUrl = serveur, authMode = AuthMode.APP_TOKEN)))
        // État illisible : on ne présume rien.
        assertTrue(saisieIdentifiantsImposee(null))
    }

    @Test
    fun `seul le refus pour compte different impose la saisie a la relance`() {
        assertTrue(estRefusAutreCompte(OCnotesException(ErrorCategory.LOCAL, "ACCOUNT_MISMATCH", "")))
        // Code comparé après normalisation.
        assertTrue(estRefusAutreCompte(OCnotesException(ErrorCategory.LOCAL, " account_mismatch ", "")))
        assertFalse(estRefusAutreCompte(OCnotesException(ErrorCategory.AUTH, "AUTH", "")))
    }
}

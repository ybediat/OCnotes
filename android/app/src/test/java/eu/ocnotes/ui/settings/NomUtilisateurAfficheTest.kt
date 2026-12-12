package eu.ocnotes.ui.settings

import eu.ocnotes.data.AppStateDto
import eu.ocnotes.data.AuthMode
import org.junit.Assert.assertEquals
import org.junit.Test

/** Nom de l'utilisateur dans les réglages : jamais le subject OIDC. */
class NomUtilisateurAfficheTest {

    // Un subject OIDC typique : un UUID sans rapport avec le nom de la personne.
    private val subject = "6f1c2a9e-4b7d-4c1e-9a3f-2d8e5b0c7a11"

    @Test
    fun `le nom lu par le coeur passe en premier`() {
        val etat = AppStateDto(username = subject, displayName = "Yannis", authMode = AuthMode.OIDC)
        assertEquals("Yannis", nomUtilisateurAffiche(etat, nomRegistre = "Ancien nom"))
    }

    @Test
    fun `sans nom du coeur on prend celui du registre`() {
        val etat = AppStateDto(username = subject, authMode = AuthMode.OIDC)
        assertEquals("Yannis", nomUtilisateurAffiche(etat, nomRegistre = "Yannis"))
    }

    @Test
    fun `en OIDC sans aucun nom on ne montre pas le subject`() {
        val etat = AppStateDto(username = subject, authMode = AuthMode.OIDC)
        assertEquals("", nomUtilisateurAffiche(etat, nomRegistre = ""))
        // Le mode est comparé après normalisation.
        val etatMajuscules = AppStateDto(username = subject, authMode = " OIDC ")
        assertEquals("", nomUtilisateurAffiche(etatMajuscules, nomRegistre = ""))
    }

    @Test
    fun `avec un App Token l identifiant de connexion reste un repli`() {
        val etat = AppStateDto(username = "ybediat", authMode = AuthMode.APP_TOKEN)
        assertEquals("ybediat", nomUtilisateurAffiche(etat, nomRegistre = ""))
    }

    @Test
    fun `les noms sont normalises`() {
        // Espace insécable, blancs en trop et « é » décomposé (e + accent).
        val etat = AppStateDto(displayName = "  René  Dupont ", authMode = AuthMode.OIDC)
        assertEquals("René Dupont", nomUtilisateurAffiche(etat, nomRegistre = ""))
        // Un nom fait seulement de blancs compte comme absent.
        val blanc = AppStateDto(displayName = "  ", username = subject, authMode = AuthMode.OIDC)
        assertEquals("Ancien", nomUtilisateurAffiche(blanc, nomRegistre = " Ancien "))
    }
}

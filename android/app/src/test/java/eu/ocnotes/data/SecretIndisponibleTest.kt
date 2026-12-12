package eu.ocnotes.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.ProviderException

/** Keystore momentanément indisponible : ni secret absent, ni session perdue. */
class SecretIndisponibleTest {

    @Test
    fun `un Keystore muet donne une erreur locale reconnaissable`() {
        val cause = ProviderException("Keystore")
        val erreur = erreurSecretIndisponible(cause)
        assertTrue(erreur.secretIndisponible)
        // LOCAL et non AUTH : personne ne doit en conclure à une session perdue.
        assertEquals(ErrorCategory.LOCAL, erreur.category)
        assertFalse(erreur.isAuth)
        assertSame(cause, erreur.cause)
    }

    @Test
    fun `le code n est jamais classe comme un refus du serveur`() {
        assertEquals(ErrorCategory.LOCAL, categorieDuCode(CODE_SECRET_INDISPONIBLE))
    }

    @Test
    fun `les autres erreurs ne sont pas confondues avec lui`() {
        assertFalse(OCnotesException(ErrorCategory.LOCAL, "STORAGE_IO", "").secretIndisponible)
        assertFalse(OCnotesException(ErrorCategory.AUTH, "AUTH", "").secretIndisponible)
    }
}

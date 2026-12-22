package eu.ocnotes.ui.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class AdresseLienTest {
    @Test
    fun leSchemaPasseEnMinusculesEtLeResteGardeSaCasse() {
        assertEquals("https://Exemple.org/Page?Q=A", adresseAOuvrir("Https://Exemple.org/Page?Q=A"))
        assertEquals("http://exemple.org", adresseAOuvrir("HTTP://exemple.org"))
        assertEquals("mailto:Moi@exemple.org", adresseAOuvrir("Mailto:Moi@exemple.org"))
    }

    @Test
    fun lesEspacesDesBordsPartent() {
        assertEquals("https://exemple.org", adresseAOuvrir("\u00A0 https://exemple.org\u200B\n"))
    }

    @Test
    fun uneAdresseSansSchemaResteTelleQuelle() {
        assertEquals("Exemple.org", adresseAOuvrir("Exemple.org"))
        assertEquals("", adresseAOuvrir(""))
    }
}

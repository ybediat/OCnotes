package eu.ocnotes.ui.browser

import eu.ocnotes.data.FolderEntryDto
import eu.ocnotes.data.RechercheTexteDto
import eu.ocnotes.data.ResultatTexteDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pendant la frappe, la réponse à la requête précédente reste affichée : elle
 * ne doit pas prêter son extrait aux lignes trouvées par leur nom.
 */
class RechercheTextePerimeeTest {

    private val projet = FolderEntryDto(path = "Projet.md", name = "Projet.md", display = "Projet")
    private val reponse = RechercheTexteDto(
        query = "proj",
        results = listOf(
            ResultatTexteDto(path = "Projet.md", name = "Projet.md", display = "Projet", count = 1),
            ResultatTexteDto(path = "Autre.md", name = "Autre.md", display = "Autre", count = 1),
        ),
    )

    @Test
    fun `reponse a jour, extraits et section dans le texte`() {
        val etat = BrowserUiState(entrees = listOf(projet), recherche = "proj", rechercheTexte = reponse)
        assertTrue(etat.rechercheTexteAJour)
        assertEquals(setOf("Projet.md"), etat.repartition.extraits.keys)
        assertEquals(listOf("Autre.md"), etat.repartition.dansLeTexte.map { it.path })
    }

    @Test
    fun `reponse a une requete precedente, pas d extrait mais section gardee`() {
        val etat = BrowserUiState(entrees = listOf(projet), recherche = "projet", rechercheTexte = reponse)
        assertFalse(etat.rechercheTexteAJour)
        assertTrue(etat.repartition.extraits.isEmpty())
        assertEquals(listOf("Autre.md"), etat.repartition.dansLeTexte.map { it.path })
    }

    @Test
    fun `sans reponse rien n est perime`() {
        assertTrue(BrowserUiState(recherche = "projet").rechercheTexteAJour)
    }
}

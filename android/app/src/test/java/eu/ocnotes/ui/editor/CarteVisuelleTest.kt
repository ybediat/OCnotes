package eu.ocnotes.ui.editor

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Ce que l'édition visuelle montre de chaque ligne, et son suivi de la frappe.
 * Le format est celui que `TestCarteBinaire` fixe côté Go.
 */
class CarteVisuelleTest {

    /** Éléments (genre, info, début, fin, début et fin du contenu), marques (genre, début, fin, élément). */
    private fun carte(elements: List<List<Int>>, marques: List<List<Int>>, version: Int = 1): CarteVisuelle {
        val entiers = listOf(version, elements.size, marques.size) + elements.flatten() + marques.flatten()
        val octets = ByteBuffer.allocate(4 * entiers.size).order(ByteOrder.LITTLE_ENDIAN)
        entiers.forEach(octets::putInt)
        return CarteVisuelle.lire(octets.array())
    }

    private fun CarteVisuelle.ligne(texte: String, debut: Int = 0, curseur: Int = -1): List<String> =
        habits(texte, debut, finLigne(texte, debut), curseur, curseur).map { "${it.genre} ${it.debut}-${it.fin}" }

    private val texteGras = "un **mot** ici"

    /** Paragraphe [0, 14), gras [3, 10). */
    private fun gras() = carte(
        elements = listOf(listOf(1, 0, 0, 14, 0, 14), listOf(12, 0, 3, 10, 5, 8)),
        marques = listOf(listOf(1, 3, 5, 1), listOf(1, 8, 10, 1)),
    )

    private val texteTitre = "## Titre\nsuite"

    private fun titre() = carte(
        elements = listOf(listOf(2, 2, 0, 8, 3, 8), listOf(1, 0, 9, 14, 9, 14)),
        marques = listOf(listOf(6, 0, 3, 0)),
    )

    @Test
    fun lesBalisesDuGrasSeCachent() {
        assertEquals(listOf("GRAS 5-8", "CACHEE 3-5", "CACHEE 8-10"), gras().ligne(texteGras))
    }

    @Test
    fun lesBalisesReapparaissentSousLeCurseurBordsCompris() {
        for (curseur in 3..10) {
            assertEquals(listOf("GRAS 5-8", "BALISE 3-5", "BALISE 8-10"), gras().ligne(texteGras, curseur = curseur))
        }
        assertEquals("CACHEE 3-5", gras().ligne(texteGras, curseur = 2)[1])
        assertEquals("CACHEE 3-5", gras().ligne(texteGras, curseur = 11)[1])
    }

    @Test
    fun uneLigneTropLongueGardeSesBalisesEnCouleur() {
        val habits = gras().habits(texteGras, 0, texteGras.length, -1, -1, simple = true)
        assertEquals(listOf(GenreHabit.BALISE, GenreHabit.BALISE), habits.map { it.genre })
    }

    @Test
    fun leTitreGrossitAvecSesDiesesEtLesMontreSurSaLigne() {
        assertEquals(listOf("TITRE 0-8", "CACHEE 0-3"), titre().ligne(texteTitre))
        assertEquals(listOf("TITRE 0-8", "BALISE 0-3"), titre().ligne(texteTitre, curseur = 8))
        assertEquals(listOf("TITRE 0-8", "CACHEE 0-3"), titre().ligne(texteTitre, curseur = 9))
        assertEquals(emptyList<String>(), titre().ligne(texteTitre, debut = 9))
    }

    @Test
    fun leSoulignementDUnTitreDisparaitAvecSaLigne() {
        val texte = "Titre\n==="
        val carte = carte(listOf(listOf(2, 1, 0, 9, 0, 5)), listOf(listOf(7, 6, 9, 0)))
        assertEquals(listOf("LIGNE_CACHEE 6-9"), carte.ligne(texte, debut = 6))
        // Le curseur sur le titre suffit : les deux lignes ne font qu'un.
        assertEquals(listOf("TITRE 6-9", "BALISE 6-9"), carte.ligne(texte, debut = 6, curseur = 2))
        assertEquals(listOf(0..9), carte.plagesDuCurseur(texte, 2))
    }

    @Test
    fun unTitreSansTexteResteVisible() {
        val carte = carte(listOf(listOf(2, 2, 0, 2, 2, 2)), listOf(listOf(6, 0, 2, 0)))
        assertEquals(listOf("TITRE 0-2", "BALISE 0-2"), carte.ligne("##"))
    }

    @Test
    fun unEchappementNePerdQueSaBarreEtUneEntiteDevientSonCaractere() {
        val carte = carte(emptyList(), listOf(listOf(10, 1, 3, -1), listOf(11, 4, 9, -1)))
        assertEquals(listOf("CACHEE 1-2", "ENTITE 4-9"), carte.ligne("a\\*b&amp;"))
        assertEquals(listOf("BALISE 1-3", "ENTITE 4-9"), carte.ligne("a\\*b&amp;", curseur = 3))
    }

    /** « - [l](u) » : une puce et un lien. */
    private fun puceEtLien() = carte(
        listOf(listOf(3, 0, 0, 8, 2, 8), listOf(16, 0, 2, 8, 3, 4)),
        listOf(listOf(4, 0, 2, 0), listOf(1, 2, 3, 1), listOf(1, 4, 8, 1)),
    )

    private val margePuce = "MARGE 0-8"

    @Test
    fun laPuceEtLeLienSeLisentSansLeursBalises() {
        assertEquals(
            listOf("LIEN 3-4", "PUCE 0-2", "CACHEE 2-3", "CACHEE 4-8", margePuce),
            puceEtLien().ligne("- [l](u)"),
        )
        // Sous le curseur, chacun montre ses balises sans toucher à l'autre.
        assertEquals(
            listOf("LIEN 3-4", "PUCE 0-2", "BALISE 2-3", "BALISE 4-8", margePuce),
            puceEtLien().ligne("- [l](u)", curseur = 6),
        )
        assertEquals("BALISE 0-2", puceEtLien().ligne("- [l](u)", curseur = 0)[1])
    }

    private fun tache() = carte(
        listOf(listOf(5, 0, 0, 7, 2, 7)),
        listOf(listOf(4, 0, 2, 0), listOf(5, 2, 5, 0)),
    )

    @Test
    fun uneTacheMontreSaCaseEtBarreCeQuiEstFait() {
        assertEquals(listOf("CACHEE 0-2", "CASE 2-6", "MARGE 0-7"), tache().ligne("- [ ] a"))
        assertEquals(
            listOf("CACHEE 0-2", "CASE 2-6", "TACHE_FAITE 6-7", "MARGE 0-7"),
            tache().ligne("- [X] a"),
        )
        // Le curseur au bout de la tâche n'est pas sur sa case.
        assertEquals("CASE 2-6", tache().ligne("- [ ] a", curseur = 7)[1])
        assertEquals("BALISE 0-2", tache().ligne("- [ ] a", curseur = 4)[0])
        assertEquals("BALISE 2-5", tache().ligne("- [ ] a", curseur = 4)[1])
    }

    @Test
    fun uneCitationCacheSonChevronEtGardeSaBarre() {
        val carte = carte(listOf(listOf(6, 0, 0, 3, 2, 3)), listOf(listOf(3, 0, 2, 0)))
        assertEquals(listOf("CACHEE 0-2", "MARGE 0-3"), carte.ligne("> a"))
        assertEquals(listOf("BALISE 0-2"), carte.ligne("> a", curseur = 1))
    }

    @Test
    fun unBlocDeCodePerdSesCloturesSaufSousLeCurseur() {
        val texte = "```\na\n\n```"
        val carte = carte(
            listOf(listOf(7, 0, 0, 10, 4, 7)),
            listOf(listOf(8, 0, 3, 0), listOf(8, 7, 10, 0)),
        )
        assertEquals(listOf("LIGNE_CACHEE 0-3"), carte.ligne(texte))
        assertEquals(listOf("CHASSE_FIXE 4-5", "FOND_CODE 4-5"), carte.ligne(texte, debut = 4))
        // Une ligne vide garde son fond, porté par son saut de ligne.
        assertEquals(listOf("FOND_CODE 6-7"), carte.ligne(texte, debut = 6))
        assertEquals("BALISE 0-3", carte.ligne(texte, curseur = 4).last())
        // Seules les clôtures et la ligne du curseur changent.
        assertEquals(listOf(0..3, 7..10, 4..5), carte.plagesDuCurseur(texte, 4))
    }

    @Test
    fun unFiletRemplaceSesTirets() {
        val carte = carte(listOf(listOf(10, 0, 0, 3, 0, 3)), listOf(listOf(9, 0, 3, 0)))
        assertEquals(listOf("FILET 0-3"), carte.ligne("---"))
        assertEquals(listOf("BALISE 0-3"), carte.ligne("---", curseur = 1))
    }

    @Test
    fun laMargeTientDansUnEntier() {
        for (marge in listOf(Marge(0, 0, 1), Marge(3, 2, 2), Marge(15, 15, 0))) {
            assertEquals(marge, Marge.de(marge.info))
        }
    }

    @Test
    fun ceQuOnTapeAuBordInterieurDuGrasEstEnGras() {
        val carte = gras().apply { decaler(8, 0, 1) }
        assertEquals(listOf("GRAS 5-9", "CACHEE 3-5", "CACHEE 9-11"), carte.ligne("un **mots** ici"))
    }

    @Test
    fun ceQuOnTapeAuBordExterieurDuGrasNeLEstPas() {
        val apres = gras().apply { decaler(10, 0, 1) }
        assertEquals(listOf("GRAS 5-8", "CACHEE 3-5", "CACHEE 8-10"), apres.ligne("un **mot**s ici"))
        val avant = gras().apply { decaler(3, 0, 1) }
        assertEquals(listOf("GRAS 6-9", "CACHEE 4-6", "CACHEE 9-11"), avant.ligne("un x**mot** ici"))
    }

    @Test
    fun leClavierQuiRecritLeMotEntierGardeLeGras() {
        // La composition remplace « mot » par « mots » d'un seul coup.
        val carte = gras().apply { decaler(5, 3, 4) }
        assertEquals(listOf("GRAS 5-9", "CACHEE 3-5", "CACHEE 9-11"), carte.ligne("un **mots** ici"))
    }

    @Test
    fun entreeMetFinAuTitre() {
        val texte = "## Ti\ntre\nsuite"
        val carte = titre().apply { decaler(5, 0, 1, saut = 5) }
        assertEquals(listOf("TITRE 0-5", "CACHEE 0-3"), carte.ligne(texte))
        assertEquals(emptyList<String>(), carte.ligne(texte, debut = 6))
    }

    @Test
    fun uneCarteIllisibleNeMontreRien() {
        assertEquals(emptyList<String>(), CarteVisuelle.lire(ByteArray(0)).ligne(texteGras))
        assertEquals(
            emptyList<String>(),
            carte(listOf(listOf(12, 0, 3, 10, 5, 8)), emptyList(), version = 2).ligne(texteGras),
        )
    }
}

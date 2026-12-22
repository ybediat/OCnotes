package eu.ocnotes.ui.editor

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Lecture de la carte des balises et suivi de la frappe. Le format est celui
 * que `TestCarteBinaire` fixe côté Go.
 */
class BalisesTest {

    /** Une carte d'un élément et des marques données : (genre, début, fin). */
    private fun carte(vararg marques: Triple<Int, Int, Int>, version: Int = 1): ByteArray {
        val entiers = mutableListOf(version, 1, marques.size, 12, 0, 0, 5, 2, 3)
        for ((genre, debut, fin) in marques) entiers += listOf(genre, debut, fin, 0)
        val octets = ByteBuffer.allocate(4 * entiers.size).order(ByteOrder.LITTLE_ENDIAN)
        entiers.forEach(octets::putInt)
        return octets.array()
    }

    private fun Balises.plages(debut: Int = 0, fin: Int = Int.MAX_VALUE): List<Pair<Int, Int>> =
        buildList { entre(debut, fin) { d, f -> add(d to f) } }

    /** Marqueurs de « un **mot** ici » : [3, 5) et [8, 10). */
    private fun gras() = Balises.lire(carte(Triple(1, 3, 5), Triple(1, 8, 10)))

    @Test
    fun lesRetraitsNeSontPasDesBalisesVisibles() {
        val balises = Balises.lire(carte(Triple(2, 0, 2), Triple(4, 2, 4), Triple(1, 6, 8)))
        assertEquals(listOf(2 to 4, 6 to 8), balises.plages())
    }

    @Test
    fun deuxBalisesColleesNEnFontQuUne() {
        val balises = Balises.lire(carte(Triple(4, 0, 2), Triple(5, 2, 5), Triple(1, 6, 8)))
        assertEquals(listOf(0 to 5, 6 to 8), balises.plages())
    }

    @Test
    fun uneCarteIllisibleNeColoreRien() {
        assertEquals(0, Balises.lire(ByteArray(0)).nombre)
        assertEquals(0, Balises.lire(carte(Triple(1, 0, 2), version = 2)).nombre)
        assertEquals(0, Balises.lire(carte(Triple(1, 0, 2)).copyOf(40)).nombre)
    }

    @Test
    fun seulesLesBalisesDeLaFenetreSontRendues() {
        assertEquals(listOf(8 to 10), gras().plages(5, 20))
        assertEquals(listOf(3 to 5), gras().plages(0, 8))
        assertEquals(emptyList<Pair<Int, Int>>(), gras().plages(5, 8))
    }

    @Test
    fun uneFrappeDecaleCeQuiLaSuit() {
        val balises = gras().apply { decaler(6, 0, 2) }
        assertEquals(listOf(3 to 5, 10 to 12), balises.plages())
        balises.decaler(0, 1, 0)
        assertEquals(listOf(2 to 4, 9 to 11), balises.plages())
    }

    @Test
    fun uneFrappeAuBordNEntrePasDansLaBalise() {
        assertEquals(listOf(4 to 6, 9 to 11), gras().apply { decaler(3, 0, 1) }.plages())
        assertEquals(listOf(3 to 5, 9 to 11), gras().apply { decaler(5, 0, 1) }.plages())
    }

    @Test
    fun uneBaliseEffaceeDisparait() {
        // Tout le mot et ses marqueurs, puis la moitié d'un marqueur.
        assertEquals(emptyList<Pair<Int, Int>>(), gras().apply { decaler(3, 7, 0) }.plages())
        assertEquals(listOf(3 to 4, 7 to 9), gras().apply { decaler(4, 1, 0) }.plages())
        // Un remplacement qui mord sur la fin du premier et le début du second.
        assertEquals(listOf(3 to 4, 7 to 8), gras().apply { decaler(4, 5, 3) }.plages())
    }

    @Test
    fun laCopieNeSuitPasLOriginal() {
        val origine = gras()
        origine.copie().decaler(0, 0, 10)
        assertEquals(listOf(3 to 5, 8 to 10), origine.plages())
    }
}

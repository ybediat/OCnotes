package eu.ocnotes.ui.editor

import org.junit.Assert.assertEquals
import org.junit.Test

class ChargementParMorceauxTest {
    private fun decouper(texte: String, taille: Int): List<String> {
        val morceaux = ArrayList<String>()
        var debut = 0
        while (debut < texte.length) {
            val fin = ChargementParMorceaux.finDeMorceau(texte, debut, taille)
            morceaux += texte.substring(debut, fin)
            debut = fin
        }
        return morceaux
    }

    @Test
    fun onCoupeJusteAvantUnSautDeLigne() {
        assertEquals(listOf("aa", "\nbb", "\ncc"), decouper("aa\nbb\ncc", 3))
    }

    @Test
    fun unParagraphePlusLongQueLeMorceauResteEntier() {
        assertEquals(listOf("aaaaaa", "\nb"), decouper("aaaaaa\nb", 3))
        assertEquals(listOf("aaaaaa"), decouper("aaaaaa", 3))
    }

    @Test
    fun rienNeSePerdNiNeSeRepete() {
        val texte = "\n\n\na\r\nbb\n\n🙂🙂🙂\nfin\n"
        for (taille in 1..texte.length + 1) assertEquals(texte, decouper(texte, taille).joinToString(""))
    }

    @Test
    fun laTailleSuitLaVitesseDuTelephone() {
        assertEquals(16_000, ChargementParMorceaux.tailleSuivante(8_000, 12.0))
        assertEquals(4_000, ChargementParMorceaux.tailleSuivante(8_000, 48.0))
        assertEquals(2_000, ChargementParMorceaux.tailleSuivante(8_000, 5_000.0))
        assertEquals(60_000, ChargementParMorceaux.tailleSuivante(8_000, 0.0))
    }
}

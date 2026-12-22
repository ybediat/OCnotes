package markdown

import (
	"strconv"

	"github.com/yuin/goldmark/util"
)

// lireSequence lit, en b[i], un échappement (« \* ») ou une entité (« &nbsp; »,
// « &#160; », « &#xA0; »), et rend sa fin et ce qu'il affiche. ok est faux si
// b[i] n'en commence pas : le caractère s'affiche alors tel quel.
//
// Une seule règle pour l'aperçu et pour la carte des balises : le mode visuel
// doit remplacer exactement ce que l'aperçu remplace. Lire les deux familles
// dans la même passe compte aussi : « \&nbsp; » est une esperluette échappée,
// pas une espace insécable.
func lireSequence(b []byte, i int) (fin int, affiche string, ok bool) {
	switch b[i] {
	case '\\':
		if i+1 < len(b) && util.IsPunct(b[i+1]) {
			return i + 2, string(b[i+1]), true
		}
	case '&':
		return lireEntite(b, i)
	}
	return i, "", false
}

func lireEntite(b []byte, i int) (fin int, affiche string, ok bool) {
	j := i + 1
	if j < len(b) && b[j] == '#' {
		j++
		base, maxChiffres, chiffre := 10, 7, util.IsNumeric
		if j < len(b) && (b[j] == 'x' || b[j] == 'X') {
			j++
			base, maxChiffres, chiffre = 16, 6, util.IsHexDecimal
		}
		d := j
		for j < len(b) && j-d <= maxChiffres && chiffre(b[j]) {
			j++
		}
		if j == d || j-d > maxChiffres || j >= len(b) || b[j] != ';' {
			return i, "", false
		}
		v, err := strconv.ParseUint(string(b[d:j]), base, 32)
		if err != nil {
			return i, "", false
		}
		return j + 1, string(util.ToValidRune(rune(v))), true
	}
	d := j
	for j < len(b) && util.IsAlphaNumeric(b[j]) {
		j++
	}
	if j == d || j >= len(b) || b[j] != ';' {
		return i, "", false
	}
	entite, connue := util.LookUpHTML5EntityByName(string(b[d:j]))
	if !connue {
		return i, "", false
	}
	return j + 1, string(entite.Characters), true
}

// decoderTexte remplace échappements et entités par ce qu'ils affichent.
func decoderTexte(b []byte) string {
	var out []byte
	copie := 0
	for i := 0; i < len(b); {
		fin, affiche, ok := lireSequence(b, i)
		if !ok {
			i++
			continue
		}
		out = append(append(out, b[copie:i]...), affiche...)
		i, copie = fin, fin
	}
	if copie == 0 {
		return string(b)
	}
	return string(append(out, b[copie:]...))
}

package search

import (
	"math/rand"
	"strings"
	"testing"
	"unicode"
	"unicode/utf8"
)

// findReference est l'algorithme d'avant Prepare, gardé tel quel : table
// d'origine complète, plages d'adresses en octets d'origine. Prepare doit
// rendre exactement la même chose.
func findReference(text, query string, max int) (int, Match) {
	if max <= 0 {
		max = largeurParDefaut
	}
	query = strings.TrimSpace(query)
	if utf8.RuneCountInString(query) < MinQueryLength {
		return 0, Match{}
	}
	cible := Fold(query)
	if cible == "" {
		return 0, Match{}
	}
	plie, origine := replier(text, true)
	texte := string(plie)
	cachees := adressesDeLiens(text)
	premier, count := -1, 0
	for depuis := 0; ; {
		i := strings.Index(texte[depuis:], cible)
		if i < 0 {
			break
		}
		pos := depuis + i
		depuis = pos + len(cible)
		if dansUneAdresse(cachees, int(origine[pos])) {
			continue
		}
		if premier < 0 {
			premier = pos
		}
		count++
	}
	if count == 0 {
		return 0, Match{}
	}
	debut := int(origine[premier])
	fin := int(origine[premier+len(cible)-1])
	_, taille := utf8.DecodeRuneInString(text[fin:])
	fin += taille
	for fin < len(text) {
		r, taille := utf8.DecodeRuneInString(text[fin:])
		if !unicode.Is(unicode.Mn, r) {
			break
		}
		fin += taille
	}
	return count, extrait(text, debut, fin, max)
}

// Textes tirés au hasard dans des morceaux piégeux : accents précomposés et
// décomposés, ligatures, insécables, liens, code, lignes vides.
func TestPrepareCommeLaReference(t *testing.T) {
	morceaux := []string{
		"été", "été", "cœur", "Æsir", "straße", "Øre", " ", " ", "\t",
		"[lien](https://ete.example/coeur)", "[ete]: https://ete.example", "`[a](ete)`",
		"```\n[x](ete)\n```", "\n", "\n\n", "- [ ] ", "## ", "**", "*ete*", "_coeur_",
		"ÉTÉ", "Coeur", "texte ordinaire ", "😀", "ete", "e", "te", " ",
	}
	requetes := []string{"ete", "été", "coeur", "cœur", "te", "e te", "lien", "example", "aesir", "ss", "oe"}
	alea := rand.New(rand.NewSource(1))
	for n := 0; n < 3000; n++ {
		var b strings.Builder
		for i := alea.Intn(40); i >= 0; i-- {
			b.WriteString(morceaux[alea.Intn(len(morceaux))])
		}
		texte := b.String()
		p := Preparer(texte)
		for _, q := range requetes {
			for _, largeur := range []int{0, 10} {
				nr, mr := findReference(texte, q, largeur)
				np, mp := p.Find(q, largeur)
				if nr != np || mr != mp {
					t.Fatalf("texte %q, requête %q, largeur %d :\nréférence %d %+v\nPrepare   %d %+v", texte, q, largeur, nr, mr, np, mp)
				}
			}
		}
	}
}

// Un texte préparé sert à plusieurs requêtes de suite sans changer.
func TestPrepareReutilisable(t *testing.T) {
	p := Preparer("Le cœur de l'été\nun autre été")
	if n, _ := p.Find("ete", 0); n != 2 {
		t.Errorf("ete : %d", n)
	}
	if n, m := p.Find("coeur", 0); n != 1 || m.Excerpt != "Le cœur de l'été" {
		t.Errorf("coeur : %d %+v", n, m)
	}
	if n, _ := p.Find("ete", 0); n != 2 {
		t.Errorf("ete à nouveau : %d", n)
	}
}

// Une requête sur deux lignes ne trouve rien, sans paniquer : un terme ne
// franchit jamais une fin de ligne.
func TestPrepareRequeteSurDeuxLignes(t *testing.T) {
	defer func() {
		if r := recover(); r != nil {
			t.Fatalf("panique : %v", r)
		}
	}()
	if n, _ := Preparer("xxab\ncdyy").Find("ab\ncd", 0); n != 0 {
		t.Errorf("Prepare : %d", n)
	}
	if n, _ := Find("xxab\ncdyy", "ab\ncd", 0); n != 0 {
		t.Errorf("Find : %d", n)
	}
}

package markdown

import (
	"strings"
	"testing"
)

func TestLienA(t *testing.T) {
	const note = "é [un](https://a.fr/x \"t\") et <https://b.fr>, www.c.fr, moi@d.fr\n\n" +
		"[deux][ref] ![image](https://e.fr/i.png) [trois](file:///sd/x) [quatre](note.md)\n\n[ref]: https://f.fr"
	cas := []struct{ repere, adresse string }{
		{"un]", "https://a.fr/x"},
		{"a.fr/x", "https://a.fr/x"},
		{"b.fr", "https://b.fr"},
		{"c.fr", "http://www.c.fr"},
		{"d.fr", ""}, // sans « mailto: », l'aperçu ne l'ouvre pas non plus
		{"deux", "https://f.fr"},
		{"image", ""},
		{"trois", ""},
		{"quatre", ""},
		{" et ", "https://a.fr/x"}, // juste après la parenthèse : bord compris
		{"et ", ""},
	}
	a := AnalyserNote(note)
	for _, c := range cas {
		// Tout est dans le plan de base : une rune, une unité UTF-16.
		pos := len([]rune(note[:strings.Index(note, c.repere)]))
		if got := a.LienA(pos); got != c.adresse {
			t.Errorf("LienA(%q) = %q, attendu %q", c.repere, got, c.adresse)
		}
	}
}

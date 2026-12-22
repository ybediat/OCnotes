package markdown

import (
	"bufio"
	"math/rand"
	"os"
	"slices"
	"strings"
	"testing"
)

// casPartage est un cas de testdata/cas-mise-en-forme.txt.
type casPartage struct {
	ligne        int
	action       Action
	avant, apres string
	actifs       []Action
}

// lireCasPartages lit le fichier de cas. Les champs
// sont rognés (espaces normales seulement) et « \n » devient un saut de ligne.
func lireCasPartages(t *testing.T) []casPartage {
	t.Helper()
	f, err := os.Open("testdata/cas-mise-en-forme.txt")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	var cas []casPartage
	sc := bufio.NewScanner(f)
	for n := 1; sc.Scan(); n++ {
		ligne := sc.Text()
		if strings.TrimSpace(ligne) == "" || strings.HasPrefix(ligne, "#") {
			continue
		}
		champs := strings.Split(ligne, "¦")
		if len(champs) != 4 {
			t.Fatalf("ligne %d : 4 champs attendus, %d trouvés", n, len(champs))
		}
		champ := func(i int) string {
			return strings.ReplaceAll(strings.Trim(champs[i], " "), `\n`, "\n")
		}
		c := casPartage{ligne: n, action: Action(strings.ToLower(champ(0))), avant: champ(1), apres: champ(2)}
		if boutons := champ(3); boutons != "-" {
			for _, b := range strings.Split(strings.ToLower(boutons), ",") {
				c.actifs = append(c.actifs, Action(strings.TrimSpace(b)))
			}
		}
		cas = append(cas, c)
	}
	return cas
}

func TestCasPartages(t *testing.T) {
	for _, c := range lireCasPartages(t) {
		got, err := Apply(parseDoc(t, c.avant), c.action)
		if err != nil {
			t.Fatalf("ligne %d : %v", c.ligne, err)
		}
		if rendu := renderDoc(got); rendu != c.apres {
			t.Errorf("ligne %d, %s\nentrée   %q\nobtenu   %q\nattendu  %q", c.ligne, c.action, c.avant, rendu, c.apres)
		}
		if actifs := activesDe(t, c.avant); !memesActions(actifs, c.actifs) {
			t.Errorf("ligne %d, %q : boutons surlignés %v, attendus %v", c.ligne, c.avant, actifs, c.actifs)
		}
	}
}

func activesDe(t *testing.T, avecMarques string) []Action {
	t.Helper()
	d := parseDoc(t, avecMarques)
	return AnalyserNote(d.Text).Actives(d.Start, d.End)
}

func memesActions(a, b []Action) bool {
	a, b = slices.Clone(a), slices.Clone(b)
	slices.Sort(a)
	slices.Sort(b)
	return slices.Equal(a, b)
}

// Un bouton surligné est un bouton qui retire.
func TestActives(t *testing.T) {
	for avant, attendues := range map[string][]Action{
		"Un **gr‸as** ici":       {ActionBold},
		"Bonjour **‹monde›**":    {ActionBold},
		"Bonjour ‹**monde**›":    {ActionBold},
		"Un **gras**‸ ici":       nil,
		"**a** et‸ **b**":        nil,
		"un *mo‸t*":              {ActionItalic},
		"2 * 3‸ * 4":             nil,
		"‹**printemps** ›ici":    {ActionBold},
		"a‹ *mot*› b":            {ActionItalic},
		"‹~~mot~~\t›":            {ActionStrikethrough},
		"‹`x` ›":                 nil,
		"**un ‹mot ›deux**":      {ActionBold},
		"a‹ ›b":                  nil,
		"‹**mot**\r\n›suite":     {ActionBold},
		"‹\u00a0**mot**\u202f›!": {ActionBold},
		"## Ti‸tre":              {ActionH2},
		"3. lait‸":               {ActionNumbered},
		"- ‹a\n\n- b›":           {ActionBullet},
		"- ‹a\nb›":               nil,
		"- ‹a\n›b":               {ActionBullet},
		"‹1. a\n3. b›":           nil,
		"‹4) a\n\n6) b›":         {ActionNumbered},
		"‹1. a\n2) b›":           nil,
		"‸":                      nil,
	} {
		if got := activesDe(t, avant); !memesActions(got, attendues) {
			t.Errorf("%q : %v, attendu %v", avant, got, attendues)
		}
	}
}

// Sur des notes tirées au hasard, aucune action ne sort du texte, et un
// préfixe de ligne posé par un bouton est reconnu par ce même bouton.
func TestMiseEnFormeAuHasard(t *testing.T) {
	morceaux := []string{
		"mot", "un", "été", "😀", " ", " ", "\n", "\n\n", "**gras**", "*ita*", "_ita_", "~~bar~~", "`code`",
		"[lib](url)", "https://a.fr", "\n- ", "\n  - ", "\n1. ", "\n> ", "\n# ", "\n- [ ] ", "\n```\n",
		"\n| a | b |\n|---|---|\n| c | d |\n", "***x***", "__y__", "\ntitre\n===\n", "&amp;", "\\*", "*", "`", "\t",
	}
	notes := 8000
	if testing.Short() {
		notes = 1500
	}
	alea := rand.New(rand.NewSource(22122026))
	poses, rates := 0, 0
	for i := 0; i < notes; i++ {
		var b strings.Builder
		for n := alea.Intn(9) + 1; n > 0; n-- {
			b.WriteString(morceaux[alea.Intn(len(morceaux))])
		}
		a := AnalyserNote(b.String())
		d := Doc{Text: b.String(), Start: alea.Intn(len(a.units) + 1), End: alea.Intn(len(a.units) + 1)}
		actives := a.Actives(d.Start, d.End)
		for _, action := range Actions() {
			// Le bouton surligné est celui qui retirerait : les deux calculs
			// sont séparés, leur réponse doit rester la même.
			if p, _ := a.plan(d.Start, d.End, action); p.retire != slices.Contains(actives, action) {
				t.Fatalf("%s sur %q : retire = %t, boutons surlignés %v", action, renderDoc(d), p.retire, actives)
			}
			apres, err := Apply(d, action)
			if err != nil {
				t.Fatalf("%s sur %q : %v", action, renderDoc(d), err)
			}
			if n := apres.Length(); apres.Start < 0 || apres.End < apres.Start || apres.End > n {
				t.Fatalf("%s sur %q : sélection [%d,%d) hors des %d unités", action, renderDoc(d), apres.Start, apres.End, n)
			}
			titre := action == ActionH1 || action == ActionH2 || action == ActionH3
			if !titre || apres.Text == d.Text || slices.Contains(actives, action) {
				continue
			}
			poses++
			if !slices.Contains(AnalyserNote(apres.Text).Actives(apres.Start, apres.End), action) {
				rates++
			}
		}
	}
	// Quelques notes sans queue ni tête changent de structure autour du titre.
	if poses == 0 || rates*200 > poses {
		t.Errorf("%d titres sur %d ne sont pas reconnus après l'appui", rates, poses)
	}
}

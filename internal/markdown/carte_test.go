package markdown

import (
	"encoding/binary"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"unicode"
	"unicode/utf16"
	"unicode/utf8"
)

// Notes qui passent par toutes les balises de CommonMark et de GFM.
var notesCarte = []string{
	"", "\n", "texte", "a\nb", "# Titre *é* 😀 ##\n\nSuite", "#\n\n## \n", "Setext **gras**\n===\n\nAutre\n---\n",
	"> Titre cité\n> ===\n> suite",
	"Un ***deux*** et **un *deux* trois** et *a **b*** ~~barré~~ ~seul~",
	"__gras__ _it_ snake_case_ici 2 * 3 * 4",
	"`co de` `` a`b `` ` x ` ` ` ``` `` ```",
	"[lien **g**](http://a.fr \"t\") ![alt *i*](x.png) [](vide) [a](<b c> 'd\\'e') [p](a(b)c) [v]()",
	"[suite\nligne](http://a.fr\n\"titre\") fin",
	"> [suite\n> ligne](http://a.fr\n> \"titre\") fin",
	"[ref][r] [r][] [r] ![r] [inconnu]\n\n[r]: http://d.fr \"t\"\n",
	"<http://b.fr> www.c.fr (http://d.fr) <moi@ex.fr> moi@ex.fr",
	"a\\*b \\\\ \\&nbsp; &nbsp;x &amp; &#233; &#xE9; &inconnue; & `\\* &nbsp;`",
	"<u>s</u> a<br>b <!-- c -->\nsuite  \nfin\\\nvraie fin",
	"<div>\nhtml\n</div>\n\n<!-- a\nb -->\n\ntexte",
	"> cite *i*\n> > deux\n> suite\nparesseux\n>\n> fin\n\n>\n",
	"- un\n  - deux **g**\n    para\n\n    para2\n- - double\n-\n* autre\n+ encore",
	"- [ ] tâche\n- [x] faite *i*\n  - [X] sous\n1. [ ] num\n",
	"1. a\n2) b\n10. c\n    - d\n",
	"```go\nx := 1\n\n**pas gras**\n```\n\n~~~\n```\n~~~\n",
	"````\n```\n````\n\n```\n```\n\n```\nouvert",
	"> ```\n> a\n>\n> b\n> ```\n> fin\n\n> ```\n> a\n```\nb\n```",
	"- ```\n  a\n  ```\n- ```\n  b\n```\nc\n```\n",
	"    indenté\n    *x*\n\n\tet tab\n", "a\n\n---\n\n***\n> ---\n- ***\n",
	"| a | **b** |\n|---|:-:|\n| `c` | d \\| e |\n| x |\n| 1 | 2 | 3 |\nfin | f\n",
	"a | b\n-|-\nc | `d\\|e`\n\n> | a | b |\n> |---|---|\n> | c | *d* |\n",
	"- > - ## Titre\n  >   texte\n", "\ufeff# Titre\n\né **g**", "a\r\n**b**\r\n\r\n- c\rd",
	"**a\nb** *c\nd*", "> **a\n> b**", "* * *\n- a\n\n  # b\n", "#pas un titre\n===\n", "é😀**é😀**😀",
	"[a]: b\n[c]: d\ntexte", "* **\n* a", "**a**b**c**", "***a** b*", "*a **b***", "- a\n\n\n> \n> b\n>\n",
	"-\ta\n\n1.\tb\n\n>\tc", "[![img](a.png)](b)", "**[a](b)**~~*c*~~", "`a\nb` et > `c`",
	"*0**", "**a***", "*a**b*", "~~é~",
	// Tabulations après un marqueur, tableaux et titres mal rangés par goldmark.
	">\t>\"a\n- 1. b", "1. >\t*\n\n<a", ">\t# **|\n|-|-|\n|", "|\n|-|-|\n|\n    > |\n", "# a\n===", "# <b>\n---\n\n#",
	"# #)a\n---é\n- ", "_a |\n|-|-|\n|b\n    > ",
}

// corpusCarte rend les cas ci-dessus et, si OCNOTES_CORPUS désigne un dossier,
// ses notes Markdown.
func corpusCarte(t *testing.T) []string {
	notes := append([]string{tousLesCas()}, notesCarte...)
	if dossier := os.Getenv("OCNOTES_CORPUS"); dossier != "" {
		_ = filepath.Walk(dossier, func(p string, _ os.FileInfo, err error) error {
			if err == nil && strings.HasSuffix(p, ".md") {
				if b, err := os.ReadFile(p); err == nil {
					notes = append(notes, string(b))
				}
			}
			return nil
		})
		t.Logf("%d notes", len(notes))
	}
	return notes
}

func tousLesCas() string { return strings.Join(notesCarte[4:], "\n\ncoupure\n\n") }

// lettres ne garde que ce qui se voit. Les blancs ne se comparent pas : le
// découpage des lignes et des cellules appartient à l'aperçu.
func lettres(s string) string {
	return strings.Map(func(r rune) rune {
		if unicode.IsSpace(r) || r == '\ufeff' {
			return -1
		}
		return r
	}, s)
}

// Le texte privé de ses balises est celui de l'aperçu : c'est ce qui permet au
// mode visuel de montrer la même chose que lui.
func TestCarteCommeApercu(t *testing.T) {
	for _, note := range corpusCarte(t) {
		verifierCommeApercu(t, note)
	}
}

func verifierCommeApercu(t *testing.T, note string) {
	t.Helper()
	u := utf16.Encode([]rune(note))
	lire := func(d, f int) string { return string(utf16.Decode(u[d:f])) }
	var vu strings.Builder
	o := 0
	for _, m := range Cartographier(note).Marques {
		vu.WriteString(lire(o, m.Debut))
		if m.Genre == MarqueEchappe || m.Genre == MarqueEntite {
			vu.WriteString(decoderTexte([]byte(lire(m.Debut, m.Fin))))
		}
		o = m.Fin
	}
	vu.WriteString(lire(o, len(u)))

	var attendu strings.Builder
	texte := strings.NewReplacer("\r\n", "\n", "\r", "\n").Replace(strings.TrimPrefix(note, "\ufeff"))
	src := []byte(texte)
	r := &renderer{src: src, pos: positions{src: src}}
	r.walk(analyser(src), blockCtx{})
	for _, b := range r.out {
		attendu.WriteString(b.Text + strings.Join(b.Cells, ""))
	}
	// L'aperçu ajoute le schéma d'une adresse en « www. », absent de la source.
	a := strings.ReplaceAll(lettres(attendu.String()), "http://www.", "www.")
	v := strings.ReplaceAll(lettres(vu.String()), "http://www.", "www.")
	if a != v {
		k := 0
		for k < min(len(a), len(v)) && a[k] == v[k] {
			k++
		}
		t.Errorf("note %.60q\naperçu …%.80q\ncarte  …%.80q", note, a[max(0, k-10):], v[max(0, k-10):])
	}
}

// Les bornes tiennent dans la source, les marques sont triées et disjointes,
// aucune ne franchit une ligne, et chacune touche l'élément qu'elle désigne.
func TestCarteBienFormee(t *testing.T) {
	for _, note := range corpusCarte(t) {
		verifierBienFormee(t, note)
	}
}

func verifierBienFormee(t *testing.T, note string) {
	t.Helper()
	u := utf16.Encode([]rune(note))
	c := Cartographier(note)
	for i, e := range c.Elements {
		if !(0 <= e.Debut && e.Debut <= e.DebutContenu && e.DebutContenu <= e.FinContenu &&
			e.FinContenu <= e.Fin && e.Fin <= len(u)) {
			t.Fatalf("note %.60q : élément %d mal borné %+v", note, i, e)
		}
		if i > 0 && e.Debut < c.Elements[i-1].Debut {
			t.Fatalf("note %.60q : éléments dans le désordre %+v, %+v", note, c.Elements[i-1], e)
		}
	}
	o := 0
	for _, m := range c.Marques {
		if m.Debut < o || m.Fin <= m.Debut || m.Fin > len(u) {
			t.Fatalf("note %.60q : marque mal placée %+v après %d", note, m, o)
		}
		for _, x := range u[m.Debut:m.Fin] {
			if x == '\n' {
				t.Fatalf("note %.60q : marque sur deux lignes %+v", note, m)
			}
		}
		if m.Element >= len(c.Elements) {
			t.Fatalf("note %.60q : élément inconnu %+v", note, m)
		}
		if m.Element >= 0 && m.Genre != MarqueRetrait {
			if e := c.Elements[m.Element]; m.Fin <= e.Debut || m.Debut >= max(e.Fin, e.Debut+1) {
				t.Fatalf("note %.60q : marque %+v hors de son élément %+v", note, m, e)
			}
		}
		o = m.Fin
	}
}

// decrire rend la carte lisible : « genre:source[contenu] » par élément, puis
// « genre:source@élément » par marque.
func decrire(note string) (elements, marques []string) {
	u := utf16.Encode([]rune(note))
	lire := func(d, f int) string { return string(utf16.Decode(u[d:f])) }
	c := Cartographier(note)
	for _, e := range c.Elements {
		elements = append(elements, fmt.Sprintf("%d/%d:%s[%s]", e.Genre, e.Info, lire(e.Debut, e.Fin), lire(e.DebutContenu, e.FinContenu)))
	}
	for _, m := range c.Marques {
		marques = append(marques, fmt.Sprintf("%d:%s@%d", m.Genre, lire(m.Debut, m.Fin), m.Element))
	}
	return elements, marques
}

func TestCarteElements(t *testing.T) {
	cas := []struct {
		note              string
		elements, marques string
	}{
		{"é ***a***", "1/0:é ***a***[é ***a***] 13/0:***a***[**a**] 12/0:**a**[a]", "1:*@1 1:**@2 1:**@2 1:*@1"},
		{"**un *deux***", "1/0:**un *deux***[**un *deux***] 12/0:**un *deux***[un *deux*] 13/0:*deux*[deux]", "1:**@1 1:*@2 1:*@2 1:**@1"},
		{"## T *i* ##", "2/2:## T *i* ##[T *i*] 13/0:*i*[i]", "6:## @0 1:*@1 1:*@1 6: ##@0"},
		{"T\n===", "2/1:T\n===[T]", "7:===@0"},
		{"[a](b \"c\")", "1/0:[a](b \"c\")[[a](b \"c\")] 16/0:[a](b \"c\")[a]", "1:[@1 1:](b \"c\")@1"},
		{"![a][r]\n\n[r]: x", "1/0:![a][r][![a][r]] 17/0:![a][r][a]", "1:![@1 1:][r]@1 14:[r]: x@-1"},
		{"> - [x] a", "6/0:> - [x] a[- [x] a] 5/0:- [x] a[[x] a] 1/0:[x] a[[x] a]", "3:> @0 4:- @1 5:[x]@1"},
		{"> > a\n> b", "6/0:> > a\n> b[> a\n> b] 6/1:> a\n> b[a\n> b] 1/0:a\n> b[a\n> b]", "3:> @0 3:> @1 3:> @0"},
		{"> a\n>\n> b", "6/0:> a\n>\n> b[a\n>\n> b] 1/0:a[a] 1/0:b[b]", "3:> @0 3:>@0 3:> @0"},
		{"10. a\n    - b", "4/0:10. a\n    - b[a\n    - b] 1/0:a[a] 3/1:- b[b] 1/0:b[b]", "4:10. @0 2:    @2 4:- @2"},
		{"~~~go\nx\n~~~", "7/0:~~~go\nx\n~~~[x]", "8:~~~go@0 8:~~~@0"},
		{"> ```\n> a\n```\nb", "6/0:> ```\n> a[```\n> a] 7/0:```\n> a[a] 7/0:```\nb[b]", "3:> @0 8:```@1 3:> @0 8:```@2"},
		{"|a|b|\n|-|-|\n|c|d|", "8/2:|a|b|\n|-|-|\n|c|d|[|a|b|\n|-|-|\n|c|d|] 9/0:a[a] 9/4:b[b] 9/0:c[c] 9/4:d[d]",
			"13:|@0 13:|@0 13:|@0 13:|-|-|@0 13:|@0 13:|@0 13:|@0"},
		// Colonne et alignement ; la cellule vide n'a pas d'élément.
		{"a|b|c\n:-|-:|:-:\n|x||z", "8/3:a|b|c\n:-|-:|:-:\n|x||z[a|b|c\n:-|-:|:-:\n|x||z] 9/1:a[a] 9/6:b[b] 9/11:c[c] 9/1:x[x] 9/11:z[z]",
			"13:|@0 13:|@0 13::-|-:|:-:@0 13:|@0 13:||@0"},
		{"`` a`b ``", "1/0:`` a`b ``[`` a`b ``] 15/0:`` a`b ``[a`b]", "1:`` @1 1: ``@1"},
	}
	for _, c := range cas {
		e, m := decrire(c.note)
		if g := strings.Join(e, " "); g != c.elements {
			t.Errorf("%q, éléments\nobtenu  %s\nattendu %s", c.note, g, c.elements)
		}
		if g := strings.Join(m, " "); g != c.marques {
			t.Errorf("%q, marques\nobtenu  %s\nattendu %s", c.note, g, c.marques)
		}
	}
}

func TestCarteBinaire(t *testing.T) {
	c := Cartographier("é **a**")
	b := c.Binaire()
	lire := func(i int) int { return int(int32(binary.LittleEndian.Uint32(b[4*i:]))) }
	if len(b) != 4*(3+6*2+4*2) || lire(0) != 1 || lire(1) != 2 || lire(2) != 2 {
		t.Fatalf("en-tête inattendu : %d octets, %d %d %d", len(b), lire(0), lire(1), lire(2))
	}
	for i, v := range []int{int(ElementGras), 0, 2, 7, 4, 5} {
		if lire(9+i) != v {
			t.Errorf("gras, champ %d : %d, attendu %d", i, lire(9+i), v)
		}
	}
	for i, v := range []int{int(MarqueBord), 2, 4, 1} {
		if lire(15+i) != v {
			t.Errorf("première marque, champ %d : %d, attendu %d", i, lire(15+i), v)
		}
	}
}

func FuzzCarte(f *testing.F) {
	for _, n := range notesCarte {
		f.Add(n)
	}
	f.Fuzz(func(t *testing.T, note string) {
		// Un octet invalide n'arrive jamais ici : la note est décodée avant.
		// Et l'aperçu raccourcit les mots démesurés, la carte non.
		if !utf8.ValidString(note) || strings.ContainsRune(note, 0) || len(note) > 500 {
			t.Skip()
		}
		verifierBienFormee(t, note)
		verifierCommeApercu(t, note)
	})
}

func BenchmarkCarte(b *testing.B) {
	note := strings.Repeat(tousLesCas()+"\n\n", 150)
	b.SetBytes(int64(len(note)))
	for b.Loop() {
		_ = Cartographier(note).Binaire()
	}
}

// goldmark range le tableau pris dans un titre souligné avant ce titre :
// l'ordre de l'aperçu n'est pas celui de la source, mais la carte doit
// rester lisible. Ces notes la faisaient planter.
func TestCarteTableauDansUnTitre(t *testing.T) {
	for _, note := range []string{"*ta*\n|\n-|\n_\n-", "**x***\n|\n-|\n;\n-", "[a](b)\n|\n-|\n;\n-"} {
		fin := 0
		for _, m := range Cartographier(note).Marques {
			if m.Debut < fin || m.Fin <= m.Debut || m.Fin > len(note) {
				t.Errorf("%q : marque %+v après %d", note, m, fin)
			}
			fin = m.Fin
		}
	}
}

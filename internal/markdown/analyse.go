package markdown

import (
	"sort"
	"strings"
	"unicode/utf16"
)

// Analyse est une note lue une fois, sur laquelle la barre d'outils travaille :
// ce qui est actif sous le curseur (Actives), ce qu'un appui change (Editer).
//
// Elle ne change jamais après sa construction : plusieurs goroutines peuvent la
// lire, et une frappe en demande une nouvelle.
type Analyse struct {
	units  []uint16
	carte  Carte
	lignes []lineRange
}

// AnalyserNote lit une note Markdown.
func AnalyserNote(texte string) *Analyse {
	units := utf16.Encode([]rune(texte))
	return &Analyse{units: units, carte: Cartographier(texte), lignes: splitLines(units)}
}

// Carte rend la carte des balises de la note.
func (a *Analyse) Carte() Carte { return a.carte }

// Edition est le résultat d'une action : [Debut, Fin) devient Texte, puis la
// sélection va en [SelDebut, SelFin), comptée dans le nouveau texte.
type Edition struct {
	Debut, Fin       int
	Texte            string
	SelDebut, SelFin int
}

// lineRange délimite une ligne dans un tableau d'unités ; end exclut le saut
// de ligne.
type lineRange struct {
	start, end int
}

func splitLines(units []uint16) []lineRange {
	lines := []lineRange{}
	start := 0
	for i, u := range units {
		if u == '\n' {
			lines = append(lines, lineRange{start, i})
			start = i + 1
		}
	}
	return append(lines, lineRange{start, len(units)})
}

func (a *Analyse) texte(debut, fin int) string { return decodeUnits(a.units[debut:fin]) }

// ligneDe rend l'indice de la ligne qui contient pos.
func (a *Analyse) ligneDe(pos int) int {
	return max(0, sort.Search(len(a.lignes), func(i int) bool { return a.lignes[i].start > pos })-1)
}

// lignesTouchees rend la première et la dernière ligne de la sélection.
//
// Une sélection qui s'arrête exactement au début d'une ligne ne l'embarque
// pas : sélectionner « un\n » dans « un\ndeux » ne met pas « deux » en forme.
func (a *Analyse) lignesTouchees(debut, fin int) (premiere, derniere int) {
	premiere, derniere = a.ligneDe(debut), a.ligneDe(fin)
	if derniere > premiere && a.lignes[derniere].start == fin {
		derniere--
	}
	return premiere, derniere
}

// marqueDepuis rend l'indice de la première marque qui finit après pos.
func (a *Analyse) marqueDepuis(pos int) int {
	return sort.Search(len(a.carte.Marques), func(i int) bool { return a.carte.Marques[i].Fin > pos })
}

// marqueContenant rend la marque dont pos est strictement à l'intérieur.
func (a *Analyse) marqueContenant(pos int) (Marque, bool) {
	if i := a.marqueDepuis(pos); i < len(a.carte.Marques) && a.carte.Marques[i].Debut < pos {
		return a.carte.Marques[i], true
	}
	return Marque{}, false
}

// marqueA rend la marque qui commence en pos.
func (a *Analyse) marqueA(pos int) (Marque, bool) {
	if i := a.marqueDepuis(pos); i < len(a.carte.Marques) && a.carte.Marques[i].Debut == pos {
		return a.carte.Marques[i], true
	}
	return Marque{}, false
}

// marqueAvant rend la marque qui finit en pos.
func (a *Analyse) marqueAvant(pos int) (Marque, bool) {
	if i := a.marqueDepuis(pos - 1); pos > 0 && i < len(a.carte.Marques) && a.carte.Marques[i].Fin == pos {
		return a.carte.Marques[i], true
	}
	return Marque{}, false
}

// marquesDe rend les marques de genre g de l'élément i.
func (a *Analyse) marquesDe(i int, g GenreMarque) []Marque {
	var out []Marque
	e := a.carte.Elements[i]
	for k := a.marqueDepuis(e.Debut); k < len(a.carte.Marques) && a.carte.Marques[k].Debut < e.Fin; k++ {
		if m := a.carte.Marques[k]; m.Element == i && m.Genre == g {
			out = append(out, m)
		}
	}
	return out
}

// dePrefixe dit si une marque tient au début d'une ligne, devant son texte.
func dePrefixe(g GenreMarque) bool {
	switch g {
	case MarqueRetrait, MarqueCitation, MarqueListe, MarqueCase, MarqueTitre:
		return true
	}
	return false
}

// finPrefixe rend la position où commence le texte de la ligne, après
// retrait, « > », puce, case et dièses.
func (a *Analyse) finPrefixe(ligne lineRange) int {
	o := ligne.start
	for k := a.marqueDepuis(o); k < len(a.carte.Marques); k++ {
		m := a.carte.Marques[k]
		if m.Debut != o || !dePrefixe(m.Genre) {
			// Une case à cocher peut être séparée de sa puce par une espace.
			if m.Genre != MarqueCase || m.Debut >= ligne.end || !a.blancs(o, m.Debut) {
				break
			}
		}
		o = m.Fin
	}
	return min(o, ligne.end)
}

// blancs dit si [debut, fin) ne contient que des blancs de bord.
func (a *Analyse) blancs(debut, fin int) bool {
	for i := debut; i < fin; i++ {
		if !bordRognable(a.units[i]) {
			return false
		}
	}
	return true
}

// --- Modifications ----------------------------------------------------------

// remplacement remplace [debut, fin) par texte.
type remplacement struct {
	debut, fin int
	texte      string
}

// plan est ce que ferait une action : des remplacements disjoints, et la
// sélection qui suit, dans le nouveau texte.
type plan struct {
	remplacements []remplacement
	debut, fin    int
	// retire est vrai quand l'action défait une mise en forme présente : c'est
	// ce qui surligne son bouton.
	retire bool
}

// sansEffet laisse le texte et la sélection tels quels.
func sansEffet(debut, fin int) plan { return plan{debut: debut, fin: fin} }

func (p *plan) remplacer(debut, fin int, texte string) {
	p.remplacements = append(p.remplacements, remplacement{debut, fin, texte})
}

// ranger trie les remplacements. À la même position, une insertion passe avant
// ce qui est retiré.
func (p *plan) ranger() {
	sort.SliceStable(p.remplacements, func(i, j int) bool {
		a, b := p.remplacements[i], p.remplacements[j]
		if a.debut != b.debut {
			return a.debut < b.debut
		}
		return a.fin < b.fin
	})
}

// reporter donne la position de pos dans le nouveau texte ; apres place celle
// d'une insertion faite exactement en pos après elle, et non avant.
func (p *plan) reporter(pos int, apres bool) int {
	decalage := 0
	for _, r := range p.remplacements {
		switch {
		case r.fin < pos, r.fin == pos && (r.debut < pos || apres):
			decalage += longueurUTF16(r.texte) - (r.fin - r.debut)
		case r.debut < pos: // pos est dans la partie remplacée
			return r.debut + decalage + longueurUTF16(r.texte)
		}
	}
	return pos + decalage
}

func longueurUTF16(s string) int {
	n := 0
	for _, r := range s {
		n += len(utf16.AppendRune(nil, r))
	}
	return n
}

// edition rassemble les remplacements en un seul, du premier au dernier : le
// champ de saisie n'a ainsi qu'une modification à annuler.
func (a *Analyse) edition(p plan) Edition {
	e := Edition{SelDebut: p.debut, SelFin: p.fin}
	if len(p.remplacements) == 0 {
		return e
	}
	e.Debut = p.remplacements[0].debut
	e.Fin = e.Debut
	var texte strings.Builder
	for _, r := range p.remplacements {
		texte.WriteString(a.texte(e.Fin, r.debut))
		texte.WriteString(r.texte)
		e.Fin = r.fin
	}
	e.Texte = texte.String()
	return e
}

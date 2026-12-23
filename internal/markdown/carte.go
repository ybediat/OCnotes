package markdown

import (
	"bytes"
	"encoding/binary"
	"slices"
	"sort"
	"strings"

	"github.com/yuin/goldmark/ast"
	east "github.com/yuin/goldmark/extension/ast"
	"github.com/yuin/goldmark/text"
)

// GenreElement dit ce qu'est un élément de la note.
//
// Les valeurs traversent la frontière en binaire (voir Carte.Binaire) : elles
// ne se renumérotent pas, on ajoute à la fin.
type GenreElement int

const (
	ElementParagraphe GenreElement = iota + 1
	ElementTitre                   // Info : niveau, 1 à 6
	ElementPuce                    // Info : imbrication de liste, 0 au premier niveau
	ElementNumero                  // Info : idem
	ElementTache                   // Info : idem
	ElementCitation                // Info : imbrication de citation, 0 au premier niveau
	ElementBlocCode                // Info : 0 clôturé, 1 indenté
	ElementTableau                 // Info : nombre de colonnes
	ElementCellule                 // Info : colonne * 4 + alignement (0 aucun, 1 gauche, 2 droite, 3 centre)
	ElementFilet
	ElementHTML
	ElementGras
	ElementItalique
	ElementBarre
	ElementCode
	ElementLien
	ElementImage
	ElementAutolien
)

// GenreMarque dit ce qu'est une balise.
type GenreMarque int

const (
	// MarqueBord ouvre ou ferme un élément en ligne : « ** », « [ », « ](…) ».
	MarqueBord     GenreMarque = iota + 1
	MarqueRetrait              // blancs en tête de ligne
	MarqueCitation             // « > »
	MarqueListe                // « - », « 1. », espaces qui suivent comprises
	MarqueCase                 // « [ ] », « [x] »
	MarqueTitre                // « ## », en tête comme en fin de ligne
	MarqueSouligne             // la ligne « === » ou « --- » sous un titre
	MarqueCloture              // « ```go », « ~~~ »
	MarqueFilet                // « --- »
	MarqueEchappe              // « \* » : s'affiche « * »
	MarqueEntite               // « &nbsp; » : s'affiche comme le caractère
	MarqueHTML                 // balise ou bloc HTML
	MarqueTableau              // « | » et la ligne de séparation
	MarqueReste                // définition de lien, « \ » de fin de ligne
)

// Element est une partie de la note que le Markdown met en forme.
//
// [Debut, Fin) comprend les balises, [DebutContenu, FinContenu) ce qu'elles
// entourent. Sans balise (un paragraphe), les deux se confondent.
type Element struct {
	Genre                    GenreElement
	Info                     int
	Debut, Fin               int
	DebutContenu, FinContenu int
}

// Marque est un morceau de source que l'aperçu n'affiche pas tel quel. Elle ne
// franchit jamais un saut de ligne.
type Marque struct {
	Genre      GenreMarque
	Debut, Fin int
	// Element est l'indice, dans Carte.Elements, de l'élément auquel la
	// balise appartient ; -1 pour celles qui n'en ont pas (un échappement).
	Element int
}

// Carte situe les balises d'une note dans sa source, en unités UTF-16.
//
// Elle est lue par goldmark, l'analyseur de l'aperçu : ce que l'une appelle
// balise est exactement ce que l'autre n'affiche pas (TestCarteCommeApercu).
// Les éléments sont dans l'ordre de la source, un conteneur avant ce qu'il
// contient ; les marques sont triées et ne se chevauchent pas.
type Carte struct {
	Elements []Element
	Marques  []Marque
}

// Cartographier analyse une note Markdown et en rend la carte.
func Cartographier(source string) Carte {
	src := []byte(source)
	// Même texte que l'aperçu (notes.Render retire la BOM et les « \r »), mais
	// sans rien décaler : les positions doivent valoir dans la source reçue.
	const bom = "\ufeff"
	origine := 0
	if strings.HasPrefix(source, bom) {
		src, origine = src[len(bom):], 1
	}
	for i, c := range src {
		if c != '\r' {
			continue
		}
		if i+1 < len(src) && src[i+1] == '\n' {
			src[i] = ' '
		} else {
			src[i] = '\n'
		}
	}

	c := &cartographe{src: src, prefixeFait: -1}
	c.blocs(analyser(src), contexte{item: -1})
	c.completer()
	c.convertir(origine)
	return Carte{Elements: c.elements, Marques: c.marques}
}

// tranche est un intervalle d'octets de la source.
type tranche struct{ debut, fin int }

// contexte porte les conteneurs ouverts autour d'un bloc.
type contexte struct {
	citations []int // indices des citations, de la plus large à la plus étroite
	items     []itemListe
	item      int // dernier élément de liste ouvert, -1 hors liste
}

type itemListe struct{ element, position int }

type cartographe struct {
	src      []byte
	elements []Element
	marques  []Marque
	visibles []tranche

	// prefixeFait est le début de la dernière ligne dont le préfixe a été lu :
	// deux cellules d'un tableau partagent leur ligne.
	prefixeFait int

	// finMarqueur est la fin du dernier « > » ou marqueur de liste ouvert.
	finMarqueur int

	// lu est la fin du dernier nœud en ligne lu, balises comprises.
	lu int
}

func (c *cartographe) ajouter(g GenreElement, info, debut int) int {
	c.elements = append(c.elements, Element{g, info, debut, debut, debut, debut})
	return len(c.elements) - 1
}

func (c *cartographe) marquer(g GenreMarque, debut, fin, element int) {
	if fin > debut {
		c.marques = append(c.marques, Marque{g, debut, fin, element})
	}
}

func (c *cartographe) debutLigne(o int) int { return bytes.LastIndexByte(c.src[:o], '\n') + 1 }

func (c *cartographe) finLigne(o int) int {
	if o >= len(c.src) {
		return len(c.src)
	}
	if i := bytes.IndexByte(c.src[o:], '\n'); i >= 0 {
		return o + i
	}
	return len(c.src)
}

func estEspace(b byte) bool { return b == ' ' || b == '\t' }

// sansBlancs recule fin tant que la source finit par un blanc.
func (c *cartographe) sansBlancs(debut, fin int) int {
	for fin > debut && (estEspace(c.src[fin-1]) || c.src[fin-1] == '\n') {
		fin--
	}
	return fin
}

// --- Blocs ------------------------------------------------------------------

// blocs parcourt les enfants d'un conteneur et rend la fin du dernier, ou -1.
func (c *cartographe) blocs(n ast.Node, ctx contexte) int {
	fin := -1
	for e := n.FirstChild(); e != nil; e = e.NextSibling() {
		fin = max(fin, c.bloc(e, ctx))
	}
	return fin
}

func (c *cartographe) bloc(n ast.Node, ctx contexte) int {
	switch b := n.(type) {
	case *ast.Heading:
		return c.titre(b, ctx)

	case *ast.Paragraph, *ast.TextBlock:
		l := n.Lines()
		if l.Len() == 0 {
			return -1
		}
		i := c.ajouter(ElementParagraphe, 0, l.At(0).Start)
		return c.feuille(n, i, ctx)

	case *ast.FencedCodeBlock:
		return c.codeCloture(b, ctx)

	case *ast.CodeBlock:
		l := b.Lines()
		if l.Len() == 0 {
			return -1
		}
		i := c.ajouter(ElementBlocCode, 1, l.At(0).Start)
		return c.lignesVisibles(b, i, ctx)

	case *ast.ThematicBreak:
		p := c.position(b, ctx, "-*_")
		c.prefixe(p, ctx)
		i := c.ajouter(ElementFilet, 0, p)
		fin := c.sansBlancs(p, c.finLigne(p))
		c.marquer(MarqueFilet, p, fin, i)
		c.elements[i].Fin = fin
		c.elements[i].DebutContenu, c.elements[i].FinContenu = fin, fin
		return fin

	case *ast.HTMLBlock:
		return c.html(b, ctx)

	case *east.Table:
		return c.tableau(b, ctx)

	case *ast.Blockquote:
		p := c.position(b, ctx, ">")
		c.finMarqueur = p + 1
		i := c.ajouter(ElementCitation, len(ctx.citations), p)
		ctx.citations = append(slices.Clip(ctx.citations), i)
		return c.conteneur(b, i, p, ctx)

	case *ast.List:
		return c.blocs(b, ctx)

	case *ast.ListItem:
		return c.itemDeListe(b, ctx)
	}
	return c.blocs(n, ctx)
}

// position rend le premier caractère du bloc n, qui doit être l'un de
// premiers.
//
// La position de goldmark ne suffit pas : après une tabulation (« >\t> a »),
// il compte en colonnes et tombe trop loin. Un bloc commence toujours au
// premier caractère non blanc qui suit les marqueurs de ses conteneurs.
func (c *cartographe) position(n ast.Node, ctx contexte, premiers string) int {
	valide := func(o int) bool { return o < len(c.src) && strings.IndexByte(premiers, c.src[o]) >= 0 }
	blancs := func(o int) int {
		for o < len(c.src) && estEspace(c.src[o]) {
			o++
		}
		return o
	}
	premier := ast.Node(n)
	for premier.PreviousSibling() == nil && premier.Parent() != nil && premier.Parent().Kind() == ast.KindList {
		premier = premier.Parent()
	}
	if premier.PreviousSibling() == nil && len(ctx.citations)+len(ctx.items) > 0 {
		if o := blancs(c.finMarqueur); valide(o) {
			return o
		}
	}
	p := min(n.Pos(), len(c.src))
	ligne := c.debutLigne(p)
	if o := c.sauterPrefixe(ligne, ctx); valide(o) {
		return o
	}
	if ligne > 0 {
		if o := c.sauterPrefixe(c.debutLigne(ligne-1), ctx); valide(o) {
			return o
		}
	}
	return p
}

// conteneur lit ce que contient une citation ou un élément de liste, et règle
// ses bornes. Vide, il n'a pas de feuille pour lire son préfixe : on le fait ici.
func (c *cartographe) conteneur(n ast.Node, i, position int, ctx contexte) int {
	premier := len(c.elements)
	fin := c.blocs(n, ctx)
	if fin < 0 {
		fin = c.sansBlancs(position, c.finLigne(position))
		c.prefixe(fin, ctx)
		c.elements[i].DebutContenu = fin
	} else if premier < len(c.elements) {
		c.elements[i].DebutContenu = c.elements[premier].Debut
	}
	c.elements[i].Fin, c.elements[i].FinContenu = fin, fin
	return fin
}

func (c *cartographe) itemDeListe(n *ast.ListItem, ctx contexte) int {
	genre := ElementPuce
	if liste, ok := n.Parent().(*ast.List); ok && liste.IsOrdered() {
		genre = ElementNumero
	}
	if premier := n.FirstChild(); premier != nil {
		if _, ok := taskState(premier); ok {
			genre = ElementTache
		}
	}
	p := c.position(n, ctx, "-*+0123456789")
	c.finMarqueur = c.finPuce(p)
	i := c.ajouter(genre, len(ctx.items), p)
	ctx.items = append(slices.Clip(ctx.items), itemListe{i, p})
	ctx.item = i
	return c.conteneur(n, i, p, ctx)
}

func (c *cartographe) titre(n *ast.Heading, ctx contexte) int {
	l := n.Lines()
	p := c.position(n, ctx, "#")
	// Un titre souligné peut commencer par « # » (« #mot ») : son contenu
	// commence alors dès ce caractère.
	souligne := l.Len() > 0 && (p < c.debutLigne(l.At(0).Start) || p >= l.At(0).Start || c.src[p] != '#')
	if souligne {
		p = l.At(0).Start
	}
	i := c.ajouter(ElementTitre, n.Level, p)
	if l.Len() == 0 { // « ## » seul
		c.prefixe(p, ctx)
		fin := c.sansBlancs(p, c.finLigne(p))
		c.marquer(MarqueTitre, p, fin, i)
		c.elements[i] = Element{ElementTitre, n.Level, p, fin, fin, fin}
		return fin
	}
	if !souligne {
		c.prefixe(p, ctx)
		contenu := l.At(0).Start
		c.marquer(MarqueTitre, p, contenu, i)
		fin := c.feuille(n, i, ctx)
		// Dièses de fermeture, facultatifs : « ## Titre ## ».
		bout := c.sansBlancs(fin, c.finLigne(fin))
		c.marquer(MarqueTitre, fin, bout, i)
		c.elements[i].Fin = bout
		return bout
	}
	fin := c.feuille(n, i, ctx)
	if c.finDeLigneSeule(fin, ctx, "=-") {
		d := c.sauterPrefixe(c.finLigne(fin)+1, ctx)
		c.prefixe(d, ctx)
		fin = c.sansBlancs(d, c.finLigne(d))
		c.marquer(MarqueSouligne, d, fin, i)
		c.elements[i].Fin = fin
	}
	return fin
}

// finDeLigneSeule dit si la ligne qui suit celle de o n'est faite que d'un
// même caractère, pris dans marques : le soulignement d'un titre.
func (c *cartographe) finDeLigneSeule(o int, ctx contexte, marques string) bool {
	if o > 0 && o <= len(c.src) && c.src[o-1] == '\n' {
		o--
	}
	d := c.finLigne(o) + 1
	if d >= len(c.src) {
		return false
	}
	d = c.sauterPrefixe(d, ctx)
	fin := c.sansBlancs(d, c.finLigne(d))
	return fin > d && strings.IndexByte(marques, c.src[d]) >= 0 &&
		len(bytes.Trim(c.src[d:fin], string(c.src[d]))) == 0
}

// finPuce rend la fin du marqueur de liste qui commence en o.
func (c *cartographe) finPuce(o int) int {
	for o < len(c.src) && c.src[o] >= '0' && c.src[o] <= '9' {
		o++
	}
	return min(o+1, len(c.src))
}

// sauterPrefixe passe, à partir du début de ligne o, les blancs et les « > »
// des citations ouvertes. Un « > » de plus appartient au texte.
func (c *cartographe) sauterPrefixe(o int, ctx contexte) int {
	for reste := len(ctx.citations); o < len(c.src); o++ {
		if c.src[o] == '>' && reste > 0 {
			reste--
		} else if !estEspace(c.src[o]) {
			break
		}
	}
	return o
}

// lignesVisibles traite un bloc de code dont les lignes s'affichent telles quelles.
func (c *cartographe) lignesVisibles(n ast.Node, i int, ctx contexte) int {
	l := n.Lines()
	fin := l.At(0).Start
	for k := 0; k < l.Len(); k++ {
		s := l.At(k)
		c.prefixe(s.Start, ctx)
		bout := s.Stop
		if bout > s.Start && c.src[bout-1] == '\n' {
			bout--
		}
		c.visibles = append(c.visibles, tranche{s.Start, bout})
		fin = max(fin, bout)
	}
	c.elements[i].DebutContenu, c.elements[i].FinContenu = l.At(0).Start, fin
	c.elements[i].Fin = fin
	return fin
}

func (c *cartographe) codeCloture(n *ast.FencedCodeBlock, ctx contexte) int {
	p := c.position(n, ctx, "`~")
	c.prefixe(p, ctx)
	i := c.ajouter(ElementBlocCode, 0, p)
	fin := c.finLigne(p)
	c.marquer(MarqueCloture, p, c.sansBlancs(p, fin), i)
	if n.Lines().Len() > 0 {
		fin = c.lignesVisibles(n, i, ctx)
	} else {
		c.elements[i].DebutContenu, c.elements[i].FinContenu = fin, fin
	}
	c.elements[i].Debut = p

	// Clôture du bas, absente d'un bloc resté ouvert. Une ligne qui commence
	// le bloc suivant n'en est pas une : une citation ou un élément de liste
	// qui se termine ferme son bloc de code sans clôture.
	suivante := c.finLigne(fin) + 1
	if suivante <= len(c.src)-3 {
		d := c.sauterPrefixe(suivante, ctx)
		bout := c.sansBlancs(d, c.finLigne(d))
		if bout-d >= 3 && (c.src[p] == c.src[d]) && d != positionSuivante(n) &&
			len(bytes.Trim(c.src[d:bout], string(c.src[p]))) == 0 {
			c.prefixe(d, ctx)
			c.marquer(MarqueCloture, d, bout, i)
			fin = bout
		}
	}
	c.elements[i].Fin = fin
	return fin
}

// positionSuivante rend la position du bloc qui suit n dans la source, ou -1.
func positionSuivante(n ast.Node) int {
	for ; n != nil; n = n.Parent() {
		if s := n.NextSibling(); s != nil {
			return s.Pos()
		}
	}
	return -1
}

func (c *cartographe) html(n *ast.HTMLBlock, ctx contexte) int {
	i := -1
	fin := -1
	ligne := func(s text.Segment) {
		if i < 0 {
			i = c.ajouter(ElementHTML, 0, s.Start)
		}
		c.prefixe(s.Start, ctx)
		bout := c.sansBlancs(s.Start, s.Stop)
		c.marquer(MarqueHTML, s.Start, bout, i)
		fin = max(fin, bout)
	}
	for k := 0; k < n.Lines().Len(); k++ {
		ligne(n.Lines().At(k))
	}
	if n.HasClosure() {
		ligne(n.ClosureLine)
	}
	if i >= 0 {
		e := &c.elements[i]
		e.Fin, e.DebutContenu, e.FinContenu = fin, fin, fin
	}
	return fin
}

func (c *cartographe) tableau(n *east.Table, ctx contexte) int {
	i := -1
	fin := -1
	// pipes marque ce que les cellules de la ligne n'ont pas pris.
	pipes := func(debut int, prises []tranche) {
		bout := c.sansBlancs(debut, c.finLigne(debut))
		for _, t := range prises {
			c.marquerSansBords(MarqueTableau, debut, t.debut, i)
			debut = max(debut, t.fin)
		}
		c.marquerSansBords(MarqueTableau, debut, bout, i)
		fin = max(fin, bout)
	}
	for r := n.FirstChild(); r != nil; r = r.NextSibling() {
		p := r.Pos()
		for p < len(c.src) && estEspace(c.src[p]) {
			p++
		}
		c.prefixe(p, ctx)
		if i < 0 {
			i = c.ajouter(ElementTableau, len(n.Alignments), p)
			c.elements[i].DebutContenu = p
		}
		var prises []tranche
		colonne := -1
		for cel := r.FirstChild(); cel != nil; cel = cel.NextSibling() {
			colonne++
			l := cel.Lines()
			if l == nil || l.Len() == 0 || l.At(0).Stop <= l.At(0).Start {
				continue
			}
			s := l.At(0)
			// La colonne : une cellule vide ne donne pas d'élément.
			k := c.ajouter(ElementCellule, colonne*4+alignement(n, colonne), s.Start)
			c.feuille(cel, k, ctx)
			prises = append(prises, tranche{s.Start, s.Stop})
		}
		pipes(p, prises)
		if _, ok := r.(*east.TableHeader); ok {
			if d := c.finLigne(p) + 1; d < len(c.src) {
				d = c.sauterPrefixe(d, ctx)
				c.prefixe(d, ctx)
				pipes(d, nil)
			}
		}
	}
	if i >= 0 {
		c.elements[i].Fin, c.elements[i].FinContenu = fin, fin
	}
	return fin
}

// alignement rend le code de l'alignement d'une colonne (voir ElementCellule).
func alignement(n *east.Table, colonne int) int {
	if colonne >= len(n.Alignments) {
		return 0
	}
	switch n.Alignments[colonne] {
	case east.AlignLeft:
		return 1
	case east.AlignRight:
		return 2
	case east.AlignCenter:
		return 3
	}
	return 0
}

// marquerSansBords marque [debut, fin) privé de ses blancs de bord.
func (c *cartographe) marquerSansBords(g GenreMarque, debut, fin, element int) {
	for debut < fin && estEspace(c.src[debut]) {
		debut++
	}
	c.marquer(g, debut, c.sansBlancs(debut, max(debut, fin)), element)
}

// prefixe marque ce qui précède contenu sur sa ligne : retrait, « > » de
// chaque citation, marqueur de chaque élément de liste.
func (c *cartographe) prefixe(contenu int, ctx contexte) {
	o := c.debutLigne(contenu)
	if o == c.prefixeFait {
		return
	}
	c.prefixeFait = o
	citation := 0
	for o < contenu {
		d := o
		switch b := c.src[o]; {
		case estEspace(b):
			for o < contenu && estEspace(c.src[o]) {
				o++
			}
			c.marquer(MarqueRetrait, d, o, ctx.item)

		case b == '>' && citation < len(ctx.citations):
			o++
			if o < contenu && estEspace(c.src[o]) {
				o++
			}
			c.marquer(MarqueCitation, d, o, ctx.citations[citation])
			citation++

		default:
			element := -1
			for _, it := range ctx.items {
				if it.position == o {
					element = it.element
				}
			}
			if element < 0 {
				return
			}
			o = c.finPuce(o)
			for o < contenu && estEspace(c.src[o]) {
				o++
			}
			c.marquer(MarqueListe, d, min(o, contenu), element)
		}
	}
}

// --- Texte en ligne ---------------------------------------------------------

// feuille lit un bloc de texte : préfixes de ses lignes et mises en forme.
// Rend la fin de son contenu, blancs de fin exclus.
func (c *cartographe) feuille(n ast.Node, i int, ctx contexte) int {
	l := n.Lines()
	for k := 0; k < l.Len(); k++ {
		c.prefixe(l.At(k).Start, ctx)
	}
	debut := l.At(0).Start
	fin := c.sansBlancs(debut, l.At(l.Len()-1).Stop)

	// Remis à zéro : goldmark peut ranger un tableau avant le titre qui le
	// précède, et ce qui y a été lu est alors plus loin que ce bloc.
	c.lu = 0
	premiere := len(c.marques)
	c.enLigne(n, false, i, ctx)
	// Une balise peut courir sur plusieurs lignes (« [a](url\n"titre") ») : on
	// la coupe aux lignes du bloc, sans quoi elle couvrirait un « > ».
	marques := slices.Clone(c.marques[premiere:])
	c.marques = c.marques[:premiere]
	for _, m := range marques {
		k := sort.Search(l.Len(), func(k int) bool { return l.At(k).Stop > m.Debut })
		for ; k < l.Len() && l.At(k).Start < m.Fin; k++ {
			s := l.At(k)
			d := max(m.Debut, s.Start)
			f := min(m.Fin, s.Stop)
			if f > d && c.src[f-1] == '\n' {
				f--
			}
			c.marquer(m.Genre, d, f, m.Element)
		}
	}

	e := &c.elements[i]
	e.DebutContenu, e.FinContenu, e.Fin = debut, fin, fin
	return fin
}

// enLigne parcourt les nœuds en ligne et rend l'étendue des enfants de n,
// balises comprises ; debut vaut -1 s'il n'y en a pas.
//
// goldmark ne garde la position que du texte. Les bornes d'une mise en forme
// se déduisent de celles de son contenu : le marqueur est collé dessus.
func (c *cartographe) enLigne(n ast.Node, brut bool, bloc int, ctx contexte) (debut, fin int) {
	debut, fin = -1, -1
	for e := n.FirstChild(); e != nil; e = e.NextSibling() {
		d, f := c.noeud(e, brut, bloc, ctx)
		if d < 0 {
			continue
		}
		if debut < 0 {
			debut = d
		}
		fin = max(fin, f)
	}
	return debut, fin
}

func (c *cartographe) noeud(n ast.Node, brut bool, bloc int, ctx contexte) (debut, fin int) {
	// entourer ajoute l'élément avant ses enfants, puis règle ses bornes.
	entourer := func(g GenreElement, brut bool, bornes func(d, f int) Element) (int, int) {
		i := c.ajouter(g, 0, 0)
		d, f := c.enLigne(n, brut, bloc, ctx)
		e := bornes(d, f)
		e.Genre = g
		c.elements[i] = e
		c.marquer(MarqueBord, e.Debut, e.DebutContenu, i)
		c.marquer(MarqueBord, e.FinContenu, e.Fin, i)
		c.lu = e.Fin
		return e.Debut, e.Fin
	}

	switch v := n.(type) {
	case *ast.Text:
		debut, fin = v.Segment.Start, v.Segment.Stop
		// Une suite de marqueurs qui n'a servi qu'en partie à fermer
		// (« *a** ») laisse un texte que goldmark situe au début de la suite,
		// alors que ce début est la fermeture : on le remet après elle.
		if debut < c.lu {
			debut, fin = c.lu, min(fin+c.lu-debut, len(c.src))
		}
		c.texte(debut, fin, brut)
		c.lu = fin
		return debut, fin

	case *ast.Emphasis:
		g := ElementItalique
		if v.Level >= 2 {
			g = ElementGras
		}
		return entourer(g, false, func(d, f int) Element {
			return Element{Debut: d - v.Level, DebutContenu: d, FinContenu: f, Fin: f + v.Level}
		})

	case *east.Strikethrough:
		return entourer(ElementBarre, false, func(d, f int) Element {
			// Un ou deux tildes, autant de chaque côté : dans « ~~a~ », le
			// premier reste du texte.
			k := 0
			for k < 2 && d-k > 0 && c.src[d-k-1] == '~' && f+k < len(c.src) && c.src[f+k] == '~' {
				k++
			}
			return Element{Debut: d - k, DebutContenu: d, FinContenu: f, Fin: f + k}
		})

	case *ast.CodeSpan:
		return entourer(ElementCode, true, func(d, f int) Element {
			p := v.Pos()
			accents := 0
			for p+accents < len(c.src) && c.src[p+accents] == '`' {
				accents++
			}
			if d < 0 {
				d, f = p+accents, p+accents
			}
			// Une espace de bord a pu être retirée, d'où la recherche.
			bout := f
			if k := bytes.IndexByte(c.src[f:], '`'); k >= 0 {
				bout = f + k + accents
			}
			return Element{Debut: p, DebutContenu: d, FinContenu: f, Fin: min(bout, len(c.src))}
		})

	case *ast.Link:
		return entourer(ElementLien, false, func(d, f int) Element {
			return c.bornesLien(v.Pos(), 1, d, f, v.Reference, ctx)
		})

	case *ast.Image:
		return entourer(ElementImage, false, func(d, f int) Element {
			return c.bornesLien(v.Pos(), 2, d, f, v.Reference, ctx)
		})

	case *ast.AutoLink:
		etiquette := v.Label(c.src)
		p := max(v.Pos(), 0)
		k := bytes.Index(c.src[p:], etiquette)
		if k < 0 {
			return -1, -1
		}
		i := c.ajouter(ElementAutolien, 0, p)
		e := Element{ElementAutolien, 0, p + k, p + k + len(etiquette), p + k, p + k + len(etiquette)}
		c.visibles = append(c.visibles, tranche{e.Debut, e.Fin})
		if e.Debut > 0 && c.src[e.Debut-1] == '<' && e.Fin < len(c.src) && c.src[e.Fin] == '>' {
			e.Debut--
			e.Fin++
			c.marquer(MarqueBord, e.Debut, e.DebutContenu, i)
			c.marquer(MarqueBord, e.FinContenu, e.Fin, i)
		}
		c.elements[i] = e
		c.lu = e.Fin
		return e.Debut, e.Fin

	case *east.TaskCheckBox:
		p := v.Pos()
		c.marquer(MarqueCase, p, p+3, ctx.item)
		return p, p + 3

	case *ast.RawHTML:
		if v.Segments.Len() == 0 {
			return -1, -1
		}
		for k := 0; k < v.Segments.Len(); k++ {
			s := v.Segments.At(k)
			c.marquer(MarqueHTML, s.Start, s.Stop, -1)
		}
		return v.Segments.At(0).Start, v.Segments.At(v.Segments.Len() - 1).Stop
	}
	return c.enLigne(n, brut, bloc, ctx)
}

// texte sépare, dans un morceau de texte, ce qui s'affiche tel quel des
// échappements et des entités.
func (c *cartographe) texte(debut, fin int, brut bool) {
	if brut {
		c.visibles = append(c.visibles, tranche{debut, fin})
		return
	}
	b := c.src[debut:fin]
	copie := 0
	for i := 0; i < len(b); {
		f, _, ok := lireSequence(b, i)
		if !ok {
			i++
			continue
		}
		g := MarqueEchappe
		if b[i] == '&' {
			g = MarqueEntite
		}
		c.visibles = append(c.visibles, tranche{debut + copie, debut + i})
		c.marquer(g, debut+i, debut+f, -1)
		i, copie = f, f
	}
	c.visibles = append(c.visibles, tranche{debut + copie, fin})
}

// bornesLien situe un lien ou une image dont le libellé couvre [d, f).
// ouvrante est la longueur de « [ » ou de « ![ ».
func (c *cartographe) bornesLien(p, ouvrante, d, f int, ref *ast.ReferenceLink, ctx contexte) Element {
	if d < 0 { // libellé vide
		d, f = p+ouvrante, p+ouvrante
	}
	e := Element{Debut: p, DebutContenu: p + ouvrante, FinContenu: f, Fin: f}
	// Entre le libellé et « ] », il ne peut rester que des blancs et des « > ».
	k := bytes.IndexByte(c.src[f:], ']')
	if k < 0 {
		return e
	}
	fin := f + k + 1
	e.Fin = fin
	switch {
	case ref == nil:
		e.Fin = c.finCible(fin, ctx)
	case ref.Type != ast.ReferenceLinkShortcut:
		// « [libellé][ref] » ou « [libellé][] ».
		e.Fin = c.apresFermante(fin+1, ']')
	}
	return e
}

// finCible rend la fin de « (adresse "titre") », qui commence en o. goldmark a
// déjà validé la syntaxe : il suffit de retrouver où elle s'arrête.
func (c *cartographe) finCible(o int, ctx contexte) int {
	blancs := func(o int) int {
		for o < len(c.src) && (c.src[o] == '\n' || estEspace(c.src[o])) {
			if c.src[o] == '\n' {
				o = c.sauterPrefixe(o+1, ctx)
				continue
			}
			o++
		}
		return o
	}
	o = blancs(o + 1)
	if o < len(c.src) && c.src[o] == '<' {
		o = c.apresFermante(o+1, '>')
	} else {
		for ouvertes := 0; o < len(c.src); o++ {
			b := c.src[o]
			if b == '\\' && o+1 < len(c.src) && c.src[o+1] != '\n' {
				o++
				continue
			}
			if b == '(' {
				ouvertes++
			} else if b == ')' {
				if ouvertes == 0 {
					return o + 1
				}
				ouvertes--
			} else if b == '\n' || estEspace(b) {
				break
			}
		}
	}
	o = blancs(o)
	if o < len(c.src) {
		switch b := c.src[o]; b {
		case '"', '\'':
			o = blancs(c.apresFermante(o+1, b))
		case '(':
			o = blancs(c.apresFermante(o+1, ')'))
		}
	}
	return min(o+1, len(c.src))
}

// apresFermante rend la position qui suit le premier caractère fermante non
// échappé à partir de o.
func (c *cartographe) apresFermante(o int, fermante byte) int {
	for ; o < len(c.src); o++ {
		if c.src[o] == '\\' {
			o++
			continue
		}
		if c.src[o] == fermante {
			return o + 1
		}
	}
	return len(c.src)
}

// --- Fin de parcours --------------------------------------------------------

// completer marque ce que l'aperçu n'affiche pas et qu'aucun bloc n'a pris :
// « > » d'une ligne vide de citation, définition de lien, « \ » en fin de ligne.
// Après lui, tout caractère non blanc de la source est affiché ou marqué.
func (c *cartographe) completer() {
	prises := slices.Clone(c.visibles)
	for _, m := range c.marques {
		prises = append(prises, tranche{m.Debut, m.Fin})
	}
	slices.SortFunc(prises, func(a, b tranche) int { return a.debut - b.debut })

	var citations []int
	for i, e := range c.elements {
		if e.Genre == ElementCitation {
			citations = append(citations, i)
		}
	}
	var ouvertes []int
	// citation rend la k-ième citation qui couvre ou touche la ligne.
	citation := func(ligne, k int) int {
		for len(citations) > 0 && c.elements[citations[0]].Debut <= ligne {
			ouvertes = append(ouvertes, citations[0])
			citations = citations[1:]
		}
		ouvertes = slices.DeleteFunc(ouvertes, func(i int) bool {
			return c.finLigne(c.elements[i].Fin)+1 < ligne
		})
		if k >= len(ouvertes) {
			return -1
		}
		return ouvertes[k]
	}

	trou := func(debut, fin int) {
		for debut < fin {
			bout := min(c.finLigne(debut), fin)
			o := debut
			if ligne := c.debutLigne(debut); ligne == debut {
				for k := 0; o < bout && (estEspace(c.src[o]) || c.src[o] == '>'); o++ {
					if c.src[o] != '>' {
						continue
					}
					f := o + 1
					if f < bout && estEspace(c.src[f]) {
						f++
					}
					i := citation(ligne, k)
					c.marquer(MarqueCitation, o, f, i)
					if i >= 0 {
						c.elements[i].Fin = max(c.elements[i].Fin, o+1)
					}
					k++
				}
			}
			c.marquerSansBords(MarqueReste, o, bout, -1)
			debut = bout + 1
		}
	}
	o := 0
	for _, t := range prises {
		if t.debut > o {
			trou(o, t.debut)
		}
		o = max(o, t.fin)
	}
	trou(o, len(c.src))
	slices.SortFunc(c.marques, func(a, b Marque) int { return a.Debut - b.Debut })
	c.trierElements()
}

// trierElements remet les éléments dans l'ordre de la source. Ils y sont déjà,
// sauf quand goldmark range un tableau avant le titre qui le précède.
func (c *cartographe) trierElements() {
	parDebut := func(a, b Element) int { return a.Debut - b.Debut }
	if slices.IsSortedFunc(c.elements, parDebut) {
		return
	}
	ordre := make([]int, len(c.elements))
	for i := range ordre {
		ordre[i] = i
	}
	slices.SortStableFunc(ordre, func(a, b int) int { return parDebut(c.elements[a], c.elements[b]) })
	tries := make([]Element, len(ordre))
	nouveau := make([]int, len(ordre))
	for i, ancien := range ordre {
		tries[i], nouveau[ancien] = c.elements[ancien], i
	}
	c.elements = tries
	for i := range c.marques {
		if e := c.marques[i].Element; e >= 0 {
			c.marques[i].Element = nouveau[e]
		}
	}
}

// convertir passe toutes les bornes d'octets en unités UTF-16. Elles sont
// triées d'abord : la source ne se parcourt qu'une fois.
func (c *cartographe) convertir(origine int) {
	bornes := make([]*int, 0, 4*len(c.elements)+2*len(c.marques))
	for i := range c.elements {
		e := &c.elements[i]
		bornes = append(bornes, &e.Debut, &e.Fin, &e.DebutContenu, &e.FinContenu)
	}
	for i := range c.marques {
		bornes = append(bornes, &c.marques[i].Debut, &c.marques[i].Fin)
	}
	slices.SortFunc(bornes, func(a, b *int) int { return *a - *b })
	p := positions{src: c.src}
	for _, b := range bornes {
		*b = p.unites(*b) + origine
	}
}

// versionCarte change si le format de Binaire change.
const versionCarte = 1

// Binaire encode la carte en entiers de 32 bits petit-boutistes : version,
// nombre d'éléments, nombre de marques, puis six entiers par élément (genre,
// info, début, fin, début et fin du contenu) et quatre par marque (genre,
// début, fin, élément).
//
// En JSON, la carte d'une note de 300 ko pèserait plusieurs fois la note.
func (c Carte) Binaire() []byte {
	out := make([]byte, 0, 4*(3+6*len(c.Elements)+4*len(c.Marques)))
	mettre := func(valeurs ...int) {
		for _, v := range valeurs {
			out = binary.LittleEndian.AppendUint32(out, uint32(int32(v)))
		}
	}
	mettre(versionCarte, len(c.Elements), len(c.Marques))
	for _, e := range c.Elements {
		mettre(int(e.Genre), e.Info, e.Debut, e.Fin, e.DebutContenu, e.FinContenu)
	}
	for _, m := range c.Marques {
		mettre(int(m.Genre), m.Debut, m.Fin, m.Element)
	}
	return out
}

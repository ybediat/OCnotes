package markdown

import (
	"strings"
	"unicode/utf16"
	"unicode/utf8"

	"github.com/yuin/goldmark"
	"github.com/yuin/goldmark/ast"
	"github.com/yuin/goldmark/extension"
	east "github.com/yuin/goldmark/extension/ast"
	"github.com/yuin/goldmark/text"
)

// Kind énumère les blocs qu'un aperçu sait afficher.
//
// Le modèle est délibérément *plat* : une note se rend en parcourant une liste,
// sans arbre à descendre côté Kotlin. L'imbrication survit dans Depth et Quote,
// qui suffisent à décaler un élément et à lui poser une barre de citation.
type Kind string

const (
	KindParagraph Kind = "paragraph"
	KindHeading   Kind = "heading"
	KindBullet    Kind = "bullet"
	KindOrdered   Kind = "ordered"
	KindTask      Kind = "task"
	KindCode      Kind = "code"
	KindRule      Kind = "rule"
	KindImage     Kind = "image"
	KindTableRow  Kind = "tablerow"

	// KindPlain porte un fichier qui n'est pas du Markdown, affiché tel quel.
	KindPlain Kind = "plain"

	// KindPageBreak marque un saut de page explicite. Le Markdown n'en a pas :
	// il ne sort que d'un .docx ou d'un .odt, où l'auteur l'a posé à la main.
	// Le bloc ne porte aucun champ — l'aperçu dessine un repère à sa place.
	KindPageBreak Kind = "pagebreak"
)

// Style énumère les mises en forme en ligne.
type Style string

const (
	StyleBold      Style = "bold"
	StyleItalic    Style = "italic"
	StyleStrike    Style = "strike"
	StyleCode      Style = "code"
	StyleLink      Style = "link"
	StyleUnderline Style = "underline"

	// StyleHighlight marque un passage surligné. Comme StyleUnderline, il ne
	// peut pas venir d'une note — le Markdown n'a pas de surlignage — et ne
	// sort que d'un .docx ou d'un .odt. La couleur du document ne traverse
	// pas : un passage est « marqué » ou il ne l'est pas.
	StyleHighlight Style = "highlight"
)

// Span est une portion mise en forme du texte d'un bloc.
//
// Start et End sont en **unités de code UTF-16**, comme partout ailleurs à la
// frontière : c'est l'unité d'AnnotatedString et de TextRange dans Compose,
// donc Kotlin pose les bornes telles quelles. Les offsets d'origine, eux, sont
// des octets — la conversion se fait ici, une fois, plutôt que de l'autre côté
// à chaque bloc.
type Span struct {
	Start int
	End   int
	Style Style
	Href  string // uniquement pour StyleLink
}

// Block est une unité d'affichage : un paragraphe, un titre, une puce…
type Block struct {
	Kind  Kind
	Text  string
	Spans []Span

	Level   int      // titre : 1 à 6
	Depth   int      // imbrication de liste, 0 au premier niveau
	Quote   int      // imbrication de citation, 0 hors citation
	Number  int      // liste numérotée : le numéro à afficher
	Checked bool     // tâche cochée
	Lang    string   // bloc de code : le langage annoncé, s'il y en a un
	Cells   []string // ligne de tableau
	Header  bool     // ligne de tableau : c'est l'en-tête

	// Source est la position, en unités UTF-16 du texte rendu, où commence le
	// contenu du bloc : le « [ » de la case pour une tâche, le premier
	// caractère du texte pour un titre ou un paragraphe. Elle sert à écrire
	// dans le champ depuis l'aperçu (case cochée) et à y sauter (plan).
	//
	// nil quand la position est inconnue ou douteuse — bloc de document, de
	// texte brut, ligne de tableau. Un pointeur et non un entier : zéro est une
	// position valide, celle d'une tâche en tête de note.
	Source *int

	// Cont marque un morceau qui continue le bloc précédent : un paragraphe
	// ou un bloc de code trop long, découpé par decouperGrosBlocs. L'aperçu
	// le colle au précédent, sans marqueur de liste ni case.
	Cont bool
}

// parser est construit une fois : goldmark est sûr en usage concurrent, et
// reconstruire l'analyseur à chaque aperçu ne servirait à rien.
//
// extension.GFM apporte les tableaux, le barré et les cases à cocher — que la
// barre d'outils de l'éditeur écrit elle-même (« ~~ », « - [ ] »). Sans elle,
// l'aperçu n'afficherait pas ce que ses propres boutons produisent.
var parser = goldmark.New(goldmark.WithExtensions(extension.GFM))

// analyser lit une source Markdown, pour l'aperçu comme pour la carte.
func analyser(src []byte) ast.Node { return parser.Parser().Parse(text.NewReader(src)) }

// Render analyse du Markdown et en renvoie les blocs d'affichage.
//
// Le HTML brut est ignoré plutôt que transmis : l'aperçu n'a pas de moteur
// pour l'interpréter, et une note vient d'un serveur partagé.
func Render(source string) []Block {
	if strings.TrimSpace(source) == "" {
		return nil
	}
	src := []byte(source)
	r := &renderer{src: src, pos: positions{src: src}}
	r.walk(analyser(src), blockCtx{})
	return decouperGrosBlocs(r.out)
}

// maxPlainLines borne le nombre de lignes d'un bloc de texte brut.
//
// RenderPlain rendait autrefois tout le fichier en un bloc unique. Deux
// conséquences, constatées sur appareil et non déduites :
//
//   - la LazyColumn de l'aperçu n'avait qu'un seul élément, donc elle ne
//     virtualisait rien — là où un Markdown de 295 ko lui en donne 1 105 et
//     se dessine en 1,77 ms ;
//   - sur un .txt de 292 ko, la hauteur intrinsèque de ce bloc atteignait
//     444 403 px et **faisait planter l'application**. Compose ne sait pas
//     représenter plus de 262 143 px dans un Constraints, et MarkdownView
//     mesure chaque bloc en IntrinsicSize.Min pour donner leur hauteur aux
//     barres de citation.
//
// Cette limite garde l'aperçu utilisable pour les fichiers texte volumineux.
const maxPlainLines = 40

// RenderPlain renvoie un fichier non-Markdown tel quel, découpé en blocs.
//
// Aucune interprétation : dans un .txt, « # » est un dièse et « - » un tiret.
// C'est le contrat annoncé à l'utilisateur, et le seul qui ne mente pas sur un
// fichier créé par un autre outil.
//
// Le découpage ne change rien à ce contrat : aucun caractère n'est perdu ni
// ajouté, seule la répartition en blocs change — voir decouperTexteBrut.
func RenderPlain(source string) []Block {
	body := strings.TrimRight(source, "\n")
	if strings.TrimSpace(body) == "" {
		return nil
	}

	morceaux := decouperTexteBrut(body)
	out := make([]Block, 0, len(morceaux))
	for _, m := range morceaux {
		out = append(out, protegerLaMiseEnPage(Block{Kind: KindPlain, Text: m}))
	}
	return out
}

// decouperTexteBrut découpe un texte brut en morceaux qu'un Text de Compose
// peut porter.
//
// **Aucun caractère n'est perdu** : la concaténation des morceaux rend le texte
// d'entrée, et TestRenderPlainNePerdRien le vérifie. C'est ce qui permet au
// découpage de rester invisible dans un format dont tout le contrat est de
// montrer le fichier tel quel.
//
// La coupure est cherchée sur une ligne vide, en reculant depuis la borne :
// l'espacement que la LazyColumn met entre deux blocs tombe alors là où le
// texte avait déjà une respiration. À défaut de ligne vide, on coupe sur une
// ligne quelconque plutôt que de laisser grossir le bloc — un texte sans une
// seule ligne vide est justement le cas qui fait planter l'aperçu.
func decouperTexteBrut(body string) []string {
	// SplitAfter garde le « \n » à la fin de chaque ligne : c'est ce qui rend
	// la concaténation exacte.
	lignes := strings.SplitAfter(body, "\n")

	var morceaux []string
	debut := 0
	for debut < len(lignes) {
		fin := debut + maxPlainLines
		if fin >= len(lignes) {
			morceaux = append(morceaux, strings.Join(lignes[debut:], ""))
			break
		}

		coupe := fin
		for i := fin - 1; i > debut; i-- {
			if strings.TrimSpace(lignes[i]) == "" {
				coupe = i + 1
				break
			}
		}
		morceaux = append(morceaux, strings.Join(lignes[debut:coupe], ""))
		debut = coupe
	}
	return morceaux
}

// --- Parcours des blocs -----------------------------------------------------

type blockCtx struct {
	depth int
	quote int
}

func (c blockCtx) deeper() blockCtx { c.depth++; return c }
func (c blockCtx) quoted() blockCtx { c.quote++; return c }

type renderer struct {
	src []byte
	out []Block
	pos positions
}

// positions convertit les offsets en octets de goldmark en unités UTF-16.
//
// La conversion est cumulative : les blocs sont rendus dans l'ordre de la
// source, donc chaque question reprend là où la précédente s'est arrêtée, et
// toute la note se parcourt une seule fois. Recompter depuis le début à
// chaque bloc rendrait Render quadratique sur la note de 295 ko.
type positions struct {
	src   []byte
	octet int // dernier offset converti, en octets
	unite int // le même, en unités UTF-16
}

func (p *positions) unites(octet int) int {
	// Un retour en arrière n'arrive pas dans un parcours ordonné ; s'il
	// arrivait, repartir du début reste juste, seulement plus lent.
	if octet < p.octet {
		p.octet, p.unite = 0, 0
	}
	for p.octet < octet && p.octet < len(p.src) {
		r, taille := utf8.DecodeRune(p.src[p.octet:])
		// Un octet invalide devient U+FFFD, une unité : c'est ce que fait la
		// conversion d'une chaîne Go vers Java.
		p.unite += utf16.RuneLen(r)
		p.octet += taille
	}
	return p.unite
}

// debut renvoie la position UTF-16 où commence le texte d'un bloc, ou nil
// quand le bloc n'a aucune ligne (titre vide).
func (r *renderer) debut(n ast.Node) *int {
	lignes := n.Lines()
	if lignes == nil || lignes.Len() == 0 {
		return nil
	}
	u := r.pos.unites(lignes.At(0).Start)
	return &u
}

// caseSource renvoie la position du « [ » d'une case à cocher, ou nil si la
// source ne montre pas « [ », un caractère, « ] » à cet endroit.
//
// C'est la garde de fabrication : la bascule écrira un caractère à
// position+1, et une position douteuse ferait écrire au mauvais endroit dans
// la vraie note. Mieux vaut une case qui reste décorative.
func (r *renderer) caseSource(n ast.Node) *int {
	lignes := n.Lines()
	if lignes == nil || lignes.Len() == 0 {
		return nil
	}
	o := lignes.At(0).Start
	if o+2 >= len(r.src) || r.src[o] != '[' || r.src[o+2] != ']' {
		return nil
	}
	switch r.src[o+1] {
	case ' ', 'x', 'X':
	default:
		return nil
	}
	u := r.pos.unites(o)
	return &u
}

func (r *renderer) walk(n ast.Node, ctx blockCtx) {
	for c := n.FirstChild(); c != nil; c = c.NextSibling() {
		r.node(c, ctx)
	}
}

func (r *renderer) node(n ast.Node, ctx blockCtx) {
	switch v := n.(type) {
	case *ast.Heading:
		r.inline(v, Block{Kind: KindHeading, Level: v.Level, Quote: ctx.quote, Source: r.debut(v)})

	case *ast.Paragraph:
		r.inline(v, Block{Kind: KindParagraph, Depth: ctx.depth, Quote: ctx.quote, Source: r.debut(v)})
	case *ast.TextBlock:
		r.inline(v, Block{Kind: KindParagraph, Depth: ctx.depth, Quote: ctx.quote, Source: r.debut(v)})

	case *ast.FencedCodeBlock:
		r.push(Block{
			Kind:  KindCode,
			Text:  codeText(v, r.src),
			Lang:  string(v.Language(r.src)),
			Quote: ctx.quote,
		})
	case *ast.CodeBlock:
		r.push(Block{Kind: KindCode, Text: codeText(v, r.src), Quote: ctx.quote})

	case *ast.ThematicBreak:
		r.push(Block{Kind: KindRule, Quote: ctx.quote})

	case *ast.Blockquote:
		r.walk(v, ctx.quoted())

	case *ast.List:
		r.list(v, ctx)

	case *east.Table:
		r.table(v, ctx)

	case *ast.HTMLBlock:
		// Rien à afficher : voir Render.

	default:
		r.walk(n, ctx)
	}
}

func (r *renderer) list(l *ast.List, ctx blockCtx) {
	number := l.Start
	if number < 1 {
		number = 1
	}
	for item := l.FirstChild(); item != nil; item = item.NextSibling() {
		kind, n := KindBullet, 0
		if l.IsOrdered() {
			kind, n = KindOrdered, number
			number++
		}
		r.item(item, kind, n, ctx)
	}
}

// item rend un élément de liste : son premier paragraphe porte le marqueur,
// tout ce qui suit — paragraphe de suite, sous-liste — descend d'un cran.
func (r *renderer) item(item ast.Node, kind Kind, number int, ctx blockCtx) {
	marque := false
	for c := item.FirstChild(); c != nil; c = c.NextSibling() {
		if !marque {
			switch c.(type) {
			case *ast.TextBlock, *ast.Paragraph:
				tpl := Block{Kind: kind, Number: number, Depth: ctx.depth, Quote: ctx.quote, Source: r.debut(c)}
				if checked, ok := taskState(c); ok {
					tpl.Kind, tpl.Checked, tpl.Number = KindTask, checked, 0
					tpl.Source = r.caseSource(c)
				}
				r.inline(c, tpl)
				marque = true
				continue
			}
		}
		r.node(c, ctx.deeper())
	}
}

// table aplatit un tableau en une suite de lignes.
//
// La mise en forme *à l'intérieur* d'une cellule est perdue : un tableau sert
// à comparer des valeurs, et un gras dans une cellule ne vaut pas le modèle
// qu'il faudrait pour le porter. À reprendre si l'usage le demande.
func (r *renderer) table(t *east.Table, ctx blockCtx) {
	for row := t.FirstChild(); row != nil; row = row.NextSibling() {
		_, header := row.(*east.TableHeader)

		cells := []string{}
		for cell := row.FirstChild(); cell != nil; cell = cell.NextSibling() {
			b := &inlineBuilder{}
			b.children(cell, r.src)
			cells = append(cells, b.text.String())
		}
		r.push(Block{Kind: KindTableRow, Cells: cells, Header: header, Quote: ctx.quote})
	}
}

// inline construit le texte et les spans d'un bloc.
//
// Une image rencontrée au premier niveau coupe le bloc et devient un bloc à
// elle seule. Ce n'est pas un raffinement d'affichage : l'éditeur web
// d'OpenCloud insère les images en « data:image/jpeg;base64,… », soit
// plusieurs mégaoctets d'URL. Laisser ça rejoindre le texte d'un paragraphe
// donnerait un pavé illisible, et le ferait traverser la frontière gomobile
// pour rien.
func (r *renderer) inline(n ast.Node, tpl Block) {
	b := &inlineBuilder{}
	for c := n.FirstChild(); c != nil; c = c.NextSibling() {
		if img, ok := c.(*ast.Image); ok {
			emis := r.pushInline(b, tpl)
			b = &inlineBuilder{}
			// La position d'un titre ou d'un paragraphe ne vaut que pour le
			// premier morceau : ce qui suit l'image commence ailleurs, et on
			// ne sait pas où sans recompter. Celle d'une tâche est celle de
			// sa case, commune à tous ses morceaux : chacun la porte, pour
			// que toucher l'un ou l'autre bascule la même case, et que les
			// morceaux basculent ensemble. Sans cela, une tâche qui commence
			// par une image (premier morceau vide, donc jamais émis) n'avait
			// plus aucune case cliquable.
			//
			// Un titre qui *commence* par une image (« ## ![logo](…) Titre »)
			// n'a encore rien émis : son premier vrai morceau est celui qui
			// suit, et la position du début du titre lui revient. Sans cela,
			// ce titre disparaissait du plan en saisie, faute de position où
			// sauter. La position désigne la ligne du titre, c'est tout ce
			// qu'il faut au saut.
			if tpl.Kind != KindTask && emis {
				tpl.Source = nil
			}
			r.push(Block{Kind: KindImage, Text: altText(img, r.src), Depth: tpl.Depth, Quote: tpl.Quote})
			continue
		}
		b.node(c, r.src)
	}
	r.pushInline(b, tpl)
}

// pushInline émet le morceau de texte accumulé, et dit s'il l'a fait : un
// morceau vide (avant une image en tête de bloc) n'est pas émis.
func (r *renderer) pushInline(b *inlineBuilder, tpl Block) bool {
	texte := b.text.String()
	if strings.TrimSpace(texte) == "" && len(b.spans) == 0 {
		return false
	}
	tpl.Text = texte
	tpl.Spans = b.spans
	r.push(tpl)
	return true
}

func (r *renderer) push(b Block) { r.out = append(r.out, protegerLaMiseEnPage(b)) }

// protegerLaMiseEnPage tronque les suites de caractères qu'Android ne saurait
// pas couper en lignes.
//
// Tous les blocs passent par ici, y compris les blocs de code et les cellules
// de tableau : un TextField et un Text partagent le même moteur de mise en
// page, et un mot de 60 000 caractères fait tuer l'application dans les deux.
// Le repli « ouvrir en lecture seule » n'aurait donc rien protégé sans cette
// étape.
//
// Les spans du bloc sont abandonnés quand le texte change : leurs bornes ne
// désigneraient plus rien. Perdre un gras sur un bloc qui contenait un pavé
// illisible est un prix qu'on paie volontiers.
func protegerLaMiseEnPage(b Block) Block {
	if court, tronque := ShortenLongWords(b.Text); tronque {
		b.Text = court
		b.Spans = nil
	}
	for i, cellule := range b.Cells {
		if court, tronque := ShortenLongWords(cellule); tronque {
			b.Cells[i] = court
		}
	}
	return b
}

// ProtectLayout applique cette protection à un bloc construit ailleurs.
//
// internal/documents produit ses blocs sans passer par Render, donc sans
// l'entonnoir de push. Sans cette porte, chaque analyseur réécrirait la même
// règle — dont l'abandon des spans, qui n'est pas évident — et la première
// divergence se paierait en appareil tué par un document.
func ProtectLayout(b Block) Block { return protegerLaMiseEnPage(b) }

// --- Parcours en ligne ------------------------------------------------------

// inlineBuilder accumule le texte d'un bloc en tenant à jour sa longueur en
// unités UTF-16.
//
// C'est le point délicat de tout le fichier. goldmark repère ses nœuds par des
// offsets en octets ; les convertir après coup demanderait de retraduire chaque
// borne, avec une occasion de se tromper par borne. En comptant au fil de
// l'écriture, il n'y a jamais d'offset à convertir.
type inlineBuilder struct {
	text     strings.Builder
	n        int
	spans    []Span
	trimNext bool
	// brut est vrai dans un span de code, où `&nbsp;` et `\*` restent tels quels.
	brut bool
}

func (b *inlineBuilder) write(s string) {
	if b.trimNext {
		s = strings.TrimLeft(s, " \t")
		b.trimNext = false
	}
	if s == "" {
		return
	}
	b.text.WriteString(s)
	b.n += len(utf16.Encode([]rune(s)))
}

func (b *inlineBuilder) span(start int, style Style, href string) {
	if start >= b.n {
		return
	}
	// Un lien qu'on ne doit pas ouvrir reste du texte : son libellé est déjà
	// écrit, seul le span disparaît.
	if style == StyleLink && !OpenableLink(href) {
		return
	}
	b.spans = append(b.spans, Span{Start: start, End: b.n, Style: style, Href: href})
}

func (b *inlineBuilder) children(n ast.Node, src []byte) {
	for c := n.FirstChild(); c != nil; c = c.NextSibling() {
		b.node(c, src)
	}
}

func (b *inlineBuilder) node(n ast.Node, src []byte) {
	switch v := n.(type) {
	case *ast.Text:
		// Goldmark garde la source telle quelle dans un Text : `&nbsp;` (que
		// l'éditeur web d'OpenCloud écrit pour une espace insécable) et `\*`
		// ne sont décodés que par son rendu HTML, que nous n'utilisons pas.
		val := v.Segment.Value(src)
		if b.brut {
			b.write(string(val))
		} else {
			b.write(decoderTexte(val))
		}
		// Un retour simple devient un vrai retour à la ligne, plutôt qu'une
		// espace comme le veut CommonMark. Dans un carnet de notes, deux
		// lignes tapées l'une sous l'autre sont deux lignes voulues ; les
		// recoller ferait douter l'utilisateur de ce qu'il a écrit.
		if v.SoftLineBreak() || v.HardLineBreak() {
			b.write("\n")
		}

	case *ast.String:
		b.write(string(v.Value))

	case *ast.CodeSpan:
		start := b.n
		b.brut = true
		b.children(v, src)
		b.brut = false
		b.span(start, StyleCode, "")

	case *ast.Emphasis:
		start := b.n
		b.children(v, src)
		style := StyleItalic
		if v.Level >= 2 {
			style = StyleBold
		}
		b.span(start, style, "")

	case *east.Strikethrough:
		start := b.n
		b.children(v, src)
		b.span(start, StyleStrike, "")

	case *ast.Link:
		start := b.n
		b.children(v, src)
		b.span(start, StyleLink, string(v.Destination))

	case *ast.AutoLink:
		url := string(v.URL(src))
		start := b.n
		b.write(strings.TrimPrefix(url, "mailto:"))
		b.span(start, StyleLink, url)

	case *east.TaskCheckBox:
		// La case elle-même est portée par le bloc ; il reste l'espace qui la
		// suivait dans la source, à ne pas laisser en tête du texte.
		b.trimNext = true

	case *ast.RawHTML:
		// Rien à afficher.

	default:
		b.children(v, src)
	}
}

// --- Utilitaires ------------------------------------------------------------

// taskState lit la case à cocher qui ouvre un élément de liste.
func taskState(n ast.Node) (checked, ok bool) {
	box, is := n.FirstChild().(*east.TaskCheckBox)
	if !is || box == nil {
		return false, false
	}
	return box.IsChecked, true
}

// altText renvoie le texte alternatif d'une image, jamais sa source.
func altText(img *ast.Image, src []byte) string {
	b := &inlineBuilder{}
	b.children(img, src)
	return b.text.String()
}

func codeText(n ast.Node, src []byte) string {
	var sb strings.Builder
	lines := n.Lines()
	for i := 0; i < lines.Len(); i++ {
		seg := lines.At(i)
		sb.Write(seg.Value(src))
	}
	return strings.TrimRight(sb.String(), "\n")
}

package markdown

import (
	"fmt"
	"iter"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"unicode"
)

// Action désigne une opération de mise en forme de la barre d'outils.
//
// Le type est une chaîne pour traverser sans friction la frontière gomobile,
// où les énumérations Go ne se transmettent pas.
type Action string

const (
	ActionBold          Action = "bold"
	ActionItalic        Action = "italic"
	ActionStrikethrough Action = "strikethrough"
	ActionInlineCode    Action = "code"
	ActionLink          Action = "link"

	ActionH1        Action = "h1"
	ActionH2        Action = "h2"
	ActionH3        Action = "h3"
	ActionBullet    Action = "bullet"
	ActionNumbered  Action = "numbered"
	ActionTask      Action = "task"
	ActionQuote     Action = "quote"
	ActionCodeBlock Action = "codeblock"
)

// Actions énumère les opérations disponibles, dans l'ordre où elles ont du
// sens dans une barre d'outils.
func Actions() []Action {
	return []Action{
		ActionBold, ActionItalic, ActionStrikethrough, ActionInlineCode, ActionLink,
		ActionH1, ActionH2, ActionH3,
		ActionBullet, ActionNumbered, ActionTask,
		ActionQuote, ActionCodeBlock,
	}
}

// Apply exécute une action de mise en forme sur un état d'édition.
func Apply(d Doc, action Action) (Doc, error) {
	a := AnalyserNote(d.Text)
	e, err := a.Editer(d.Start, d.End, action)
	if err != nil {
		return d, err
	}
	return Doc{
		Text:  a.texte(0, e.Debut) + e.Texte + a.texte(e.Fin, len(a.units)),
		Start: e.SelDebut,
		End:   e.SelFin,
	}, nil
}

// Editer rend ce que change une action de mise en forme.
//
// Chaque action est une bascule : la réappliquer à un texte qui la porte déjà
// la retire. Ce que le texte porte se lit dans la carte des balises, donc dans
// la même analyse que l'aperçu.
func (a *Analyse) Editer(debut, fin int, action Action) (Edition, error) {
	p, err := a.plan(debut, fin, action)
	if err != nil {
		return Edition{}, err
	}
	return a.edition(p), nil
}

// Actives rend les actions qu'un appui retirerait : leurs boutons sont
// surlignés. Chaque bouton suit le même test qu'Editer, sans calculer ce que
// l'appui changerait : sur toute une grosse note, c'est l'essentiel du temps.
func (a *Analyse) Actives(debut, fin int) []Action {
	debut, fin = assainir(a.units, debut, fin)
	var out []Action
	ajouter := func(action Action, active bool) {
		if active {
			out = append(out, action)
		}
	}

	if debut == fin {
		for _, action := range []Action{ActionBold, ActionItalic, ActionStrikethrough, ActionInlineCode} {
			p, _ := a.plan(debut, fin, action)
			ajouter(action, p.retire)
		}
	} else {
		segs := a.segments(debut, fin, true)
		ajouter(ActionBold, a.enForme(segs, ElementGras))
		ajouter(ActionItalic, a.enForme(segs, ElementItalique))
		ajouter(ActionStrikethrough, a.enForme(segs, ElementBarre))
		ajouter(ActionInlineCode, a.enForme(a.segments(debut, fin, false), ElementCode))
	}
	// Le bouton Lien ne retire jamais rien.
	touchees := a.lireLignes(a.lignesTouchees(debut, fin))
	ajouter(ActionH1, touchees.portent("# "))
	ajouter(ActionH2, touchees.portent("## "))
	ajouter(ActionH3, touchees.portent("### "))
	ajouter(ActionBullet, touchees.portent(bulletPrefix))
	ajouter(ActionNumbered, touchees.portent(numberedPrefix))
	ajouter(ActionTask, touchees.portent(taskPrefix))
	ajouter(ActionQuote, a.citees(a.lignesACiter(debut, fin)))
	bloc, _, _ := a.lignesACoder(debut, fin)
	ajouter(ActionCodeBlock, bloc >= 0)
	return out
}

func (a *Analyse) plan(debut, fin int, action Action) (plan, error) {
	debut, fin = assainir(a.units, debut, fin)
	switch action {
	case ActionBold:
		return a.enLigne(debut, fin, ElementGras, "**"), nil
	case ActionItalic:
		return a.enLigne(debut, fin, ElementItalique, "*"), nil
	case ActionStrikethrough:
		return a.enLigne(debut, fin, ElementBarre, "~~"), nil
	case ActionInlineCode:
		return a.enLigne(debut, fin, ElementCode, "`"), nil
	case ActionLink:
		return a.lien(debut, fin), nil

	case ActionH1:
		return a.parLigne(debut, fin, "# "), nil
	case ActionH2:
		return a.parLigne(debut, fin, "## "), nil
	case ActionH3:
		return a.parLigne(debut, fin, "### "), nil
	case ActionBullet:
		return a.parLigne(debut, fin, bulletPrefix), nil
	case ActionNumbered:
		return a.parLigne(debut, fin, numberedPrefix), nil
	case ActionTask:
		return a.parLigne(debut, fin, taskPrefix), nil
	case ActionQuote:
		return a.citer(debut, fin), nil
	case ActionCodeBlock:
		return a.blocDeCode(debut, fin), nil
	}
	return plan{}, fmt.Errorf("markdown: action inconnue %q", action)
}

// --- Mise en forme en ligne -------------------------------------------------

// segment est la part de la sélection qui tient dans un bloc de texte. Ses
// éléments en ligne sont Elements[premier:dernier].
type segment struct {
	debut, fin       int
	premier, dernier int
}

// estEnLigne dit si un élément met en forme une partie d'un bloc.
func estEnLigne(g GenreElement) bool { return g >= ElementGras && g <= ElementAutolien }

// segments découpe la sélection par bloc de texte : paragraphe, titre,
// cellule. Une paire de marqueurs ne vaut que dans un bloc : une seule autour
// de « - a\n- b » écrirait « - **a\n- b** », qui n'est pas du gras.
//
// Chaque segment exclut les balises de ligne et, si rogner, les blancs de ses
// bords : le Markdown n'ouvre pas un gras suivi d'une espace, et un double
// toucher sélectionne souvent celle qui suit le mot. Un segment vide est omis.
func (a *Analyse) segments(debut, fin int, rogner bool) []segment {
	var out []segment
	el := a.carte.Elements
	for i, e := range el {
		if e.Debut > fin {
			break
		}
		if (e.Genre != ElementParagraphe && e.Genre != ElementTitre && e.Genre != ElementCellule) ||
			e.FinContenu < debut || e.DebutContenu > fin {
			continue
		}
		s := segment{debut: max(debut, e.DebutContenu), fin: min(fin, e.FinContenu), premier: i + 1, dernier: i + 1}
		for s.dernier < len(el) && estEnLigne(el[s.dernier].Genre) {
			s.dernier++
		}
		if debut < fin {
			// Le contenu d'un bloc s'arrête avant les blancs de fin de ligne, que
			// le code en ligne garde.
			for !rogner && e.FinContenu > e.DebutContenu && s.fin < fin && (a.units[s.fin] == ' ' || a.units[s.fin] == '\t') {
				s.fin++
			}
			s = a.rogner(s, rogner)
			if s.debut >= s.fin {
				continue
			}
		}
		out = append(out, s)
	}
	return out
}

// rogner retire des bords du segment les balises de ligne et, si aussiBlancs,
// les blancs.
func (a *Analyse) rogner(s segment, aussiBlancs bool) segment {
	for s.debut < s.fin {
		if aussiBlancs && bordRognable(a.units[s.debut]) {
			s.debut++
		} else if m, ok := a.marqueA(s.debut); ok && dePrefixe(m.Genre) {
			s.debut = min(m.Fin, s.fin)
		} else {
			break
		}
	}
	for s.fin > s.debut {
		if aussiBlancs && bordRognable(a.units[s.fin-1]) {
			s.fin--
		} else if m, ok := a.marqueAvant(s.fin); ok && dePrefixe(m.Genre) {
			s.fin = max(m.Debut, s.debut)
		} else {
			break
		}
	}
	return s
}

// bordRognable dit si une unité se retire d'un bord de sélection : espace,
// saut de ligne, ou espace insécable (U+00A0, et U+202F devant la ponctuation
// française), qui empêche autant qu'une espace l'ouverture d'un gras.
func bordRognable(u uint16) bool {
	switch u {
	case ' ', '\t', '\n', '\r', 0x00A0, 0x202F:
		return true
	}
	return false
}

// coeur retire des bords du segment les marqueurs de mise en forme : ce qui
// reste de « ‹**mot**› » est « mot ».
func (a *Analyse) coeur(s segment) (debut, fin int) {
	debut, fin = s.debut, s.fin
	for {
		m, ok := a.marqueA(debut)
		if !ok || m.Genre != MarqueBord || m.Fin > fin {
			break
		}
		debut = m.Fin
	}
	for {
		m, ok := a.marqueAvant(fin)
		if !ok || m.Genre != MarqueBord || m.Debut < debut {
			break
		}
		fin = m.Debut
	}
	return debut, fin
}

// couvrants rend les éléments de genre g qui contiennent tout [debut, fin).
func (a *Analyse) couvrants(s segment, debut, fin int, g GenreElement) []int {
	var out []int
	for i := s.premier; i < s.dernier; i++ {
		e := a.carte.Elements[i]
		if e.Genre != g || e.Debut > debut || fin > e.Fin {
			continue
		}
		// Un curseur doit être dans le contenu : juste après « **gras** », ce
		// n'est plus du gras.
		if debut == fin && (debut < e.DebutContenu || debut > e.FinContenu) {
			continue
		}
		out = append(out, i)
	}
	return out
}

// enForme dit si tous les segments portent déjà la mise en forme g.
func (a *Analyse) enForme(segs []segment, g GenreElement) bool {
	for _, s := range segs {
		if d, f := a.coeur(s); d >= f || len(a.couvrants(s, d, f, g)) == 0 {
			return false
		}
	}
	return len(segs) > 0
}

// enLigne entoure la sélection d'un marqueur, ou retire la mise en forme g
// qu'elle porte déjà, quel que soit le marqueur qui l'écrit.
func (a *Analyse) enLigne(debut, fin int, g GenreElement, marqueur string) plan {
	if debut == fin {
		return a.enLigneCurseur(debut, g, marqueur)
	}
	segs := a.segments(debut, fin, g != ElementCode)
	if len(segs) == 0 {
		// Des blancs seuls, ou rien qui se mette en forme (bloc de code).
		if !a.blancs(debut, fin) || a.bloque(debut) {
			return sansEffet(debut, fin)
		}
		segs = []segment{{debut: debut, fin: fin}}
	}

	p := plan{retire: a.enForme(segs, g)}
	var selDebut, selFin int
	for k, s := range segs {
		d, f := a.coeur(s)
		deja := a.couvrants(s, d, f, g)
		if d < f && len(deja) > 0 {
			// Déjà en forme : retiré si tous les segments le sont, sinon laissé.
			if p.retire {
				for _, i := range deja {
					for _, m := range a.marquesDe(i, MarqueBord) {
						p.remplacer(m.Debut, m.Fin, "")
					}
				}
			}
		} else {
			d, f = a.entourer(&p, s, g, marqueur)
		}
		if k == 0 {
			selDebut = d
		}
		selFin = f
	}
	p.ranger()
	p.debut, p.fin = p.reporter(selDebut, true), p.reporter(selFin, false)
	return p
}

// entourer pose une paire de marqueurs autour du segment et rend ce qu'elle
// entoure, qui peut être plus large que lui.
func (a *Analyse) entourer(p *plan, s segment, g GenreElement, marqueur string) (debut, fin int) {
	absorbes := a.elargir(&s, g)
	for _, i := range absorbes {
		for _, m := range a.marquesDe(i, MarqueBord) {
			p.remplacer(m.Debut, m.Fin, "")
		}
	}
	ouvrant, fermant := marqueur, marqueur
	if g == ElementCode {
		ouvrant, fermant = a.marqueursCode(s, len(absorbes) > 0)
	}
	p.remplacer(s.debut, s.debut, ouvrant)
	p.remplacer(s.fin, s.fin, fermant)
	return s.debut, s.fin
}

// elargir étend le segment pour que ses marqueurs n'en croisent pas d'autres :
// « **un ‹deux** trois› » se met en italique en entier, faute de quoi aucun
// des deux ne s'afficherait. Un code, une image ou une adresse ne se coupent
// pas du tout.
//
// Les éléments de genre g touchés ou contenus sont absorbés : leurs marqueurs
// sont à retirer, sinon ils fermeraient la nouvelle paire.
func (a *Analyse) elargir(s *segment, g GenreElement) (absorbes []int) {
	for change := true; change; {
		change = false
		absorbes = absorbes[:0]
		englober := func(debut, fin int) {
			if debut < s.debut || fin > s.fin {
				s.debut, s.fin = min(s.debut, debut), max(s.fin, fin)
				change = true
			}
		}
		for i := s.premier; i < s.dernier; i++ {
			e := a.carte.Elements[i]
			if e.Genre == g && e.Debut <= s.fin && s.debut <= e.Fin {
				absorbes = append(absorbes, i)
				englober(e.Debut, e.Fin)
				continue
			}
			if e.Debut >= s.fin || s.debut >= e.Fin {
				continue
			}
			atome := e.Genre == ElementCode || e.Genre == ElementImage || e.Genre == ElementAutolien
			if atome || s.debut < e.DebutContenu || s.fin > e.FinContenu {
				englober(e.Debut, e.Fin)
			}
		}
		for _, pos := range [2]int{s.debut, s.fin} {
			if m, ok := a.marqueContenant(pos); ok {
				englober(m.Debut, m.Fin)
			}
		}
	}
	return absorbes
}

// marqueursCode choisit assez d'accents graves pour que le texte entouré n'en
// contienne pas une suite aussi longue. absorbe : des codes déjà présents
// perdent leurs marqueurs, les leurs ne comptent pas.
func (a *Analyse) marqueursCode(s segment, absorbe bool) (ouvrant, fermant string) {
	texte := a.texte(s.debut, s.fin)
	if absorbe {
		return "`", "`"
	}
	n := 1
	for strings.Contains(texte, strings.Repeat("`", n)) {
		n++
	}
	ouvrant = strings.Repeat("`", n)
	fermant = ouvrant
	// Une espace sépare l'accent du texte de celui du marqueur.
	if strings.HasPrefix(texte, "`") || strings.HasSuffix(texte, "`") {
		ouvrant, fermant = ouvrant+" ", " "+fermant
	}
	return ouvrant, fermant
}

// enLigneCurseur traite un curseur : il retire la mise en forme où il se
// trouve, sinon ouvre une paire vide et se place dedans.
func (a *Analyse) enLigneCurseur(pos int, g GenreElement, marqueur string) plan {
	// Une paire encore vide n'est pas une mise en forme pour l'analyseur :
	// « **‸** » se reconnaît au texte.
	if d, n := a.paireVide(pos, g); n > 0 {
		p := plan{retire: true, debut: pos - n, fin: pos - n}
		p.remplacer(d, d+n, "")
		p.remplacer(2*pos-d-n, 2*pos-d, "")
		return p
	}
	if a.bloque(pos) {
		return sansEffet(pos, pos)
	}
	// Dans les balises de ligne (« ‸- a »), on écrit dans le texte qui suit.
	pos = max(pos, a.finPrefixe(a.lignes[a.ligneDe(pos)]))
	segs := a.segments(pos, pos, true)
	if len(segs) > 0 {
		s := segs[0]
		if dedans := a.couvrants(s, pos, pos, g); len(dedans) > 0 {
			p := plan{retire: true}
			for _, i := range dedans {
				for _, m := range a.marquesDe(i, MarqueBord) {
					p.remplacer(m.Debut, m.Fin, "")
				}
			}
			p.ranger()
			p.debut = p.reporter(pos, true)
			p.fin = p.debut
			return p
		}
		if m, ok := a.marqueContenant(pos); ok {
			// La cible d'un lien, une balise HTML : même chose.
			if m.Genre == MarqueHTML || m.Genre == MarqueReste || (m.Genre == MarqueBord && m.Fin-m.Debut > 3) {
				return sansEffet(pos, pos)
			}
			pos = m.Fin
		}
		for i := s.premier; i < s.dernier; i++ {
			e := a.carte.Elements[i]
			// Collé à la mise en forme demandée, le curseur y entre : une
			// seconde paire juste à côté (« **a****b** ») casserait les deux.
			if e.Genre == g && pos == e.Fin {
				return sansEffet(e.FinContenu, e.FinContenu)
			}
			if e.Genre == g && pos == e.Debut {
				return sansEffet(e.DebutContenu, e.DebutContenu)
			}
			// Dans du code, une image ou une adresse, un marqueur serait lu
			// comme du texte.
			if (e.Genre == ElementCode || e.Genre == ElementImage || e.Genre == ElementAutolien) &&
				e.Debut < pos && pos < e.Fin {
				return sansEffet(pos, pos)
			}
		}
		// Entre deux mots d'un gras, « **a ** b** » fermerait le gras avant
		// la frappe : « _ » l'évite. Au milieu d'un mot, « _ » ne vaut rien.
		if g == ElementItalique && len(a.couvrants(s, pos, pos, ElementGras)) > 0 &&
			!a.lettre(pos-1) && !a.lettre(pos) {
			marqueur = "_"
		}
	}
	p := plan{debut: pos + len(marqueur), fin: pos + len(marqueur)}
	p.remplacer(pos, pos, marqueur+marqueur)
	return p
}

func (a *Analyse) lettre(pos int) bool {
	if pos < 0 || pos >= len(a.units) {
		return false
	}
	u := rune(a.units[pos])
	return unicode.IsLetter(u) || unicode.IsDigit(u) || (u >= 0xD800 && u <= 0xDFFF)
}

// paireVide cherche, autour du curseur, une paire de marqueurs de g qui
// n'entoure rien, éventuellement séparée de lui par d'autres paires vides
// (« **_‸_** »). Rend le début et la longueur du marqueur gauche.
func (a *Analyse) paireVide(pos int, g GenreElement) (debut, longueur int) {
	u := a.units
	gauche, droite := pos, pos
	for gauche > 0 && droite < len(u) && u[gauche-1] == u[droite] {
		c := u[droite]
		n, m := 0, 0
		for gauche-n > 0 && u[gauche-n-1] == c {
			n++
		}
		for droite+m < len(u) && u[droite+m] == c {
			m++
		}
		if n != m {
			break
		}
		gauche, droite = gauche-n, droite+n
		switch {
		case (c == '*' || c == '_') && n <= 3:
			if g == ElementGras && n >= 2 {
				return gauche, 2
			}
			if g == ElementItalique && n != 2 {
				return gauche, 1
			}
		case c == '~' && n == 2:
			if g == ElementBarre {
				return gauche, 2
			}
		case c == '`' && n == 1:
			if g == ElementCode {
				return gauche, 1
			}
		default:
			return 0, 0
		}
	}
	return 0, 0
}

// bloque dit si pos est dans un bloc où un marqueur serait du texte : code,
// filet, ligne de séparation d'un tableau, soulignement d'un titre.
func (a *Analyse) bloque(pos int) bool {
	if m, ok := a.marqueContenant(pos); ok {
		switch m.Genre {
		case MarqueFilet, MarqueTableau, MarqueSouligne:
			return true
		}
	}
	for i, e := range a.carte.Elements {
		if e.Debut > pos {
			break
		}
		if e.Genre == ElementBlocCode && pos <= a.finBloc(i) {
			return true
		}
	}
	return false
}

// lien insère un lien Markdown.
//
// Avec une sélection, celle-ci devient le libellé et le curseur se place dans
// l'URL, qui est ce qu'il reste à saisir. Sans sélection, le curseur se place
// dans le libellé. Une adresse (voir looksLikeURL) devient l'URL, et le
// curseur va dans le libellé. Une sélection à cheval sur plusieurs blocs ne
// garde que le premier : un libellé ne traverse pas un paragraphe.
//
// Dans un lien, rien n'est écrit : un lien ne se place pas dans un autre. Son
// adresse est sélectionnée, prête à être remplacée.
func (a *Analyse) lien(debut, fin int) plan {
	if a.bloque(debut) {
		return sansEffet(debut, fin)
	}
	curseur := debut == fin
	if curseur {
		debut = max(debut, a.finPrefixe(a.lignes[a.ligneDe(debut)]))
		fin = debut
	}
	if segs := a.segments(debut, fin, true); len(segs) > 0 {
		s := segs[0]
		for i := s.premier; i < s.dernier; i++ {
			e := a.carte.Elements[i]
			if e.Debut >= s.fin && (!curseur || e.Debut >= debut) || e.Fin <= s.debut {
				continue
			}
			switch {
			case e.Genre == ElementLien:
				if d, f, ok := a.cible(i); ok {
					return sansEffet(d, f)
				}
				return sansEffet(debut, fin)
			case curseur && (e.Genre == ElementCode || e.Genre == ElementImage):
				return sansEffet(debut, fin)
			case curseur && e.Genre == ElementAutolien:
				s.debut, s.fin = e.Debut, e.Fin
			}
		}
		if !curseur || s.debut < s.fin {
			a.elargir(&s, ElementLien)
		}
		debut, fin = s.debut, s.fin
	} else if !curseur && !a.blancs(debut, fin) {
		return sansEffet(debut, fin)
	}

	p := plan{}
	if debut == fin {
		if m, ok := a.marqueContenant(debut); ok {
			debut = m.Fin
		}
		p.remplacer(debut, debut, "[]()")
		p.debut, p.fin = debut+1, debut+1
		return p
	}
	texte := a.texte(debut, fin)
	nue := texte
	if strings.HasPrefix(nue, "<") && strings.HasSuffix(nue, ">") {
		nue = nue[1 : len(nue)-1]
	}
	if url, ok := looksLikeURL(nue); ok {
		p.remplacer(debut, fin, "[]("+url+")")
		p.debut, p.fin = debut+1, debut+1
		return p
	}
	p.remplacer(debut, debut, "[")
	p.remplacer(fin, fin, "]()")
	p.debut, p.fin = fin+3, fin+3
	return p
}

// cible situe l'adresse d'un lien écrit « [libellé](adresse) ».
func (a *Analyse) cible(i int) (debut, fin int, ok bool) {
	e := a.carte.Elements[i]
	texte := func(o int) uint16 {
		if o < e.Fin {
			return a.units[o]
		}
		return 0
	}
	o := e.FinContenu
	for o < e.Fin && texte(o) != ']' {
		o++
	}
	if texte(o+1) != '(' {
		return 0, 0, false
	}
	debut = o + 2
	for debut < e.Fin-1 && bordRognable(texte(debut)) {
		debut++
	}
	if texte(debut) == '<' {
		debut++
		for fin = debut; fin < e.Fin-1 && texte(fin) != '>'; fin++ {
		}
		return debut, fin, true
	}
	for fin = debut; fin < e.Fin-1 && !bordRognable(texte(fin)); fin++ {
	}
	return debut, fin, true
}

// looksLikeURL dit si s est une adresse web à mettre dans l'URL d'un lien :
// http://, https:// ou www., sans tenir compte de la casse, et sans blanc
// (espaces insécables comprises). Une adresse en www. reçoit https:// : sans
// schéma, le lien serait relatif à la note.
func looksLikeURL(s string) (string, bool) {
	if strings.ContainsAny(s, " \t\n\r\u00a0\u202f") {
		return "", false
	}
	bas := strings.ToLower(s)
	switch {
	case strings.HasPrefix(bas, "http://") && len(s) > len("http://"),
		strings.HasPrefix(bas, "https://") && len(s) > len("https://"):
		return s, true
	case strings.HasPrefix(bas, "www.") && len(s) > len("www."):
		return "https://" + s, true
	}
	return "", false
}

// --- Mise en forme par ligne ------------------------------------------------

const (
	bulletPrefix = "- "
	taskPrefix   = "- [ ] "
	// numberedPrefix est un marqueur interne : la numérotation dépend du rang
	// de la ligne, elle est calculée au moment de l'application.
	numberedPrefix = "\x00numbered"
)

// linePrefixRe reconnaît, sur le texte d'une ligne privé de ses « > », le
// retrait puis un éventuel préfixe de style.
//
// Titre, liste et case à cocher s'excluent : appliquer « liste » à un titre le
// convertit au lieu de produire « - # Titre ». La citation, elle, se combine
// avec eux.
//
// Le texte est lu ici plutôt que dans la carte parce que la bascule doit aussi
// reconnaître ce qui n'en est pas encore une : « 2. b » sous un paragraphe
// n'ouvre pas de liste, mais l'appui suivant doit retirer ce que le premier a
// écrit. Un numéro a au plus neuf chiffres : c'est la règle CommonMark.
var linePrefixRe = regexp.MustCompile(`^([ \t]*)((?:#{1,6}[ \t]+)|(?:[-*+] \[[ xX]\] )|(?:[-*+] )|(?:\d{1,9}[.)] ))?`)

// debutLu borne ce qui est lu d'une ligne pour y chercher un préfixe.
const debutLu = 1000

// splitLine sépare une ligne en indentation, préfixe de style et contenu.
func splitLine(line string) (indent, prefix, rest string) {
	m := linePrefixRe.FindStringSubmatch(line)
	indent, prefix = m[1], m[2]
	return indent, prefix, line[len(indent)+len(prefix):]
}

// memeStyle dit si une ligne qui porte existant a déjà le style voulu. La puce
// (« * », « + ») et l'état de la case ne comptent pas : « - [x] fait » se
// retire avec le bouton Tâche au lieu d'être décoché sans prévenir.
func memeStyle(existant, voulu string) bool {
	switch voulu {
	case taskPrefix:
		return isTaskPrefix(existant)
	case bulletPrefix:
		return len(existant) == 2 && strings.ContainsRune("-*+", rune(existant[0]))
	}
	return strings.TrimRight(existant, " \t") == strings.TrimRight(voulu, " ")
}

func isTaskPrefix(prefix string) bool { return len(prefix) == len(taskPrefix) && prefix[2] == '[' }

// ligneStyle est une ligne vue par la barre d'outils.
type ligneStyle struct {
	lineRange
	base           int // fin du dernier « > » : tout ce qui suit est dans la citation
	retrait, style string
	reste          string // tronqué, ne sert qu'à reconnaître une ligne vide
	souligne       int    // élément titre dont le niveau est donné par la ligne du dessous, ou -1
	ignoree        bool   // dans un bloc de code ou un tableau : un préfixe les casserait
}

// contenu rend la position où commence le texte de la ligne.
func (l ligneStyle) contenu() int {
	n := l.base + len(l.retrait) // préfixes en ASCII : octets = unités
	if l.souligne < 0 {
		n += len(l.style)
	}
	return n
}

func (l ligneStyle) vide() bool { return l.style == "" && l.reste == "" }

// lignesLues sont les lignes de la sélection, étendue aux titres soulignés
// qu'elle touche. Chacune n'est lue qu'au moment où on la demande.
type lignesLues struct {
	a                  *Analyse
	premiere, derniere int
	titres             []int        // les titres soulignés
	soulignes          map[int]int  // ligne → titre souligné
	traits             map[int]bool // lignes de soulignement
	ignorees           map[int]bool // dans un bloc de code ou un tableau
}

func (a *Analyse) lireLignes(premiere, derniere int) lignesLues {
	t := lignesLues{
		a: a, premiere: premiere, derniere: derniere,
		soulignes: map[int]int{}, traits: map[int]bool{}, ignorees: map[int]bool{},
	}
	bas, haut := a.lignes[premiere].start, a.lignes[derniere].end
	for i, e := range a.carte.Elements {
		if e.Debut > haut {
			break
		}
		if e.Fin < bas && e.Genre != ElementBlocCode {
			continue
		}
		switch e.Genre {
		case ElementBlocCode, ElementTableau:
			if e.Genre == ElementBlocCode && e.Info != 0 {
				continue // texte en retrait : souvent un simple alinéa
			}
			for k, f := a.ligneDe(e.Debut), a.ligneDe(a.finBloc(i)); k <= f; k++ {
				t.ignorees[k] = true
			}
		case ElementTitre:
			if !a.souligne(i) {
				continue
			}
			d, f := a.ligneDe(e.Debut), a.ligneDe(e.Fin)
			for k := d; k < f; k++ {
				t.soulignes[k] = i
			}
			t.traits[f] = true
			t.premiere, t.derniere = min(t.premiere, d), max(t.derniere, f)
			t.titres = append(t.titres, i)
		}
	}
	return t
}

// toutes parcourt les lignes, sans celles de soulignement.
func (t lignesLues) toutes(voir func(ligneStyle) bool) {
	a := t.a
	for k := t.premiere; k <= t.derniere; k++ {
		if t.traits[k] {
			continue
		}
		l := ligneStyle{lineRange: a.lignes[k], souligne: -1, ignoree: t.ignorees[k]}
		l.base = a.finCitation(l.lineRange)
		// Le début suffit : un paragraphe d'une seule ligne peut faire toute la note.
		l.retrait, l.style, l.reste = splitLine(a.texte(l.base, min(l.end, l.base+debutLu)))
		if i, ok := t.soulignes[k]; ok {
			l.souligne = i
			if l.style == "" {
				l.style = strings.Repeat("#", a.carte.Elements[i].Info) + " "
			}
		}
		if !voir(l) {
			return
		}
	}
}

// portent dit si toutes les lignes ont déjà ce préfixe de style. Une ligne
// vide ne décide pas de la bascule.
func (t lignesLues) portent(prefixe string) bool {
	if prefixe == numberedPrefix {
		return suiteNumerotee(t.toutes)
	}
	lues, toutes := 0, true
	for l := range t.toutes {
		if l.ignoree || l.vide() {
			continue
		}
		lues++
		if toutes = memeStyle(l.style, prefixe); !toutes {
			break
		}
	}
	return toutes && lues > 0
}

// souligne dit si le niveau du titre i est donné par la ligne du dessous.
//
// Un tiret seul n'en est pas un ici, même si l'analyseur le lit ainsi : c'est
// la puce qu'on vient d'ouvrir sous un paragraphe, encore vide.
func (a *Analyse) souligne(i int) bool {
	m := a.marquesDe(i, MarqueSouligne)
	return len(m) > 0 && a.texte(m[0].Debut, m[0].Fin) != "-"
}

// finBloc rend la fin d'un bloc de code ou d'un tableau. Un bloc resté ouvert
// comprend les lignes vides qui finissent la note : on est en train d'y écrire.
func (a *Analyse) finBloc(i int) int {
	e := a.carte.Elements[i]
	if e.Genre == ElementBlocCode && e.Info == 0 && a.blancs(e.Fin, len(a.units)) &&
		len(a.marquesDe(i, MarqueCloture)) < 2 {
		return len(a.units)
	}
	return e.Fin
}

// finCitation rend la fin du dernier « > » en tête de ligne.
func (a *Analyse) finCitation(l lineRange) int {
	fin := l.start
	for k := a.marqueDepuis(l.start); k < len(a.carte.Marques); k++ {
		m := a.carte.Marques[k]
		if m.Debut >= l.end || !dePrefixe(m.Genre) {
			break
		}
		if m.Genre == MarqueCitation {
			fin = m.Fin
		}
	}
	return fin
}

// parLigne applique ou retire un préfixe de style aux lignes touchées par la
// sélection.
//
// Si toutes les lignes le portent déjà, l'action le retire. Sinon elle
// l'applique partout, à la place du style existant.
func (a *Analyse) parLigne(debut, fin int, prefixe string) plan {
	premiere, derniere := a.lignesTouchees(debut, fin)
	touchees := a.lireLignes(premiere, derniere)
	lignes := slices.Collect(touchees.toutes)
	retire := touchees.portent(prefixe)

	// Une liste numérotée reprend celle qui la précède immédiatement, au même
	// retrait : numéroter la ligne qui suit « 3. c » donne « 4. ».
	numero, delimiteur := 1, byte('.')
	if k := a.ligneDe(lignes[0].start); prefixe == numberedPrefix && !retire && k > 0 {
		avant := a.lignes[k-1]
		base := a.finCitation(avant)
		retrait, style, _ := splitLine(a.texte(base, avant.end))
		if n, d, ok := parseNumbered(style); ok &&
			a.texte(avant.start, base)+retrait == a.texte(lignes[0].start, lignes[0].base)+lignes[0].retrait {
			numero, delimiteur = n+1, d
		}
	}

	p := plan{retire: retire}
	touche := false
	for _, l := range lignes {
		if l.ignoree {
			continue
		}
		touche = true
		voulu := ""
		if !retire {
			voulu = prefixe
			if prefixe == numberedPrefix {
				voulu = fmt.Sprintf("%d%c ", numero, delimiteur)
				numero++
			}
		}
		if d := l.base + len(l.retrait); a.texte(d, l.contenu()) != voulu {
			p.remplacer(d, l.contenu(), voulu)
		}
		// Dièses de fermeture (« # Titre # ») : ils n'ont plus de sens dès que
		// le style change.
		if k := a.marqueDepuis(l.end - 1); l.end > l.contenu() && k < len(a.carte.Marques) {
			if m := a.carte.Marques[k]; m.Genre == MarqueTitre && m.Debut > l.contenu() && m.Debut < l.end {
				p.remplacer(m.Debut, l.end, "")
			}
		}
	}
	if !touche {
		return sansEffet(debut, fin)
	}
	// Le soulignement d'un titre part avec son saut de ligne.
	for _, i := range touchees.titres {
		for _, m := range a.marquesDe(i, MarqueSouligne) {
			trait := a.lignes[a.ligneDe(m.Debut)]
			p.remplacer(trait.start-1, trait.end, "")
		}
	}
	p.ranger()
	a.selectionLignes(&p, debut, fin, lignes)
	return p
}

// selectionLignes reporte la sélection après une mise en forme par ligne.
//
// Une borne de sélection posée au début d'une ligne y reste, pour que les
// lignes entières restent sélectionnées. Toute autre position dans l'en-tête
// va au début du texte : elle atterrirait sinon dans les balises.
func (a *Analyse) selectionLignes(p *plan, debut, fin int, lignes []ligneStyle) {
	reporter := func(pos int) int {
		for _, l := range lignes {
			if l.ignoree || pos < l.start || pos > l.end {
				continue
			}
			if pos == l.start && debut != fin {
				return p.reporter(pos, false)
			}
			return p.reporter(max(pos, l.contenu()), true)
		}
		return p.reporter(pos, false)
	}
	p.debut, p.fin = reporter(debut), reporter(fin)
}

// suiteNumerotee dit si les lignes sont déjà une suite numérotée, quel que
// soit son premier numéro : « 4. », « 5. » se retire comme « 1. », « 2. ».
//
// Le rang compte les lignes vides, comme la numérotation à l'application :
// défaire doit reconnaître exactement ce que le bouton a écrit. Le délimiteur
// reste le même d'un bout à l'autre, en changer ouvre une autre liste.
func suiteNumerotee(lignes iter.Seq[ligneStyle]) bool {
	base, delim, lus, rang := 0, byte(0), 0, -1
	for l := range lignes {
		if l.ignoree {
			continue
		}
		rang++
		if l.vide() {
			continue
		}
		n, d, ok := parseNumbered(l.style)
		if !ok {
			return false
		}
		if lus == 0 {
			base, delim = n-rang, d
		} else if n != base+rang || d != delim {
			return false
		}
		lus++
	}
	return lus > 0
}

// lignesACiter rend la première et la dernière ligne que le bouton Citation
// touche : un bloc de code, un tableau ou un titre souligné se cite en entier.
func (a *Analyse) lignesACiter(debut, fin int) (premiere, derniere int) {
	premiere, derniere = a.lignesTouchees(debut, fin)
	bas, haut := a.lignes[premiere].start, a.lignes[derniere].end
	for i, e := range a.carte.Elements {
		if e.Debut > haut {
			break
		}
		if (e.Fin >= bas || e.Genre == ElementBlocCode && a.finBloc(i) >= bas) && (e.Genre == ElementBlocCode && e.Info == 0 || e.Genre == ElementTableau ||
			e.Genre == ElementTitre && a.souligne(i)) {
			premiere, derniere = min(premiere, a.ligneDe(e.Debut)), max(derniere, a.ligneDe(a.finBloc(i)))
		}
	}
	return premiere, derniere
}

// chevron rend le premier « > » de la ligne.
func (a *Analyse) chevron(l lineRange) (Marque, bool) {
	for k := a.marqueDepuis(l.start); k < len(a.carte.Marques); k++ {
		m := a.carte.Marques[k]
		if m.Debut >= l.end || !dePrefixe(m.Genre) {
			break
		}
		if m.Genre == MarqueCitation {
			return m, true
		}
	}
	return Marque{}, false
}

// citees dit si les lignes sont déjà toutes en citation, les vides mises à part.
func (a *Analyse) citees(premiere, derniere int) bool {
	n := 0
	for k := premiere; k <= derniere; k++ {
		l := a.lignes[k]
		if _, ok := a.chevron(l); ok {
			n++
		} else if !a.blancs(l.start, l.end) {
			return false
		}
	}
	return n > 0
}

// citer met les lignes touchées en citation, ou les en sort si elles y sont.
//
// La citation se combine avec les autres styles : « - a » devient « > - a ».
// Le « > » se place au retrait le plus petit des lignes, pour qu'une liste
// garde ses niveaux.
func (a *Analyse) citer(debut, fin int) plan {
	premiere, derniere := a.lignesACiter(debut, fin)

	retrait := -1
	for k := premiere; k <= derniere; k++ {
		l := a.lignes[k]
		if a.blancs(l.start, l.end) && premiere != derniere {
			continue
		}
		n := 0
		for l.start+n < l.end && (a.units[l.start+n] == ' ' || a.units[l.start+n] == '\t') {
			n++
		}
		if retrait < 0 || n < retrait {
			retrait = n
		}
	}
	if retrait > 3 && !a.dansListe(a.lignes[premiere].start) {
		retrait = 0 // au-delà, « > » serait lu comme du code en retrait
	}
	p := plan{retire: a.citees(premiere, derniere)}
	lignes := make([]ligneStyle, 0, derniere-premiere+1)
	for k := premiere; k <= derniere; k++ {
		l := ligneStyle{lineRange: a.lignes[k], souligne: -1}
		if p.retire {
			l.base = l.start
			if m, ok := a.chevron(l.lineRange); ok {
				p.remplacer(m.Debut, m.Fin, "")
				l.base = m.Fin
			}
		} else {
			l.base = min(l.start+max(retrait, 0), l.end)
			p.remplacer(l.base, l.base, "> ")
		}
		lignes = append(lignes, l)
	}
	a.selectionLignes(&p, debut, fin, lignes)
	return p
}

// parseNumbered lit un préfixe de liste numérotée tel que [splitLine] le
// découpe — « 12. » ou « 12) », espace compris.
func parseNumbered(prefix string) (n int, delim byte, ok bool) {
	if len(prefix) < 3 || prefix[len(prefix)-1] != ' ' {
		return 0, 0, false
	}
	delim = prefix[len(prefix)-2]
	if delim != '.' && delim != ')' {
		return 0, 0, false
	}
	n, err := strconv.Atoi(prefix[:len(prefix)-2])
	if err != nil || n < 0 {
		return 0, 0, false
	}
	return n, delim, true
}

// --- Bloc de code -----------------------------------------------------------

// lignesACoder rend les lignes que le bouton Bloc de code entourerait, ou, dans
// bloc, l'élément qui contient déjà toute la sélection (-1 sinon).
func (a *Analyse) lignesACoder(debut, fin int) (bloc, premiere, derniere int) {
	premiere, derniere = a.lignesTouchees(debut, fin)
	bas, haut := a.lignes[premiere].start, a.lignes[derniere].end
	for i, e := range a.carte.Elements {
		if e.Debut > haut {
			break
		}
		if e.Genre != ElementBlocCode && e.Genre != ElementTableau || a.finBloc(i) < bas {
			continue
		}
		d, f := a.ligneDe(e.Debut), a.ligneDe(a.finBloc(i))
		if e.Genre == ElementBlocCode && d <= premiere && derniere <= f {
			return i, premiere, derniere
		}
		// Un bloc ou un tableau pris en partie l'est en entier.
		premiere, derniere = min(premiere, d), max(derniere, f)
	}
	return -1, premiere, derniere
}

// blocDeCode entoure les lignes sélectionnées d'une paire de délimiteurs, ou
// défait le bloc de code qui contient la sélection.
func (a *Analyse) blocDeCode(debut, fin int) plan {
	bloc, premiere, derniere := a.lignesACoder(debut, fin)
	if bloc >= 0 {
		return a.defaireBloc(bloc, debut, fin)
	}

	// longueur est celle des délimiteurs à écrire : plus longs que ceux que
	// contient déjà le texte, qui sinon fermeraient le bloc.
	longueur := 3
	for k := premiere; k <= derniere; k++ {
		texte := strings.TrimLeft(a.texte(a.finCitation(a.lignes[k]), a.lignes[k].end), " \t")
		if n := len(texte) - len(strings.TrimLeft(texte, "`")); n >= longueur {
			longueur = n + 1
		}
	}

	// Le délimiteur reprend les « > » et le retrait de la première ligne, si
	// toutes les partagent : à la marge, il sortirait de la citation ou de
	// l'élément de liste.
	entete := a.enteteCommun(premiere, derniere)
	delimiteur := entete + strings.Repeat("`", longueur)

	p := plan{}
	p.remplacer(a.lignes[premiere].start, a.lignes[premiere].start, delimiteur+"\n")
	p.remplacer(a.lignes[derniere].end, a.lignes[derniere].end, "\n"+delimiteur)
	p.debut, p.fin = p.reporter(debut, true), p.reporter(fin, false)
	if debut == fin {
		p.fin = p.debut
	}
	return p
}

// enteteCommun rend le début que partagent les lignes non vides : « > » et
// retrait. Vide si un retrait de quatre colonnes hors d'une liste ferait lire
// le délimiteur comme du texte.
func (a *Analyse) enteteCommun(premiere, derniere int) string {
	entete, lu, horsCitation := "", false, false
	for k := premiere; k <= derniere; k++ {
		l := a.lignes[k]
		if a.blancs(l.start, l.end) {
			horsCitation = true
			continue
		}
		base := a.finCitation(l)
		retrait, _, _ := splitLine(a.texte(base, l.end))
		ici := a.texte(l.start, base) + retrait
		if strings.Trim(ici, "> \t") != "" { // « - > a » : la puce est sur la ligne
			ici = ""
		}
		if !lu {
			entete, lu = ici, true
		}
		for !strings.HasPrefix(ici, entete) {
			entete = entete[:len(entete)-1]
		}
	}
	if horsCitation && strings.Contains(entete, ">") {
		return ""
	}
	bout := entete[strings.LastIndexByte(entete, '>')+1:]
	if len(bout) > 3 || strings.Contains(bout, "\t") {
		if a.dansListe(a.lignes[premiere].start) {
			return entete
		}
		return entete[:len(entete)-len(bout)]
	}
	return entete
}

// dansListe dit si la ligne qui commence en debut prolonge un élément de liste.
func (a *Analyse) dansListe(debut int) bool {
	for _, e := range a.carte.Elements {
		if e.Debut >= debut {
			break
		}
		if (e.Genre == ElementPuce || e.Genre == ElementNumero || e.Genre == ElementTache) && debut < e.Fin {
			return true
		}
	}
	return false
}

// defaireBloc retire les délimiteurs d'un bloc de code, ou le retrait de
// quatre colonnes qui en tient lieu.
func (a *Analyse) defaireBloc(i, debut, fin int) plan {
	e := a.carte.Elements[i]
	p := plan{retire: true}
	d, f := a.ligneDe(e.Debut), a.ligneDe(e.Fin)
	if e.Info != 0 {
		for k := d; k <= f; k++ {
			l := a.lignes[k]
			bout := a.finPrefixe(l)
			o := bout
			for n := 0; n < 4 && o > l.start && (a.units[o-1] == ' ' || a.units[o-1] == '\t'); n++ {
				o--
				if a.units[o] == '\t' {
					break
				}
			}
			p.remplacer(o, bout, "")
		}
	} else {
		for _, m := range a.marquesDe(i, MarqueCloture) {
			k := a.ligneDe(m.Debut)
			l := a.lignes[k]
			switch {
			case m.Debut > e.Debut && k > 0:
				// Délimiteur du bas : sa ligne part, avec le saut qui la précède.
				p.remplacer(l.start-1, l.end, "")
			case k == len(a.lignes)-1:
				p.remplacer(m.Debut, l.end, "")
			case a.finCitation(l) == m.Debut || a.blancs(a.finCitation(l), m.Debut):
				p.remplacer(l.start, a.lignes[k+1].start, "")
			default:
				// « - ```  » : la puce reste, le code vient à la place du
				// délimiteur.
				p.remplacer(m.Debut, min(a.finPrefixe(a.lignes[k+1]), a.lignes[k+1].end), "")
			}
		}
		// Un bloc vide : les deux remplacements se toucheraient.
		if r := p.remplacements; len(r) == 2 && r[1].debut < r[0].fin {
			p.remplacements = []remplacement{{r[0].debut, r[1].fin, ""}}
		}
	}
	p.ranger()
	p.debut, p.fin = p.reporter(debut, false), p.reporter(fin, false)
	return p
}

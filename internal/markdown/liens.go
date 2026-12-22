package markdown

import (
	"net/url"
	"strings"

	"github.com/yuin/goldmark/ast"
)

// schemasRefuses désignent une ressource de l'appareil plutôt qu'une adresse.
//
// file: ouvrirait un fichier du téléphone, content: la donnée qu'une autre
// application expose : ni l'un ni l'autre n'a de sens dans une note venue
// d'un serveur, et c'est exactement ce qu'un lien piégé viserait.
var schemasRefuses = map[string]bool{
	"file":    true,
	"content": true,
}

// OpenableLink indique si une destination de lien mérite d'être cliquable.
//
// Une note peut venir d'un espace partagé, et chaque lien est alors choisi par
// quelqu'un d'autre. Sont écartés les schémas de ressource locale, et toute
// destination sans schéma — lien relatif, ancre, « //hôte » — qu'Android ne
// saurait de toute façon pas ouvrir. Une destination illisible est refusée
// plutôt que devinée : Android pourrait la lire autrement que Go.
//
// Ce qui reste n'est pas ouvert d'office : l'aperçu montre la destination
// réelle et demande confirmation. Cette fonction ne tranche que ce qui ne doit
// jamais l'être.
func OpenableLink(href string) bool {
	u, err := url.Parse(strings.TrimSpace(href))
	if err != nil || u.Scheme == "" {
		return false
	}
	return !schemasRefuses[strings.ToLower(u.Scheme)]
}

// LienA rend l'adresse du lien ou de l'adresse automatique que touche pos
// (unités UTF-16, bords compris), ou "" s'il n'y en a pas ou si OpenableLink
// la refuse. L'éditeur la propose à l'ouverture, après confirmation.
//
// La carte ne garde pas les adresses : le lien touché est relu seul, avec les
// définitions de la note pour ceux qui s'y réfèrent (« [texte][ref] »).
func (a *Analyse) LienA(pos int) string {
	trouve := -1
	for i, e := range a.carte.Elements {
		if e.Debut > pos {
			break
		}
		if (e.Genre == ElementLien || e.Genre == ElementAutolien) && pos <= e.Fin {
			trouve = i
		}
	}
	if trouve < 0 {
		return ""
	}
	e := a.carte.Elements[trouve]
	var source strings.Builder
	source.WriteString(a.texte(e.Debut, e.Fin))
	if e.Genre == ElementLien {
		source.WriteString("\n")
		for _, m := range a.carte.Marques {
			if m.Genre == MarqueReste {
				source.WriteString("\n" + a.texte(m.Debut, m.Fin))
			}
		}
	}

	src := []byte(source.String())
	adresse := ""
	_ = ast.Walk(analyser(src), func(n ast.Node, entre bool) (ast.WalkStatus, error) {
		switch l := n.(type) {
		case *ast.Link:
			adresse = string(l.Destination)
		case *ast.AutoLink:
			adresse = string(l.URL(src))
		default:
			return ast.WalkContinue, nil
		}
		return ast.WalkStop, nil
	})
	if !OpenableLink(adresse) {
		return ""
	}
	return adresse
}

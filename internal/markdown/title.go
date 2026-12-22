package markdown

import (
	"regexp"
	"strings"
)

// titlePrefixRe reconnaît ce qui précède le texte d'une ligne : retrait, puis
// titre, puce, case, numéro ou citation.
var titlePrefixRe = regexp.MustCompile(`^[ \t]*((?:#{1,6} )|(?:[-*+] \[[ xX]\] )|(?:[-*+] )|(?:\d{1,9}[.)] )|(?:> ))?`)

const fence = "```"

// Title extrait un titre lisible d'une note.
//
// Le premier titre de niveau 1 fait foi ; à défaut, la première ligne non vide
// débarrassée de son préfixe de style. Le contenu des blocs de code est
// ignoré : un commentaire « # TODO » dans un extrait de shell ne doit pas
// devenir le titre de la note.
//
// Renvoie une chaîne vide si la note ne contient rien d'exploitable ; c'est à
// l'appelant de retomber sur le nom du fichier.
func Title(text string) string {
	var fallback string
	inFence := false

	for _, raw := range strings.Split(text, "\n") {
		line := strings.TrimRight(raw, " \t\r")
		trimmed := strings.TrimSpace(line)

		if strings.HasPrefix(trimmed, fence) {
			inFence = !inFence
			continue
		}
		if inFence || trimmed == "" {
			continue
		}

		prefix := titlePrefixRe.FindStringSubmatch(line)[1]
		rest := strings.TrimSpace(titlePrefixRe.ReplaceAllString(line, ""))
		if rest == "" {
			continue
		}
		if prefix == "# " {
			return rest
		}
		if fallback == "" {
			fallback = rest
		}
	}
	return fallback
}

// PlainTitle extrait un titre d'un fichier qui n'est pas du Markdown.
//
// La première ligne non vide, telle quelle : aucun préfixe n'est retiré, parce
// qu'aucun n'a de sens à retirer. Dans un .txt, « - courses » est une ligne qui
// commence par un tiret, pas une puce.
func PlainTitle(text string) string {
	for _, raw := range strings.Split(text, "\n") {
		if line := strings.TrimSpace(raw); line != "" {
			return line
		}
	}
	return ""
}

package opencloud

import (
	"context"
	"encoding/xml"
	"errors"
	"fmt"
	"strconv"
	"strings"
)

// DefaultSearchLimit borne le nombre de résultats demandés au service de
// recherche.
//
// Le serveur honore la valeur telle quelle — mesuré : limit=1 renvoie une
// ressource, limit=5 en renvoie cinq. Aucun plafond serveur n'a été observé,
// mais l'arbre de mesure était petit : la borne est donc posée ici, pour que
// la réponse reste d'une taille prévisible sur un espace inconnu.
const DefaultSearchLimit = 5000

// ErrSearchUnavailable signale que le service de recherche n'a pas répondu.
//
// Ce n'est pas une panne : le service peut être désactivé au déploiement
// (OC_EXCLUDE_RUN_SERVICES), et un serveur plus ancien ne l'expose pas du
// tout. L'appelant doit se rabattre sur un parcours PROPFIND, jamais échouer
// là-dessus.
var ErrSearchUnavailable = errors.New("opencloud: service de recherche indisponible")

// searchBody demande au service de recherche les ressources qui répondent au
// motif KQL, avec les mêmes propriétés qu'un PROPFIND.
//
// Les propriétés demandées sont volontairement identiques à celles de
// propfindBody : la réponse est un multistatus ordinaire, que parseMultistatus
// lit sans savoir d'où elle vient.
const searchBody = `<?xml version="1.0" encoding="utf-8"?>
<oc:search-files xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">
  <d:prop>
    <d:getlastmodified/>
    <d:getcontentlength/>
    <d:getcontenttype/>
    <d:getetag/>
    <d:resourcetype/>
    <oc:fileid/>
    <oc:permissions/>
  </d:prop>
  <oc:search>
    <oc:pattern>%s</oc:pattern>
    <oc:limit>%d</oc:limit>
  </oc:search>
</oc:search-files>`

// SearchQuery restreint ce que SearchAll demande au serveur.
//
// La valeur zéro demande tout l'espace, comme avant : motif « * », sans
// filtre.
//
// Pas de portée : le critère KQL `scope:<fileid>` existe, mais le serveur ne
// l'applique **qu'après** la limite — mesuré le 28/11/2026, `* scope:` sur un
// dossier de 13 fichiers avec une limite de 6 ne renvoie rien. Il ne protège
// donc pas d'un espace rempli de photos, et fausse le total annoncé. Le tri
// par dossier reste à la charge de l'appelant.
type SearchQuery struct {
	// Limit borne le nombre de réponses ; zéro ou moins vaut
	// DefaultSearchLimit.
	Limit int
	// Extensions ne garde que les fichiers dont le nom finit par l'une
	// d'elles (« .md », en minuscules, point compris). Vide : tous les
	// fichiers.
	Extensions []string
	// Folders ajoute les dossiers aux fichiers retenus par Extensions. Sans
	// Extensions, les dossiers reviennent de toute façon.
	Folders bool
}

// pattern rédige le motif KQL de la requête.
//
// Formes mesurées sur un vrai serveur le 28/11/2026, toutes appliquées avant
// la limite :
//   - `name:*.md` compare la fin du nom sans tenir compte de la casse
//     (« MAJ.MD » trouvé, « point.md.png » écarté) ; `ext:md` ne trouve rien ;
//   - `mediatype:folder` donne les dossiers, vides compris ;
//   - le OU de dix-sept extensions et des dossiers passe.
func (q SearchQuery) pattern() string {
	termes := make([]string, 0, len(q.Extensions)+1)
	for _, ext := range q.Extensions {
		termes = append(termes, "name:*"+ext)
	}
	if len(termes) > 0 && q.Folders {
		termes = append(termes, "mediatype:folder")
	}
	switch len(termes) {
	case 0:
		return "*"
	case 1:
		return termes[0]
	default:
		return "(" + strings.Join(termes, " OR ") + ")"
	}
}

// SearchResult est la réponse du service de recherche.
type SearchResult struct {
	Resources []Resource
	// Total est le nombre de ressources qui répondaient au motif, tel que
	// le serveur l'annonce dans `Content-Range: rows 0-2/17`, racine de
	// l'espace comprise ; -1 si l'en-tête manque ou ne se lit pas.
	Total int
	// Truncated dit que la limite a coupé la réponse : le serveur annonce
	// plus de ressources qu'il n'en a envoyé, ou, sans total annoncé, la
	// réponse atteint la limite. Une liste tronquée n'est pas un inventaire.
	Truncated bool
}

// SearchAll énumère en une seule requête les ressources de l'espace qui
// répondent à q.
//
// # Pourquoi ça existe
//
// Le serveur refuse PROPFIND Depth: infinity — mesuré sur les six points
// d'entrée WebDAV, HTTP 400 partout. C'est un réglage de déploiement
// (OCDAV_ALLOW_PROPFIND_DEPTH_INFINITY, faux par défaut), donc rien sur quoi
// un client puisse compter. Énumérer un arbre demandait jusqu'ici une requête
// par dossier ; le service de recherche le fait en une.
//
// # Quatre pièges, tous constatés
//
//   - **Le chemin de l'URL est ignoré.** Un REPORT envoyé sur un sous-dossier
//     renvoie exactement les mêmes résultats que sur la racine, et le
//     critère `scope:` ne filtre qu'après la limite (voir SearchQuery).
//
//   - **La limite tronque en silence.** Sans filtre, un espace rempli de
//     photos épuisait les 5000 places avant les notes. Le total annoncé par
//     Content-Range permet de le savoir (voir SearchResult).
//
//   - **L'index retarde d'environ une seconde et demie.** Une note écrite est
//     visible immédiatement en PROPFIND, mais n'apparaît ici qu'après ~1,3 s.
//     Une liste construite sur ce seul résultat ferait disparaître la note que
//     l'utilisateur vient d'écrire : ce qui est connu localement doit primer.
//
//   - **La racine de l'espace figure dans les résultats**, avec un chemin
//     vide. Elle est écartée ici : ce n'est pas une ressource de l'arbre.
func (s *Space) SearchAll(ctx context.Context, q SearchQuery) (SearchResult, error) {
	limit := q.Limit
	if limit <= 0 {
		limit = DefaultSearchLimit
	}

	u := *s.davBase
	var motif strings.Builder
	_ = xml.EscapeText(&motif, []byte(q.pattern()))
	body := []byte(fmt.Sprintf(searchBody, motif.String(), limit))

	data, headers, err := s.c.do(ctx, "REPORT", &u, body, map[string]string{
		"Content-Type": "application/xml",
	})
	if err != nil {
		// Une panne de transport reste une panne de transport : se rabattre
		// sur un parcours PROPFIND ne ferait qu'échouer une seconde fois, plus
		// lentement.
		if errors.Is(err, ErrOffline) {
			return SearchResult{}, err
		}
		return SearchResult{}, fmt.Errorf("%w: %v", ErrSearchUnavailable, err)
	}

	all, err := parseMultistatus(data, s.davBase.Path)
	if err != nil {
		return SearchResult{}, fmt.Errorf("%w: %v", ErrSearchUnavailable, err)
	}

	// Compté avant d'écarter la racine : le total du serveur la compte aussi.
	recues := len(all)
	total := totalAnnonce(headers.Get("Content-Range"))
	out := all[:0]
	for _, r := range all {
		if r.Path == "" {
			continue
		}
		out = append(out, r)
	}
	return SearchResult{
		Resources: out,
		Total:     total,
		Truncated: total > recues || (total < 0 && recues >= limit),
	}, nil
}

// totalAnnonce lit le total de `Content-Range: rows 0-2/17`, ou -1.
func totalAnnonce(valeur string) int {
	i := strings.LastIndexByte(valeur, '/')
	if i < 0 || !strings.HasPrefix(strings.TrimSpace(valeur), "rows") {
		return -1
	}
	n, err := strconv.Atoi(strings.TrimSpace(valeur[i+1:]))
	if err != nil || n < 0 {
		return -1
	}
	return n
}

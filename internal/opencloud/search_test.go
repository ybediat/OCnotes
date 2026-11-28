package opencloud

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"strings"
	"testing"
)

// reponseRecherche imite la réponse du service de recherche : un multistatus
// ordinaire, la racine de l'espace comprise, et le total dans Content-Range
// sous la forme constatée le 28/11/2026 (`rows 0-2/17`).
func reponseRecherche(t *testing.T, chemins []string, contentRange string) (http.HandlerFunc, *string) {
	t.Helper()
	var corps string
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "REPORT" {
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		b, _ := io.ReadAll(r.Body)
		corps = string(b)
		var rep strings.Builder
		for _, c := range chemins {
			fmt.Fprintf(&rep, `<d:response><d:href>/dav/spaces/%s/%s</d:href><d:propstat><d:prop>`+
				`<oc:fileid>x</oc:fileid><d:resourcetype></d:resourcetype></d:prop>`+
				`<d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>`, spaceID, c)
		}
		if contentRange != "" {
			w.Header().Set("Content-Range", contentRange)
		}
		w.Header().Set("Content-Type", "application/xml; charset=utf-8")
		w.WriteHeader(http.StatusMultiStatus)
		fmt.Fprintf(w, `<d:multistatus xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">%s</d:multistatus>`, rep.String())
	}, &corps
}

func TestSearchQueryMotif(t *testing.T) {
	cas := []struct {
		q    SearchQuery
		want string
	}{
		{SearchQuery{}, "*"},
		{SearchQuery{Folders: true}, "*"},
		{SearchQuery{Extensions: []string{".md"}}, "name:*.md"},
		{SearchQuery{Extensions: []string{".md", ".txt"}, Folders: true}, "(name:*.md OR name:*.txt OR mediatype:folder)"},
	}
	for _, c := range cas {
		if got := c.q.pattern(); got != c.want {
			t.Errorf("%+v : motif %q, attendu %q", c.q, got, c.want)
		}
	}
}

// Le motif part dans le corps XML : il doit y arriver tel quel, échappé, avec
// la limite demandée.
func TestSearchAllEnvoieLeMotifEtLaLimite(t *testing.T) {
	handler, corps := reponseRecherche(t, []string{"", "Notes/a.md"}, "rows 0-1/2")
	sp, _ := newTestSpace(t, handler)

	_, err := sp.SearchAll(context.Background(), SearchQuery{Limit: 7, Extensions: []string{".md"}, Folders: true})
	if err != nil {
		t.Fatalf("SearchAll: %v", err)
	}
	if !strings.Contains(*corps, "<oc:pattern>(name:*.md OR mediatype:folder)</oc:pattern>") {
		t.Errorf("motif absent du corps : %s", *corps)
	}
	if !strings.Contains(*corps, "<oc:limit>7</oc:limit>") {
		t.Errorf("limite absente du corps : %s", *corps)
	}
}

// Le total annoncé décide de la troncature ; la racine de l'espace, comptée
// par le serveur, l'est aussi de ce côté-ci avant d'être écartée.
func TestSearchAllDetecteUneReponseTronquee(t *testing.T) {
	cas := []struct {
		nom          string
		contentRange string
		limite       int
		tronque      bool
		total        int
	}{
		{"complète", "rows 0-2/3", 10, false, 3},
		{"coupée par la limite", "rows 0-2/17", 3, true, 17},
		{"sans en-tête, sous la limite", "", 10, false, -1},
		{"sans en-tête, à la limite", "", 3, true, -1},
		{"en-tête illisible", "bytes 0-2/x", 10, false, -1},
	}
	for _, c := range cas {
		t.Run(c.nom, func(t *testing.T) {
			handler, _ := reponseRecherche(t, []string{"", "Notes/a.md", "Notes/b.md"}, c.contentRange)
			sp, _ := newTestSpace(t, handler)

			res, err := sp.SearchAll(context.Background(), SearchQuery{Limit: c.limite})
			if err != nil {
				t.Fatalf("SearchAll: %v", err)
			}
			if res.Truncated != c.tronque {
				t.Errorf("Truncated = %v, attendu %v", res.Truncated, c.tronque)
			}
			if res.Total != c.total {
				t.Errorf("Total = %d, attendu %d", res.Total, c.total)
			}
			if len(res.Resources) != 2 {
				t.Errorf("%d ressources, attendu 2 (racine écartée)", len(res.Resources))
			}
		})
	}
}

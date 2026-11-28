package notes

import (
	"context"
	"errors"
	"strings"
	"testing"

	"github.com/ybediat/OpenNote/internal/opencloud"
)

// chercheur enveloppe le backend en mémoire pour lui ajouter la capacité de
// recherche, en imitant les trois comportements constatés sur le vrai serveur :
// la racine de l'espace figure dans les résultats, le chemin interrogé est
// ignoré, et le service peut refuser de répondre.
//
// Il garde la dernière requête reçue, et peut répondre « tronqué » comme le
// vrai serveur quand sa limite coupe la réponse.
type chercheur struct {
	*fakeBackend
	echec    error
	appels   int
	tronque  bool
	derniere opencloud.SearchQuery
	// annonce, quand il est positif, est le total que le serveur dit avoir :
	// une requête dont la limite est en dessous revient tronquée. plafond
	// imite un serveur qui borne lui-même sa limite.
	annonce int
	plafond int
}

func (c *chercheur) SearchAll(ctx context.Context, q opencloud.SearchQuery) (opencloud.SearchResult, error) {
	c.appels++
	c.derniere = q
	if c.echec != nil {
		return opencloud.SearchResult{}, c.echec
	}
	out, err := c.toutes()
	if c.annonce > 0 {
		limite := q.Limit
		if c.plafond > 0 && (limite <= 0 || limite > c.plafond) {
			limite = c.plafond
		}
		return opencloud.SearchResult{Resources: out, Total: c.annonce, Truncated: limite < c.annonce}, err
	}
	return opencloud.SearchResult{Resources: out, Total: -1, Truncated: c.tronque}, err
}

func (c *chercheur) toutes() ([]opencloud.Resource, error) {

	out := []opencloud.Resource{{Path: "", IsDir: true}}
	for p := range c.fakeBackend.dirs {
		if p == "" {
			continue
		}
		out = append(out, opencloud.Resource{Path: p, Name: base(p), IsDir: true})
	}
	for p, f := range c.fakeBackend.files {
		out = append(out, opencloud.Resource{
			Path: p, Name: base(p), Size: int64(len(f.content)), ModTime: f.mod, ETag: f.etag,
		})
	}
	return out, nil
}

func base(p string) string {
	if i := strings.LastIndex(p, "/"); i >= 0 {
		return p[i+1:]
	}
	return p
}

func chemins(notes []Note) []string {
	out := make([]string, len(notes))
	for i, n := range notes {
		out[i] = n.Path
	}
	return out
}

func cheminsDossiers(dossiers []Folder) []string {
	out := make([]string, len(dossiers))
	for i, f := range dossiers {
		out[i] = f.Path
	}
	return out
}

func egales(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

const (
	// Arborescence commune aux deux chemins d'inventaire.
	racine = "Notes"
)

func semis() []string {
	return []string{
		"Notes/a.md",
		"Notes/b.txt",
		"Notes/Projets/c.md",
		"Notes/Projets/Archives/d.md",
		"Notes/Projets/vide/",
		"Notes/image.png",        // pas une note
		"Notes/.cache/e.md",      // dossier caché
		"Ailleurs/hors-sujet.md", // hors du dossier de notes
	}
}

// Le parcours récursif est le chemin de repli : il doit tout voir.
func TestListAllParParcours(t *testing.T) {
	lib, _ := newLibrary(t, racine, semis()...)

	index, err := lib.ListAll(context.Background())
	if err != nil {
		t.Fatalf("ListAll: %v", err)
	}
	if index.FromSearch {
		t.Error("FromSearch vrai alors que le backend ne sait pas chercher")
	}

	attendu := []string{"a.md", "b.txt", "Projets/Archives/d.md", "Projets/c.md"}
	if got := chemins(index.Notes); !egales(got, attendu) {
		t.Errorf("notes = %v, attendu %v", got, attendu)
	}

	attenduDossiers := []string{"Projets", "Projets/Archives", "Projets/vide"}
	if got := cheminsDossiers(index.Folders); !egales(got, attenduDossiers) {
		t.Errorf("dossiers = %v, attendu %v", got, attenduDossiers)
	}
}

// Le service de recherche renvoie tout l'espace : c'est ListAll qui restreint.
func TestListAllParRechercheRestreintAuDossierDeNotes(t *testing.T) {
	backend := newFakeBackend()
	backend.seed(semis()...)
	c := &chercheur{fakeBackend: backend}

	lib, err := NewLibrary(c, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}

	index, err := lib.ListAll(context.Background())
	if err != nil {
		t.Fatalf("ListAll: %v", err)
	}
	if !index.FromSearch {
		t.Error("FromSearch faux alors que la recherche a répondu")
	}
	if c.appels != 1 {
		t.Errorf("%d appels à la recherche, attendu 1", c.appels)
	}

	for _, n := range index.Notes {
		if strings.HasPrefix(n.Path, "..") || strings.Contains(n.Path, "hors-sujet") {
			t.Errorf("note hors du dossier de notes dans l'inventaire: %s", n.Path)
		}
	}
	attendu := []string{"a.md", "b.txt", "Projets/Archives/d.md", "Projets/c.md"}
	if got := chemins(index.Notes); !egales(got, attendu) {
		t.Errorf("notes = %v, attendu %v", got, attendu)
	}
}

// Les deux chemins doivent voir exactement la même chose. C'est la propriété
// qui autorise à basculer de l'un à l'autre sans que l'utilisateur le sente.
func TestListAllRechercheEtParcoursConcordent(t *testing.T) {
	backendA := newFakeBackend()
	backendA.seed(semis()...)
	libParcours, err := NewLibrary(backendA, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}

	backendB := newFakeBackend()
	backendB.seed(semis()...)
	libRecherche, err := NewLibrary(&chercheur{fakeBackend: backendB}, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}

	parcours, err := libParcours.ListAll(context.Background())
	if err != nil {
		t.Fatalf("parcours: %v", err)
	}
	recherche, err := libRecherche.ListAll(context.Background())
	if err != nil {
		t.Fatalf("recherche: %v", err)
	}

	if got, want := chemins(recherche.Notes), chemins(parcours.Notes); !egales(got, want) {
		t.Errorf("notes divergentes :\n  recherche %v\n  parcours  %v", got, want)
	}
	if got, want := cheminsDossiers(recherche.Folders), cheminsDossiers(parcours.Folders); !egales(got, want) {
		t.Errorf("dossiers divergents :\n  recherche %v\n  parcours  %v", got, want)
	}
}

// Le service de recherche peut être éteint au déploiement : son refus doit
// rester invisible pour l'appelant.
func TestListAllReplieSurLeParcoursSiLaRechercheRefuse(t *testing.T) {
	backend := newFakeBackend()
	backend.seed(semis()...)
	c := &chercheur{fakeBackend: backend, echec: opencloud.ErrSearchUnavailable}

	lib, err := NewLibrary(c, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}

	index, err := lib.ListAll(context.Background())
	if err != nil {
		t.Fatalf("ListAll: %v", err)
	}
	if index.FromSearch {
		t.Error("FromSearch vrai alors que la recherche a échoué")
	}
	attendu := []string{"a.md", "b.txt", "Projets/Archives/d.md", "Projets/c.md"}
	if got := chemins(index.Notes); !egales(got, attendu) {
		t.Errorf("notes = %v, attendu %v", got, attendu)
	}
}

// La requête ne demande que les dossiers et les formats lisibles : sans cela,
// des photos épuisaient la limite du serveur avant les notes.
func TestListAllParRechercheNeDemandeQueLesFormatsLisibles(t *testing.T) {
	backend := newFakeBackend()
	backend.seed(semis()...)
	c := &chercheur{fakeBackend: backend}

	lib, err := NewLibrary(c, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}
	if _, err := lib.ListAll(context.Background()); err != nil {
		t.Fatalf("ListAll: %v", err)
	}

	q := c.derniere
	if !q.Folders {
		t.Error("les dossiers ne sont pas demandés : l'arborescence perdrait ses dossiers vides")
	}
	// Chaque format que la liste affiche doit être demandé, et aucun autre.
	demandes := map[string]bool{}
	for _, ext := range q.Extensions {
		demandes[ext] = true
		if !IsNote("x" + ext) {
			t.Errorf("format %s demandé alors que la liste ne l'affiche pas", ext)
		}
	}
	// Dans l'autre sens, une liste large de formats courants : un format que
	// IsNote apprendrait sans passer par requeteInventaire manquerait à
	// l'inventaire, et ses épingles seraient élaguées.
	candidats := []string{
		".md", ".markdown", ".mdown", ".mkd", ".mdwn", ".mkdn", ".txt", ".text",
		".rst", ".org", ".adoc", ".tex", ".html", ".htm", ".rtf",
		".conf", ".cfg", ".ini", ".yaml", ".yml", ".toml", ".json", ".xml", ".csv", ".tsv", ".log",
		".docx", ".odt", ".doc", ".pdf", ".epub",
		".png", ".jpg", ".jpeg", ".gif", ".svg", ".mp3", ".mp4", ".zip",
	}
	for _, ext := range candidats {
		if IsNote("x"+ext) && !demandes[ext] {
			t.Errorf("format %s non demandé : ses notes manqueraient à l'inventaire", ext)
		}
	}
	for _, nom := range []string{"a.md", "b.MARKDOWN", "c.txt", "d.yaml", "e.docx", "f.odt"} {
		ext := strings.ToLower(nom[strings.LastIndex(nom, "."):])
		if !demandes[ext] {
			t.Errorf("format %s non demandé : ses notes manqueraient à l'inventaire", ext)
		}
	}
}

// Une réponse coupée par la limite n'est pas un inventaire : le parcours
// prend le relais, et l'inventaire reste complet.
func TestListAllRechercheTronqueeReplieSurLeParcours(t *testing.T) {
	backend := newFakeBackend()
	backend.seed(semis()...)
	c := &chercheur{fakeBackend: backend, tronque: true}

	lib, err := NewLibrary(c, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}

	index, err := lib.ListAll(context.Background())
	if err != nil {
		t.Fatalf("ListAll: %v", err)
	}
	if index.FromSearch {
		t.Error("FromSearch vrai alors que la recherche était tronquée")
	}
	attendu := []string{"a.md", "b.txt", "Projets/Archives/d.md", "Projets/c.md"}
	if got := chemins(index.Notes); !egales(got, attendu) {
		t.Errorf("notes = %v, attendu %v", got, attendu)
	}
}

// Hors connexion, le parcours échouerait pareillement, en plus lent : l'erreur
// remonte telle quelle pour que l'appelant serve son cache.
func TestListAllHorsConnexionNeRepliePas(t *testing.T) {
	backend := newFakeBackend()
	backend.seed(semis()...)
	c := &chercheur{fakeBackend: backend, echec: opencloud.ErrOffline}

	lib, err := NewLibrary(c, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}

	if _, err := lib.ListAll(context.Background()); !errors.Is(err, opencloud.ErrOffline) {
		t.Fatalf("erreur = %v, attendu ErrOffline", err)
	}
}

// Une réponse tronquée dont le total reste raisonnable est redemandée à sa
// vraie taille : l'inventaire vient de la recherche, sans parcours.
func TestListAllRechercheTronqueeRelanceASaTaille(t *testing.T) {
	backend := newFakeBackend()
	backend.seed(semis()...)
	c := &chercheur{fakeBackend: backend, annonce: opencloud.DefaultSearchLimit + 1}

	lib, err := NewLibrary(c, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}
	index, err := lib.ListAll(context.Background())
	if err != nil {
		t.Fatalf("ListAll: %v", err)
	}
	if !index.FromSearch {
		t.Error("parcours alors que la relance suffisait")
	}
	if c.appels != 2 {
		t.Errorf("%d recherches, attendu 2", c.appels)
	}
	if c.derniere.Limit < c.annonce {
		t.Errorf("relance limitée à %d, sous le total annoncé %d", c.derniere.Limit, c.annonce)
	}
}

// Trop grande pour une relance, ou encore tronquée par un serveur qui borne
// sa limite : le parcours prend le relais.
func TestListAllRechercheTronqueeSansRelanceUtile(t *testing.T) {
	cas := map[string]struct {
		chercheur *chercheur
		appels    int
	}{
		"total démesuré":   {&chercheur{annonce: limiteRelance + 1}, 1},
		"serveur plafonné": {&chercheur{annonce: opencloud.DefaultSearchLimit + 1, plafond: opencloud.DefaultSearchLimit}, 2},
	}
	for nom, cs := range cas {
		t.Run(nom, func(t *testing.T) {
			backend := newFakeBackend()
			backend.seed(semis()...)
			c := cs.chercheur
			c.fakeBackend = backend

			lib, err := NewLibrary(c, racine)
			if err != nil {
				t.Fatalf("NewLibrary: %v", err)
			}
			index, err := lib.ListAll(context.Background())
			if err != nil {
				t.Fatalf("ListAll: %v", err)
			}
			if index.FromSearch {
				t.Error("FromSearch vrai sur une recherche restée tronquée")
			}
			if c.appels != cs.appels {
				t.Errorf("%d recherches, attendu %d", c.appels, cs.appels)
			}
		})
	}
}

// listeEnPanne fait échouer le listing d'un dossier, comme un partage cassé
// ou une erreur serveur qui se répète.
type listeEnPanne struct {
	*fakeBackend
	panne string
}

func (l *listeEnPanne) List(ctx context.Context, dir string) ([]opencloud.Resource, error) {
	if CleanPath(dir) == l.panne {
		return nil, errors.New("fake: HTTP 500")
	}
	return l.fakeBackend.List(ctx, dir)
}

// Un sous-dossier muet ne fait pas échouer le parcours, mais l'inventaire le
// dit : ce qui y manque n'est pas absent du serveur.
func TestListAllParcoursSignaleUnSousDossierSaute(t *testing.T) {
	backend := newFakeBackend()
	backend.seed(semis()...)

	lib, err := NewLibrary(&listeEnPanne{fakeBackend: backend, panne: racine + "/Projets"}, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}
	index, err := lib.ListAll(context.Background())
	if err != nil {
		t.Fatalf("ListAll: %v", err)
	}
	if !index.Incomplete {
		t.Error("Incomplete faux alors qu'un sous-dossier n'a pas répondu")
	}
	for _, n := range index.Notes {
		if strings.HasPrefix(n.Path, "Projets/") {
			t.Errorf("note d'un dossier qui n'a pas répondu : %s", n.Path)
		}
	}

	complet, err := NewLibrary(backend, racine)
	if err != nil {
		t.Fatalf("NewLibrary: %v", err)
	}
	if index, _ := complet.ListAll(context.Background()); index.Incomplete {
		t.Error("Incomplete vrai sur un parcours sans échec")
	}
}

package mobile

import (
	"os"
	"runtime"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"unicode/utf8"

	"github.com/ybediat/OpenNote/internal/markdown"
	"github.com/ybediat/OpenNote/internal/notes"
	"github.com/ybediat/OpenNote/internal/search"
	"github.com/ybediat/OpenNote/internal/store"
)

// maxResultatsRecherche borne la liste rendue : au-delà, l'utilisateur affine
// sa requête plutôt que de faire défiler. Ce sont les plus pertinentes qui
// sont gardées (voir SearchJSON), donc toute la portée est fouillée.
const maxResultatsRecherche = 50

// largeurExtrait borne l'extrait d'un résultat, en caractères : une ligne
// d'écran. Le texte complet d'une note ne traverse jamais la frontière pour
// une recherche.
const largeurExtrait = 120

// searchResult est une note dont le texte contient la requête.
//
// Start et End bornent le terme dans Excerpt, en unités UTF-16.
type searchResult struct {
	Path    string `json:"path"`
	Name    string `json:"name"`
	Display string `json:"display"`
	Count   int    `json:"count"`
	Excerpt string `json:"excerpt"`
	Start   int    `json:"start"`
	End     int    `json:"end"`
}

// searchResponse est la forme sérialisée de SearchJSON.
type searchResponse struct {
	// Query revient telle quelle : Kotlin écarte une réponse qui ne
	// correspond plus au texte affiché dans le champ.
	Query   string         `json:"query"`
	Results []searchResult `json:"results"`
	// Skipped compte les notes de la portée qui n'ont pas pu être fouillées :
	// connues mais absentes du cache, ou d'un encodage incertain.
	Skipped int `json:"skipped"`
	// Truncated signale l'arrêt à maxResultatsRecherche notes trouvées.
	Truncated bool `json:"truncated"`
	// Cancelled signale une passe abandonnée parce qu'une autre l'a suivie.
	Cancelled bool `json:"cancelled"`
}

// SearchMinLength est le nombre de caractères à partir duquel SearchJSON
// fouille le texte. Exposé pour que l'interface n'ait pas à le recopier.
func SearchMinLength() int { return search.MinQueryLength }

// SearchJSON cherche query dans le texte des notes de dir et de ses
// sous-dossiers (dir vide : toute la bibliothèque), et renvoie searchResponse.
//
// Ni réseau ni écriture : seules les notes déjà dans le cache sont lues, sans
// toucher ni l'index ni les dates d'accès. Une note absente du cache est
// comptée dans `skipped`, jamais téléchargée. Les documents et les fichiers
// en lecture seule ne sont pas fouillés.
//
// Le texte replié de chaque note est gardé d'une passe à l'autre (voir
// cacheTextes) : la frappe suivante ne relit, ne décode et ne replie que les
// notes qui ont changé. Les notes sont fouillées sur plusieurs cœurs.
//
// Une recherche lancée pendant celle-ci la rend périmée : elle revient alors
// vide avec `cancelled`, ce qui n'est pas une erreur. Le terme cherché et les
// extraits ne sont jamais journalisés.
func (a *App) SearchJSON(query, dir string) (string, error) {
	gen := a.rechercheGen.Add(1)
	perimee := func() bool { return a.rechercheGen.Load() != gen }
	annulee := func() (string, error) {
		return toJSON(searchResponse{Query: query, Results: []searchResult{}, Cancelled: true})
	}

	if lib, local := a.session(); lib == nil && !local {
		return "", errNoWorkspace()
	}

	out := searchResponse{Query: query, Results: []searchResult{}}
	if utf8.RuneCountInString(strings.TrimSpace(query)) < search.MinQueryLength {
		return toJSON(out)
	}

	prefixe := strings.Trim(dir, "/")
	if prefixe != "" {
		prefixe += "/"
	}

	// Les notes de la portée, puis l'état du cache, chacun sous un seul
	// verrou : la passe n'attend plus derrière chaque écriture de l'index.
	var chemins []string
	for _, k := range a.cache.Index() {
		if !strings.HasPrefix(k.Path, prefixe) {
			continue
		}
		// Seuls les formats que l'application écrit : un .docx demanderait
		// d'être analysé à chaque recherche, un .yaml n'est pas une note.
		if notes.IsEditable(lastSegment(k.Path)) {
			chemins = append(chemins, k.Path)
		}
	}
	versions := a.cache.VersionsContenus()

	// Chaque note a sa case : l'ordre de remplissage par les ouvriers ne
	// compte pas, le tri final décide de l'ordre affiché.
	type fouille struct {
		lue   bool
		count int
		m     search.Match
	}
	fouilles := make([]fouille, len(chemins))
	var suivante atomic.Int64
	var wg sync.WaitGroup
	for o := 0; o < nombreOuvriers(len(chemins)); o++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				i := int(suivante.Add(1) - 1)
				if i >= len(chemins) || perimee() {
					return
				}
				p, lue := a.textePrepare(chemins[i], versions)
				if lue {
					count, m := p.Find(query, largeurExtrait)
					fouilles[i] = fouille{lue: true, count: count, m: m}
				}
				if a.apresNoteFouillee != nil {
					a.apresNoteFouillee()
				}
			}
		}()
	}
	wg.Wait()

	// Une passe finie après qu'une autre a commencé n'a plus de lecteur.
	if perimee() {
		return annulee()
	}
	// Les textes des notes disparues ou sorties du cache sont oubliés.
	a.textesPrepares.oublierAbsentes(versions)

	for i, f := range fouilles {
		if !f.lue {
			out.Skipped++
			continue
		}
		if f.count == 0 {
			continue
		}
		nom := lastSegment(chemins[i])
		out.Results = append(out.Results, searchResult{
			Path:    chemins[i],
			Name:    nom,
			Display: notes.DisplayName(nom),
			Count:   f.count,
			Excerpt: f.m.Excerpt,
			Start:   f.m.Start,
			End:     f.m.End,
		})
	}

	// Les plus pertinentes d'abord : la note qui contient le terme le plus
	// souvent. À égalité, l'ordre alphabétique des chemins, pour un affichage
	// stable d'une frappe à l'autre. Avant, on gardait les 50 premières par
	// ordre alphabétique, et la note cherchée pouvait manquer.
	//
	// L'ordre alphabétique se fait sur le chemin replié (casse, accents,
	// espaces insécables) : en octets bruts, « Zèbre » passait avant « abricot »
	// et « Été » après « zoo ». Le chemin brut ne départage que deux chemins
	// identiques une fois repliés.
	plies := make(map[string]string, len(out.Results))
	for _, r := range out.Results {
		plies[r.Path] = search.Fold(r.Path)
	}
	sort.SliceStable(out.Results, func(i, j int) bool {
		a, b := out.Results[i], out.Results[j]
		if a.Count != b.Count {
			return a.Count > b.Count
		}
		if plies[a.Path] != plies[b.Path] {
			return plies[a.Path] < plies[b.Path]
		}
		return a.Path < b.Path
	})
	// Tronqué seulement s'il y avait vraiment plus : exactement 50 notes
	// trouvées ne sont pas une liste coupée.
	if len(out.Results) > maxResultatsRecherche {
		out.Results = out.Results[:maxResultatsRecherche]
		out.Truncated = true
	}
	return toJSON(out)
}

// nombreOuvriers borne le parallélisme de la recherche : au plus 4 cœurs,
// pour laisser de quoi dessiner à l'interface, et jamais plus que de notes.
func nombreOuvriers(nbNotes int) int {
	n := min(runtime.NumCPU(), 4, nbNotes)
	return max(n, 1)
}

// CancelSearch abandonne la recherche dans le texte en cours, s'il y en a
// une : elle revient vide avec `cancelled`. L'interface l'appelle quand le
// champ est effacé, à chaque frappe, au changement de dossier et en quittant
// l'écran : sans cela, la passe finissait de lire toutes les notes pour rien.
func (a *App) CancelSearch() { a.rechercheGen.Add(1) }

// textePrepare rend le texte préparé d'une note du cache : celui de la passe
// précédente si la note n'a pas changé, sinon relu, décodé et replié. lue est
// faux si la note n'a pas pu être lue : absente du cache, ou encodage que
// ReadNote refuserait.
func (a *App) textePrepare(notePath string, versions map[string]store.VersionContenu) (*search.Prepare, bool) {
	v, ok := versions[notePath]
	if !ok {
		return nil, false
	}
	if p, ok := a.textesPrepares.lire(notePath, v); ok {
		return p, true
	}
	// Lecture hors de tout verrou : une note supprimée entre-temps rend un
	// fichier absent, traité comme une note absente.
	content, err := os.ReadFile(v.Blob)
	if err != nil {
		return nil, false
	}
	// Le même décodage que ReadNote : ce qui s'ouvrirait à l'écran est ce
	// qu'on fouille. Sans encodage retenu, la détection seule décide, sans
	// repasser par le verrou du cache.
	var text string
	if v.Encoding == "" {
		var ok bool
		text, _, ok = detectRewritable(content)
		if !ok {
			return nil, false
		}
	} else {
		text, _, err = a.decodeNote(notePath, content)
		if err != nil {
			return nil, false
		}
	}
	text = notes.NormalizeLineEndings(text)

	// Jamais dans le base64 : une image en ligne correspondrait à presque
	// toute requête, et son extrait serait le mot sans espace qui tue
	// l'application. Les données sortent, et leurs jetons aussi.
	text, data := markdown.ExtractInlineData(text)
	text = markdown.RestoreInlineData(text, make([]string, len(data)))
	// Pas de ShortenLongWords sur le texte entier : mesuré sur téléphone, il
	// doublait le temps de la recherche, et n'apporte rien ici. Un mot
	// démesuré qui ne serait pas une image ne traverse pas la frontière :
	// search.Find borne l'extrait à largeurExtrait caractères.

	p := search.Preparer(text)
	a.textesPrepares.garder(notePath, v, p)
	return p, true
}

// budgetTextesPrepares borne la mémoire des textes gardés entre deux
// recherches, en octets (texte d'origine et texte replié comptés). Au-delà,
// une note est encore fouillée, mais préparée à chaque passe.
const budgetTextesPrepares = 32 << 20

// cacheTextes garde le texte préparé des notes d'une recherche à l'autre.
// Utilisable sans initialisation ; sûr pour plusieurs passes en parallèle.
type cacheTextes struct {
	mu     sync.Mutex
	textes map[string]textePrepare
	taille int
}

type textePrepare struct {
	version store.VersionContenu
	p       *search.Prepare
}

// lire rend le texte préparé de notePath s'il correspond à la version v.
func (c *cacheTextes) lire(notePath string, v store.VersionContenu) (*search.Prepare, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	t, ok := c.textes[notePath]
	if !ok || t.version != v {
		return nil, false
	}
	return t.p, true
}

// garder retient p pour notePath, sauf si le budget est dépassé.
func (c *cacheTextes) garder(notePath string, v store.VersionContenu, p *search.Prepare) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.textes == nil {
		c.textes = make(map[string]textePrepare)
	}
	if ancien, ok := c.textes[notePath]; ok {
		c.taille -= ancien.p.Taille()
		delete(c.textes, notePath)
	}
	if c.taille+p.Taille() > budgetTextesPrepares {
		return
	}
	c.textes[notePath] = textePrepare{version: v, p: p}
	c.taille += p.Taille()
}

// oublierAbsentes retire les textes des notes qui ne sont plus en cache, ou
// dont le contenu a changé depuis : supprimées, renommées, évincées.
func (c *cacheTextes) oublierAbsentes(versions map[string]store.VersionContenu) {
	c.mu.Lock()
	defer c.mu.Unlock()
	for chemin, t := range c.textes {
		if v, ok := versions[chemin]; !ok || v != t.version {
			c.taille -= t.p.Taille()
			delete(c.textes, chemin)
		}
	}
}

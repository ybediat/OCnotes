package mobile

import (
	"fmt"
	"io/fs"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"unicode/utf16"
)

// cherche lance SearchJSON et rend la réponse décodée.
func cherche(t *testing.T, app *App, requete, dossier string) searchResponse {
	t.Helper()
	raw, err := app.SearchJSON(requete, dossier)
	if err != nil {
		t.Fatalf("SearchJSON(%q, %q) : %v", requete, dossier, err)
	}
	var res searchResponse
	decodeJSON(t, raw, &res)
	return res
}

// chemins rend les chemins des résultats, dans l'ordre.
func chemins(res searchResponse) []string {
	out := make([]string, 0, len(res.Results))
	for _, r := range res.Results {
		out = append(out, r.Path)
	}
	return out
}

// creeNote crée une note par la façade, dans un dossier créé au besoin.
func creeNote(t *testing.T, app *App, dossier, nom, texte string) {
	t.Helper()
	if dossier != "" {
		parent, nomDossier := "", dossier
		if i := strings.LastIndex(dossier, "/"); i >= 0 {
			parent, nomDossier = dossier[:i], dossier[i+1:]
		}
		_, _ = app.CreateFolderJSON(parent, nomDossier)
	}
	if _, err := app.CreateNoteJSON(dossier, nom, texte); err != nil {
		t.Fatalf("CreateNoteJSON(%q, %q) : %v", dossier, nom, err)
	}
}

func TestSearchJSONTrouveDansLeTexte(t *testing.T) {
	app, _ := prepareLocal(t)
	creeNote(t, app, "", "Maison", "# Maison\n\nPayer la Facture EDF de mars\n")
	creeNote(t, app, "", "Courses", "pain, lait\n")

	res := cherche(t, app, "facture edf", "")
	if res.Query != "facture edf" {
		t.Errorf("query = %q, la requête doit revenir telle quelle", res.Query)
	}
	if len(res.Results) != 1 {
		t.Fatalf("résultats : %v", chemins(res))
	}
	r := res.Results[0]
	if r.Path != "Maison.md" || r.Name != "Maison.md" || r.Display != "Maison" || r.Count != 1 {
		t.Errorf("résultat inattendu : %+v", r)
	}
	unites := utf16.Encode([]rune(r.Excerpt))
	if r.Excerpt != "Payer la Facture EDF de mars" || string(utf16.Decode(unites[r.Start:r.End])) != "Facture EDF" {
		t.Errorf("extrait %q [%d, %d)", r.Excerpt, r.Start, r.End)
	}
}

// En arborescence, la portée est le dossier affiché et ses sous-dossiers ;
// un dossier dont le nom commence pareil n'en fait pas partie.
func TestSearchJSONPorteeDossierEtSousDossiers(t *testing.T) {
	app, _ := prepareLocal(t)
	creeNote(t, app, "", "Racine", "lorem")
	creeNote(t, app, "Projets", "Un", "lorem")
	creeNote(t, app, "Projets/2026", "Deux", "lorem")
	creeNote(t, app, "Projets-bis", "Trois", "lorem")

	if got := chemins(cherche(t, app, "lorem", "Projets")); strings.Join(got, ",") != "Projets/2026/Deux.md,Projets/Un.md" {
		t.Errorf("portée Projets : %v", got)
	}
	if got := chemins(cherche(t, app, "lorem", "")); len(got) != 4 {
		t.Errorf("portée racine : %v", got)
	}
}

func TestSearchJSONRequeteTropCourte(t *testing.T) {
	app, _ := prepareLocal(t)
	creeNote(t, app, "", "A", "a b c")
	for _, q := range []string{"", "a", "  b "} {
		if res := cherche(t, app, q, ""); len(res.Results) != 0 || res.Cancelled {
			t.Errorf("requête %q : %+v", q, res)
		}
	}
}

// Chercher ne touche pas au cache : ni index réécrit, ni date d'accès (l'éviction
// croirait que tout vient d'être ouvert).
func TestSearchJSONNeReecritPasLIndex(t *testing.T) {
	app, dataDir := prepareLocal(t)
	creeNote(t, app, "", "A", "lorem aaaa")
	creeNote(t, app, "", "B", "lorem bbbb")

	var index string
	_ = filepath.WalkDir(dataDir, func(p string, d fs.DirEntry, err error) error {
		if err == nil && d.Name() == "index.json" {
			index = p
		}
		return nil
	})
	avant, err := os.ReadFile(index)
	if err != nil {
		t.Fatal(err)
	}
	acces := map[string]string{}
	for _, e := range app.cache.Entries() {
		acces[e.Path] = e.LastAccess.String()
	}

	if res := cherche(t, app, "lorem", ""); len(res.Results) != 2 {
		t.Fatalf("résultats : %v", chemins(res))
	}

	apres, err := os.ReadFile(index)
	if err != nil {
		t.Fatal(err)
	}
	if string(avant) != string(apres) {
		t.Error("SearchJSON a réécrit l'index")
	}
	for _, e := range app.cache.Entries() {
		if e.LastAccess.String() != acces[e.Path] {
			t.Errorf("%s : date d'accès modifiée par la recherche", e.Path)
		}
	}
}

// En mode serveur, aucune requête ne part, et une note connue mais absente du
// cache est comptée, jamais téléchargée.
func TestSearchJSONSansReseauEtNotesEvinceesComptees(t *testing.T) {
	app, server := prepareDebranchement(t) // Une.md en cache, Deux et Trois connues seulement

	var requetes atomic.Int32
	handler := server.Config.Handler
	server.Config.Handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requetes.Add(1)
		handler.ServeHTTP(w, r)
	})

	res := cherche(t, app, "une", "")
	if got := chemins(res); len(got) != 1 || got[0] != "Une.md" {
		t.Errorf("résultats : %v", got)
	}
	if res.Skipped != 2 {
		t.Errorf("skipped = %d, attendu 2", res.Skipped)
	}
	if n := requetes.Load(); n != 0 {
		t.Errorf("%d requête(s) envoyée(s) au serveur par une recherche", n)
	}

	// Hors connexion, la même recherche rend la même chose.
	server.setOffline(true)
	if got := chemins(cherche(t, app, "une", "")); len(got) != 1 {
		t.Errorf("hors connexion : %v", got)
	}
}

// Le base64 d'une image n'est jamais fouillé, et l'extrait n'en montre rien.
func TestSearchJSONIgnoreLeBase64(t *testing.T) {
	app, _ := prepareLocal(t)
	image := "data:image/png;base64," + strings.Repeat("QUJDabcxyz", 3000)
	creeNote(t, app, "", "Illustrée", "Une photo du chantier ![photo]("+image+") prise hier\n")

	if res := cherche(t, app, "abcxyz", ""); len(res.Results) != 0 {
		t.Errorf("le base64 a été fouillé : %v", chemins(res))
	}
	res := cherche(t, app, "chantier", "")
	if len(res.Results) != 1 {
		t.Fatalf("résultats : %v", chemins(res))
	}
	if ex := res.Results[0].Excerpt; strings.Contains(ex, "base64") || strings.Contains(ex, "ocnotes-image") || len(ex) > 400 {
		t.Errorf("extrait : %q", ex)
	}
	if res := cherche(t, app, "ocnotes", ""); len(res.Results) != 0 {
		t.Errorf("le jeton d'image a été fouillé : %v", chemins(res))
	}
}

// Les fichiers en lecture seule (documents, configuration) ne sont pas fouillés.
func TestSearchJSONEcarteLesFichiersEnLectureSeule(t *testing.T) {
	app, _ := prepareLocal(t)
	creeNote(t, app, "", "Note", "lorem")
	if err := app.cache.Put("reglages.yaml", []byte("lorem: 1\n")); err != nil {
		t.Fatal(err)
	}
	if got := chemins(cherche(t, app, "lorem", "")); len(got) != 1 || got[0] != "Note.md" {
		t.Errorf("résultats : %v", got)
	}
}

// Au-delà de 50 notes trouvées, la recherche s'arrête et le signale.
func TestSearchJSONTronqueA50(t *testing.T) {
	app, _ := prepareLocal(t)
	for i := 0; i < 52; i++ {
		creeNote(t, app, "", fmt.Sprintf("N%02d", i), "lorem")
	}
	res := cherche(t, app, "lorem", "")
	if len(res.Results) != 50 || !res.Truncated {
		t.Errorf("%d résultats, truncated = %v", len(res.Results), res.Truncated)
	}
}

// Exactement 50 notes trouvées : rien n'est coupé, la liste n'est pas
// signalée tronquée.
func TestSearchJSONCinquanteNeTronquePas(t *testing.T) {
	app, _ := prepareLocal(t)
	for i := 0; i < 50; i++ {
		creeNote(t, app, "", fmt.Sprintf("N%02d", i), "lorem")
	}
	creeNote(t, app, "", "Autre", "rien à voir")
	res := cherche(t, app, "lorem", "")
	if len(res.Results) != 50 || res.Truncated {
		t.Errorf("%d résultats, truncated = %v", len(res.Results), res.Truncated)
	}
}

// Au-delà de 50, on garde les notes qui contiennent le plus le terme, même
// si leur nom les rangerait en dernier.
func TestSearchJSONGardeLesPlusPertinentes(t *testing.T) {
	app, _ := prepareLocal(t)
	for i := 0; i < 55; i++ {
		creeNote(t, app, "", fmt.Sprintf("A%02d", i), "lorem")
	}
	creeNote(t, app, "", "Zz", "lorem lorem lorem")
	res := cherche(t, app, "lorem", "")
	if len(res.Results) != 50 || !res.Truncated {
		t.Fatalf("%d résultats, truncated = %v", len(res.Results), res.Truncated)
	}
	if res.Results[0].Display != "Zz" || res.Results[0].Count != 3 {
		t.Errorf("premier résultat : %+v", res.Results[0])
	}
}

// CancelSearch rend périmée la passe en cours : elle revient annulée.
func TestCancelSearchAnnuleLaPasseEnCours(t *testing.T) {
	app, _ := prepareLocal(t)
	for i := 0; i < 5; i++ {
		creeNote(t, app, "", fmt.Sprintf("N%d", i), "lorem")
	}
	var fait atomic.Bool
	app.apresNoteFouillee = func() {
		if fait.CompareAndSwap(false, true) {
			app.CancelSearch()
		}
	}
	res := cherche(t, app, "lorem", "")
	if !res.Cancelled || len(res.Results) != 0 {
		t.Errorf("réponse : %+v", res)
	}
}

// Une recherche lancée pendant une autre rend la première périmée : celle-ci
// revient vide et annulée, la seconde complète.
func TestSearchJSONUneRecherchePlusRecenteAnnuleLaPrecedente(t *testing.T) {
	app, _ := prepareLocal(t)
	for i := 0; i < 5; i++ {
		creeNote(t, app, "", fmt.Sprintf("N%d", i), "lorem ipsum")
	}

	var lancee atomic.Bool
	var seconde searchResponse
	app.apresNoteFouillee = func() {
		if lancee.CompareAndSwap(false, true) {
			seconde = cherche(t, app, "ipsum", "")
		}
	}

	premiere := cherche(t, app, "lorem", "")
	if !premiere.Cancelled || len(premiere.Results) != 0 || premiere.Query != "lorem" {
		t.Errorf("première : %+v", premiere)
	}
	if seconde.Cancelled || len(seconde.Results) != 5 || seconde.Query != "ipsum" {
		t.Errorf("seconde : %+v", seconde)
	}
}

// À nombre d'occurrences égal, l'ordre alphabétique ignore la casse et les
// accents : « abricot », « Été », « Zèbre ».
func TestSearchJSONTriNormalise(t *testing.T) {
	app, _ := prepareLocal(t)
	for _, nom := range []string{"Zèbre", "abricot", "Été"} {
		creeNote(t, app, "", nom, "lorem")
	}
	res := cherche(t, app, "lorem", "")
	var noms []string
	for _, r := range res.Results {
		noms = append(noms, r.Display)
	}
	if strings.Join(noms, ",") != "abricot,Été,Zèbre" {
		t.Errorf("ordre = %v", noms)
	}
}

// Le texte gardé d'une passe à l'autre suit les modifications : une note
// réécrite, renommée ou supprimée ne laisse pas de résultat périmé.
func TestSearchJSONTexteGardeSuitLesModifications(t *testing.T) {
	app, _ := prepareLocal(t)
	creeNote(t, app, "", "Carnet", "lorem ipsum")
	creeNote(t, app, "", "Autre", "lorem")

	if res := cherche(t, app, "ipsum", ""); len(res.Results) != 1 {
		t.Fatalf("avant : %+v", res)
	}

	// Réécrite : l'ancien texte ne doit plus être trouvé, le nouveau si.
	if err := app.WriteNote("Carnet.md", "dolor sit amet"); err != nil {
		t.Fatal(err)
	}
	if res := cherche(t, app, "ipsum", ""); len(res.Results) != 0 {
		t.Errorf("après réécriture, ipsum : %+v", res)
	}
	if res := cherche(t, app, "dolor", ""); len(res.Results) != 1 {
		t.Errorf("après réécriture, dolor : %+v", res)
	}

	// Renommée : trouvée sous son nouveau chemin seulement.
	if _, err := app.Rename("Carnet.md", "Journal.md"); err != nil {
		t.Fatal(err)
	}
	if res := cherche(t, app, "dolor", ""); len(res.Results) != 1 || res.Results[0].Path != "Journal.md" {
		t.Errorf("après renommage : %+v", res)
	}

	// Supprimée : plus trouvée, et son texte n'est plus gardé.
	if err := app.Delete("Journal.md"); err != nil {
		t.Fatal(err)
	}
	if res := cherche(t, app, "dolor", ""); len(res.Results) != 0 {
		t.Errorf("après suppression : %+v", res)
	}
	app.textesPrepares.mu.Lock()
	_, garde := app.textesPrepares.textes["Journal.md"]
	app.textesPrepares.mu.Unlock()
	if garde {
		t.Error("le texte d'une note supprimée est encore gardé")
	}
}

// budgetVide part d'un budget de textes gardés vide, quelles que soient les
// applications laissées par les tests précédents, et le rend à la fin.
func budgetVide(t *testing.T) {
	t.Helper()
	avant := tailleTextesPrepares.Swap(0)
	t.Cleanup(func() { tailleTextesPrepares.Store(avant) })
}

// nbTextesGardes compte les textes gardés par une application.
func nbTextesGardes(app *App) int {
	app.textesPrepares.mu.Lock()
	defer app.textesPrepares.mu.Unlock()
	return len(app.textesPrepares.textes)
}

// Au-delà du budget, une note n'est plus gardée, mais elle est encore
// fouillée et trouvée.
func TestSearchJSONAuDelaDuBudget(t *testing.T) {
	budgetVide(t)
	app, _ := prepareLocal(t)
	creeNote(t, app, "", "Petite", "lorem")
	creeNote(t, app, "", "Grande", strings.Repeat("lorem ipsum ", 100))
	// Le budget est déjà presque plein : aucune note n'y tient.
	tailleTextesPrepares.Store(budgetTextesPrepares - 10)
	for i := 0; i < 2; i++ {
		if res := cherche(t, app, "lorem", ""); len(res.Results) != 2 {
			t.Fatalf("passe %d : %+v", i, res)
		}
	}
	if n := nbTextesGardes(app); n != 0 {
		t.Errorf("%d textes gardés malgré le budget plein", n)
	}
}

// Le budget est commun à tous les profils : chacun a son cœur Go, et un
// budget par cœur se cumulait.
func TestTextesPreparesBudgetCommunAuxProfils(t *testing.T) {
	budgetVide(t)
	a, _ := prepareLocal(t)
	b, _ := prepareLocal(t)
	creeNote(t, a, "", "A", "lorem")
	creeNote(t, b, "", "B", "lorem")
	cherche(t, a, "lorem", "")
	partA := tailleTextesPrepares.Load()
	if partA <= 0 || partA != a.textesPrepares.taille {
		t.Fatalf("part de A : %d, total %d", a.textesPrepares.taille, partA)
	}
	// Le reste du budget est pris : B ne garde rien, A garde le sien.
	tailleTextesPrepares.Store(budgetTextesPrepares - 10)
	if res := cherche(t, b, "lorem", ""); len(res.Results) != 1 {
		t.Fatalf("B : %+v", res)
	}
	if nbTextesGardes(b) != 0 || nbTextesGardes(a) != 1 {
		t.Errorf("gardés : A %d, B %d", nbTextesGardes(a), nbTextesGardes(b))
	}
}

// Budget plein : les textes dont la passe ne s'est pas servie (hors de la
// portée) laissent leur place à ceux de la portée cherchée.
func TestTextesPreparesEvinceHorsPortee(t *testing.T) {
	budgetVide(t)
	app, _ := prepareLocal(t)
	creeNote(t, app, "Ancien", "Vieux", "lorem")
	creeNote(t, app, "Courant", "Neuf", "lorem")
	cherche(t, app, "lorem", "Ancien")
	if nbTextesGardes(app) != 1 {
		t.Fatalf("après Ancien : %d", nbTextesGardes(app))
	}
	// Le budget est plein, texte d'Ancien compris : Courant ne tient qu'en
	// évinçant Ancien, de même taille.
	tailleTextesPrepares.Store(budgetTextesPrepares - 1)
	cherche(t, app, "lorem", "Courant")
	app.textesPrepares.mu.Lock()
	_, vieux := app.textesPrepares.textes["Ancien/Vieux.md"]
	_, neuf := app.textesPrepares.textes["Courant/Neuf.md"]
	app.textesPrepares.mu.Unlock()
	if vieux || !neuf {
		t.Errorf("gardés : Ancien %v, Courant %v", vieux, neuf)
	}
}

// OublierTextesPrepares rend toute la mémoire, et la recherche suivante
// trouve encore tout.
func TestOublierTextesPrepares(t *testing.T) {
	budgetVide(t)
	app, _ := prepareLocal(t)
	creeNote(t, app, "", "Carnet", "lorem")
	cherche(t, app, "lorem", "")
	app.OublierTextesPrepares()
	if nbTextesGardes(app) != 0 || tailleTextesPrepares.Load() != 0 || app.textesPrepares.taille != 0 {
		t.Fatalf("après oubli : %d textes, total %d", nbTextesGardes(app), tailleTextesPrepares.Load())
	}
	if res := cherche(t, app, "lorem", ""); len(res.Results) != 1 {
		t.Errorf("après oubli : %+v", res)
	}
}

// La déconnexion vide le cache : le texte gardé pour la recherche part avec.
func TestDisconnectOublieLesTextesPrepares(t *testing.T) {
	budgetVide(t)
	app, _ := prepareLocal(t)
	creeNote(t, app, "", "Carnet", "lorem secret")
	cherche(t, app, "secret", "")
	if nbTextesGardes(app) != 1 {
		t.Fatalf("avant : %d", nbTextesGardes(app))
	}
	if err := app.Disconnect(); err != nil {
		t.Fatal(err)
	}
	if nbTextesGardes(app) != 0 || tailleTextesPrepares.Load() != 0 {
		t.Errorf("après déconnexion : %d textes, total %d", nbTextesGardes(app), tailleTextesPrepares.Load())
	}
}

// Rattachement à un serveur sans adoption : les notes locales sont
// supprimées, et leur texte gardé pour la recherche part avec elles.
func TestAttachSansAdoptionOublieLesTextesPrepares(t *testing.T) {
	budgetVide(t)
	app, _ := prepareBranchement(t)
	if res := cherche(t, app, "soir", ""); len(res.Results) != 1 {
		t.Fatalf("avant : %+v", res)
	}
	if nbTextesGardes(app) == 0 {
		t.Fatalf("avant : aucun texte gardé")
	}
	attache(t, app, false)
	if nbTextesGardes(app) != 0 || tailleTextesPrepares.Load() != 0 || app.textesPrepares.taille != 0 {
		t.Errorf("après rattachement : %d textes, total %d", nbTextesGardes(app), tailleTextesPrepares.Load())
	}
}

// Deux lignes collées dans le champ : rien n'est trouvé, et surtout la passe
// ne panique pas (elle tuait l'application).
func TestSearchJSONRequeteSurDeuxLignes(t *testing.T) {
	app, _ := prepareLocal(t)
	creeNote(t, app, "", "Carnet", "lorem\nipsum")
	if res := cherche(t, app, "lorem\nipsum", ""); len(res.Results) != 0 {
		t.Errorf("réponse : %+v", res)
	}
	if res := cherche(t, app, "lorem", ""); len(res.Results) != 1 {
		t.Errorf("lorem : %+v", res)
	}
}

// Recherches en boucle pendant des écritures, renommages et suppressions :
// à lancer avec -race. Une fois au calme, la réponse reflète exactement
// l'état final, et aucun texte d'une note disparue n'est gardé.
func TestSearchJSONPendantDesEcritures(t *testing.T) {
	budgetVide(t)
	app, _ := prepareLocal(t)
	const nb = 40
	for i := 0; i < nb; i++ {
		creeNote(t, app, "", fmt.Sprintf("N%02d", i), "lorem ipsum")
	}
	stop := make(chan struct{})
	var wg sync.WaitGroup
	for g := 0; g < 3; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				select {
				case <-stop:
					return
				default:
				}
				_, _ = app.SearchJSON("ipsum", "")
				_, _ = app.SearchJSON("dolor", "")
			}
		}()
	}
	// Une note sur trois finit par « dolor été », les autres par « lorem ».
	for k := 0; k < 5*nb; k++ {
		chemin := fmt.Sprintf("N%02d.md", k%nb)
		texte := "lorem ipsum"
		if k%3 == 0 {
			texte = "dolor été"
		}
		if err := app.WriteNote(chemin, texte); err != nil {
			t.Fatal(err)
		}
		if k%17 == 0 {
			autre := fmt.Sprintf("R%02d.md", k%nb)
			if _, err := app.Rename(chemin, autre); err != nil {
				t.Fatal(err)
			}
			if _, err := app.Rename(autre, chemin); err != nil {
				t.Fatal(err)
			}
		}
	}
	if err := app.Delete("N05.md"); err != nil {
		t.Fatal(err)
	}
	close(stop)
	wg.Wait()

	attendu := 0
	for i := 0; i < nb; i++ {
		if i != 5 && (4*nb+i)%3 == 0 {
			attendu++
		}
	}
	// « ETE » : la casse et les accents repliés passent aussi par le cache.
	for _, q := range []string{"dolor", "ETE"} {
		if res := cherche(t, app, q, ""); len(res.Results) != attendu {
			t.Errorf("%s : %d résultats, attendu %d", q, len(res.Results), attendu)
		}
	}
	app.textesPrepares.mu.Lock()
	_, fantome := app.textesPrepares.textes["N05.md"]
	app.textesPrepares.mu.Unlock()
	if fantome || nbTextesGardes(app) != nb-1 {
		t.Errorf("textes gardés : %d, note supprimée gardée : %v", nbTextesGardes(app), fantome)
	}
}

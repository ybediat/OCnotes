package mobile

import (
	"encoding/json"
	"strings"
	"testing"
	"time"

	"github.com/ybediat/OpenNote/internal/config"
	"github.com/ybediat/OpenNote/internal/opencloud"
)

// prepare monte une application connectée à un serveur factice, avec un espace
// de travail et une note déjà synchronisée.
func prepare(t *testing.T) (*App, *fakeServer, string) {
	t.Helper()

	server := newFakeServer(t)
	dataDir := t.TempDir()

	app, err := NewApp(dataDir)
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := app.Connect(server.URL, fakeUser, fakeToken); err != nil {
		t.Fatalf("Connect: %v", err)
	}
	if err := app.SelectWorkspace(fakeSpaceID, "Notes"); err != nil {
		t.Fatalf("SelectWorkspace: %v", err)
	}
	return app, server, dataDir
}

func decodeJSON(t *testing.T, raw string, into any) {
	t.Helper()
	if err := json.Unmarshal([]byte(raw), into); err != nil {
		t.Fatalf("JSON illisible (%s): %v", strings.TrimSpace(raw), err)
	}
}

// Deux déclencheurs peuvent arriver en même temps (WorkManager et geste
// manuel). Le second attend la passe en cours, puis abandonne proprement si le
// délai d'annulation expire plutôt que de rejouer la file en parallèle.
func TestSyncJSONAttendUnePasseDejaEnCours(t *testing.T) {
	app, _, _ := prepare(t)

	app.syncPass <- struct{}{}
	defer func() { <-app.syncPass }()

	oldTimeout := syncPassTimeout
	syncPassTimeout = 10 * time.Millisecond
	defer func() { syncPassTimeout = oldTimeout }()

	raw, err := app.SyncJSON()
	if err != nil {
		t.Fatalf("SyncJSON: %v", err)
	}
	var result syncResult
	decodeJSON(t, raw, &result)
	if !strings.Contains(result.Error, "deadline exceeded") {
		t.Errorf("Error = %q, attente annulée attendue", result.Error)
	}
}

// Le scénario que le modèle local-first existe pour servir : ouvrir
// l'application sans réseau et retrouver ses notes.
//
// Connect ne peut pas y parvenir — il valide les identifiants auprès du
// serveur — d'où Restore, qui remonte la session depuis la configuration sans
// aucun appel réseau.
func TestRestoreOuvreLApplicationSansReseau(t *testing.T) {
	app, server, dataDir := prepare(t)

	if _, err := app.CreateNoteJSON("", "en cache", "# En cache\n"); err != nil {
		t.Fatalf("CreateNoteJSON: %v", err)
	}
	if _, err := app.SyncJSON(); err != nil {
		t.Fatalf("SyncJSON: %v", err)
	}

	// Le serveur devient injoignable, comme dans le métro.
	server.Close()

	offline, err := NewApp(dataDir)
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	// Connect échoue, c'est attendu : il fait un appel réseau.
	if err := offline.Connect(server.URL, fakeUser, fakeToken); err == nil {
		t.Fatal("Connect aurait dû échouer sans réseau")
	}

	// Restore, lui, doit réussir.
	if err := offline.Restore(fakeToken); err != nil {
		t.Fatalf("Restore sans réseau: %v", err)
	}

	raw, err := offline.ListFolderJSON("")
	if err != nil {
		t.Fatalf("ListFolderJSON hors connexion: %v", err)
	}

	var listing folderListing
	decodeJSON(t, raw, &listing)
	if !listing.FromCache {
		t.Error("le listing aurait dû être signalé comme venant du cache")
	}
	if len(listing.Entries) != 1 || listing.Entries[0].Display != "en cache" {
		t.Fatalf("entrées = %+v, attendu la note en cache", listing.Entries)
	}

	// Et la note doit s'ouvrir.
	content, err := offline.ReadNote("en cache.md")
	if err != nil {
		t.Fatalf("ReadNote hors connexion: %v", err)
	}
	if content != "# En cache\n" {
		t.Errorf("contenu = %q", content)
	}
}

func TestOIDCConnexionRenouvellementEtRestauration(t *testing.T) {
	server := newFakeServer(t)
	dataDir := t.TempDir()
	app, err := NewApp(dataDir)
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := app.ConnectOIDC(server.URL, "compte-oidc", fakeToken); err != nil {
		t.Fatalf("ConnectOIDC: %v", err)
	}
	if err := app.SelectWorkspace(fakeSpaceID, "Notes"); err != nil {
		t.Fatalf("SelectWorkspace: %v", err)
	}
	if err := app.UpdateOIDCAccessToken(fakeToken); err != nil {
		t.Fatalf("UpdateOIDCAccessToken: %v", err)
	}

	raw, err := app.StateJSON()
	if err != nil {
		t.Fatalf("StateJSON: %v", err)
	}
	var state appState
	decodeJSON(t, raw, &state)
	if state.AuthMode != "oidc" || state.Username != "compte-oidc" {
		t.Fatalf("état OIDC = %+v", state)
	}
	if state.IdentityKey == "" {
		t.Fatal("la clé d'identité OIDC est vide")
	}

	restored, err := NewApp(dataDir)
	if err != nil {
		t.Fatalf("NewApp restaurée: %v", err)
	}
	if err := restored.RestoreOIDC(fakeToken); err != nil {
		t.Fatalf("RestoreOIDC: %v", err)
	}
	if _, err := restored.ListFolderJSON(""); err != nil {
		t.Fatalf("ListFolderJSON après RestoreOIDC: %v", err)
	}
}

// Tant que chaque profil possède son propre cache, une reconnexion ne peut pas
// transformer silencieusement le profil courant en celui d'un autre compte.
// L'autre compte est un autre propriétaire LibreGraph : c'est lui, et non le
// mode d'authentification, qui fait l'identité.
func TestConnexionRefuseUnAutreProprietaireSansMuterLaSession(t *testing.T) {
	for nom, connecter := range map[string]func(*App, *fakeServer) error{
		"App Token": func(app *App, server *fakeServer) error {
			return app.Connect(server.URL, fakeUser, fakeToken)
		},
		"OIDC": func(app *App, server *fakeServer) error {
			return app.ConnectOIDC(server.URL, "autre-compte", fakeToken)
		},
	} {
		t.Run(nom, func(t *testing.T) {
			app, server, _ := prepare(t)
			ancienneLib, ancienneCfg := app.lib, app.cfg
			server.setOwner("55555555-5555-4555-8555-555555555555")

			err := connecter(app, server)
			if err == nil || ErrorCode(err.Error()) != CodeAccountMismatch {
				t.Fatalf("connexion d'un autre propriétaire = %v, ACCOUNT_MISMATCH attendu", err)
			}
			if app.lib != ancienneLib {
				t.Fatal("la bibliothèque active a changé malgré le refus")
			}
			if app.cfg != ancienneCfg {
				t.Fatalf("configuration mutée après refus: %+v", app.cfg)
			}
		})
	}
}

// Passer de l'App Token à OIDC ne change pas de compte : le cache, sa file
// d'attente et l'espace choisi doivent survivre au changement de méthode.
func TestMemeCompteAppTokenPuisOIDC(t *testing.T) {
	app, _, _ := prepare(t)
	cle := app.cfg.IdentityKey
	if cle == "" {
		t.Fatal("la clé d'identité App Token est vide")
	}

	if err := app.ConnectOIDC(app.cfg.ServerURL, "sub-oidc", fakeToken); err != nil {
		t.Fatalf("ConnectOIDC du même compte: %v", err)
	}
	if app.lib == nil || app.cfg.DriveID != fakeSpaceID {
		t.Fatalf("espace perdu au changement de méthode: %+v", app.cfg)
	}
	if app.cfg.EffectiveAuthMode() != config.AuthOIDC || app.cfg.IdentityKey != cle {
		t.Fatalf("configuration après ConnectOIDC: %+v", app.cfg)
	}
}

// La revalidation d'arrière-plan tourne pendant que l'utilisateur navigue
// déjà dans le cache : retenir le dernier dossier n'est pas changer de session.
func TestNaviguerPendantLaRevalidationNeLaFaitPasEchouer(t *testing.T) {
	app, server, dataDir := prepare(t)
	server.mu.Lock()
	server.surDAV = func() { app.rememberLastPath("sous-dossier") }
	server.mu.Unlock()

	if err := app.Connect(server.URL, fakeUser, fakeToken); err != nil {
		t.Fatalf("revalidation pendant la navigation: %v", err)
	}
	if app.cfg.LastPath != "sous-dossier" {
		t.Fatalf("LastPath = %q, le dossier consulté a été oublié", app.cfg.LastPath)
	}
	persistee, err := config.Load(dataDir)
	if err != nil {
		t.Fatalf("config.Load: %v", err)
	}
	if persistee.LastPath != "sous-dossier" {
		t.Fatalf("LastPath persisté = %q", persistee.LastPath)
	}
}

// Une vraie concurrence — une déconnexion pendant la connexion — reste
// refusée, et avec un code que l'interface sait lire.
func TestDeconnexionPendantLaConnexionEstSignalee(t *testing.T) {
	app, server, _ := prepare(t)
	server.mu.Lock()
	server.surDAV = func() {
		server.mu.Lock()
		server.surDAV = nil
		server.mu.Unlock()
		if err := app.Disconnect(); err != nil {
			t.Errorf("Disconnect: %v", err)
		}
	}
	server.mu.Unlock()

	err := app.Connect(server.URL, fakeUser, fakeToken)
	if err == nil || ErrorCode(err.Error()) != CodeSessionChanged {
		t.Fatalf("connexion pendant une déconnexion = %v, %s attendu", err, CodeSessionChanged)
	}
	if app.cfg.IsConnected() || app.lib != nil {
		t.Fatalf("la connexion a ressuscité une session déconnectée: %+v", app.cfg)
	}
}

func TestIdentiteStablePrimeSurLeLibelleDeConnexion(t *testing.T) {
	cle := identityKey("https://cloud.example.test", []opencloud.Drive{
		{Type: opencloud.DrivePersonal, OwnerID: "proprietaire"},
	})
	current := config.Config{
		Mode:        config.ModeServer,
		ServerURL:   "https://cloud.example.test",
		Username:    "ancien-login",
		IdentityKey: cle,
	}

	if err := requireSameAccount(current, "https://cloud.example.test", "nouveau-login", config.AuthOIDC, cle); err != nil {
		t.Fatalf("le même compte avec un autre login et une autre méthode a été refusé: %v", err)
	}
	autre := identityKey("https://cloud.example.test", []opencloud.Drive{
		{Type: opencloud.DrivePersonal, OwnerID: "autre"},
	})
	if err := requireSameAccount(current, "https://cloud.example.test", "ancien-login", config.AuthAppToken, autre); err == nil || ErrorCode(err.Error()) != CodeAccountMismatch {
		t.Fatalf("autre identité = %v, ACCOUNT_MISMATCH attendu", err)
	}
}

// Sans clé exploitable des deux côtés, la comparaison retombe sur l'URL, le
// login et la méthode. Une clé d'un autre format compte comme absente.
// Le login App Token et, pire, le subject OIDC ne disent pas qui est le
// compte : l'interface affiche le nom que LibreGraph donne à l'utilisateur.
func TestConnexionRetientLeNomDuCompte(t *testing.T) {
	app, server, dataDir := prepare(t)
	if app.cfg.DisplayName != fakeDisplayName {
		t.Fatalf("DisplayName = %q, %q attendu", app.cfg.DisplayName, fakeDisplayName)
	}

	raw, err := app.StateJSON()
	if err != nil {
		t.Fatalf("StateJSON: %v", err)
	}
	var state appState
	decodeJSON(t, raw, &state)
	if state.DisplayName != fakeDisplayName {
		t.Fatalf("state.displayName = %q", state.DisplayName)
	}

	// Un serveur qui ne répond pas à /me ne bloque pas la connexion, et le
	// nom déjà connu reste.
	server.mu.Lock()
	server.sansMe = true
	server.mu.Unlock()
	if err := app.ConnectOIDC(server.URL, "sub-oidc", fakeToken); err != nil {
		t.Fatalf("connexion sans /me: %v", err)
	}
	persistee, err := config.Load(dataDir)
	if err != nil {
		t.Fatalf("config.Load: %v", err)
	}
	if persistee.DisplayName != fakeDisplayName {
		t.Fatalf("nom perdu faute de /me: %q", persistee.DisplayName)
	}
}

func TestSansCleComparableLeReplieCompareLeLogin(t *testing.T) {
	current := config.Config{
		Mode:        config.ModeServer,
		ServerURL:   "https://cloud.example.test",
		Username:    "alice",
		IdentityKey: "v1:format-abandonne",
	}
	cle := identityKey("https://cloud.example.test", []opencloud.Drive{
		{Type: opencloud.DrivePersonal, OwnerID: "proprietaire"},
	})

	if err := requireSameAccount(current, "https://cloud.example.test", "alice", config.AuthAppToken, cle); err != nil {
		t.Fatalf("clé d'un ancien format, même login: %v", err)
	}
	if err := requireSameAccount(current, "https://cloud.example.test", "bob", config.AuthAppToken, cle); err == nil || ErrorCode(err.Error()) != CodeAccountMismatch {
		t.Fatalf("clé d'un ancien format, autre login = %v, ACCOUNT_MISMATCH attendu", err)
	}
}

// Une note évincée reste dans l'inventaire, se retélécharge quand le serveur
// répond, et ne doit jamais s'ouvrir comme une note vide sans réseau.
func TestNoteEvinceeRelueEnLignePuisSignaleeHorsLigne(t *testing.T) {
	app, server, dataDir := prepare(t)

	if _, err := app.CreateNoteJSON("", "ancienne", "aaaa"); err != nil {
		t.Fatalf("création ancienne: %v", err)
	}
	if _, err := app.CreateNoteJSON("", "récente", "bbbb"); err != nil {
		t.Fatalf("création récente: %v", err)
	}
	if err := app.SetCacheQuota(4); err != nil {
		t.Fatalf("SetCacheQuota: %v", err)
	}
	if _, _, ok := app.cache.Get("ancienne.md"); ok {
		t.Fatal("ancienne.md aurait dû être évincée")
	}

	content, err := app.ReadNote("ancienne.md")
	if err != nil {
		t.Fatalf("relecture réseau: %v", err)
	}
	if content != "aaaa" {
		t.Errorf("contenu re-téléchargé = %q", content)
	}

	// On évince à nouveau la note, puis un nouveau processus démarre sans
	// serveur : le nom reste visible, mais son contenu est explicitement absent.
	if err := app.SetCacheQuota(4); err != nil {
		t.Fatalf("seconde éviction: %v", err)
	}
	server.Close()
	offline, err := NewApp(dataDir)
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := offline.Restore(fakeToken); err != nil {
		t.Fatalf("Restore: %v", err)
	}
	if _, err := offline.ReadNote("récente.md"); err == nil {
		t.Fatal("une note évincée hors connexion devrait être signalée")
	} else if code := ErrorCode(err.Error()); code != "CONTENT_NOT_CACHED" {
		t.Errorf("code = %q, attendu CONTENT_NOT_CACHED (erreur: %v)", code, err)
	}
}

// Une écriture hors connexion ne doit jamais échouer, et doit survivre à la
// fermeture de l'application.
func TestEcritureHorsConnexionPuisSynchronisation(t *testing.T) {
	app, server, dataDir := prepare(t)

	if _, err := app.CreateNoteJSON("", "brouillon", "initial"); err != nil {
		t.Fatalf("CreateNoteJSON: %v", err)
	}
	if _, err := app.SyncJSON(); err != nil {
		t.Fatalf("SyncJSON: %v", err)
	}

	server.Close()

	offline, err := NewApp(dataDir)
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := offline.Restore(fakeToken); err != nil {
		t.Fatalf("Restore: %v", err)
	}

	// L'écriture n'atteint que le cache : pas d'erreur réseau possible.
	if err := offline.WriteNote("brouillon.md", "écrit dans le métro"); err != nil {
		t.Fatalf("WriteNote hors connexion: %v", err)
	}
	if offline.PendingCount() != 1 {
		t.Errorf("PendingCount = %d, attendu 1", offline.PendingCount())
	}

	// Une passe de synchronisation sans réseau décrit l'échec sans lever
	// d'exception, et conserve la file.
	raw, err := offline.SyncJSON()
	if err != nil {
		t.Fatalf("SyncJSON ne doit pas échouer sur une panne réseau: %v", err)
	}
	var result syncResult
	decodeJSON(t, raw, &result)
	if result.Error == "" {
		t.Error("la panne réseau aurait dû être décrite dans le champ error")
	}
	if result.Remaining != 1 {
		t.Errorf("Remaining = %d, attendu 1", result.Remaining)
	}
	if offline.PendingCount() != 1 {
		t.Error("l'opération en attente a été perdue")
	}
}

// Un dossier réellement vide, consulté hors connexion, doit s'afficher vide et
// non remonter l'erreur réseau.
func TestListingHorsConnexionDossierVide(t *testing.T) {
	app, server, dataDir := prepare(t)

	if _, err := app.CreateNoteJSON("", "ailleurs", "x"); err != nil {
		t.Fatalf("CreateNoteJSON: %v", err)
	}
	if _, err := app.CreateFolderJSON("", "Vide"); err != nil {
		t.Fatalf("CreateFolderJSON: %v", err)
	}
	if _, err := app.SyncJSON(); err != nil {
		t.Fatalf("SyncJSON: %v", err)
	}

	server.Close()

	offline, err := NewApp(dataDir)
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := offline.Restore(fakeToken); err != nil {
		t.Fatalf("Restore: %v", err)
	}

	raw, err := offline.ListFolderJSON("Vide")
	if err != nil {
		t.Fatalf("ListFolderJSON sur un dossier vide hors connexion: %v", err)
	}

	var listing folderListing
	decodeJSON(t, raw, &listing)
	if !listing.FromCache {
		t.Error("FromCache devrait être vrai")
	}
	if len(listing.Entries) != 0 {
		t.Errorf("entrées = %+v, attendu aucune", listing.Entries)
	}
}

// Le contrat annonce des tableaux : encoding/json sérialise une slice nulle en
// « null », ce que Kotlin devrait alors gérer comme un second cas.
func TestLesTableauxNeSontJamaisNull(t *testing.T) {
	app, _, _ := prepare(t)

	raw, err := app.ListFolderJSON("")
	if err != nil {
		t.Fatalf("ListFolderJSON: %v", err)
	}
	if strings.Contains(raw, `"entries":null`) {
		t.Errorf("entries sérialisé en null: %s", raw)
	}

	raw, err = app.SyncJSON()
	if err != nil {
		t.Fatalf("SyncJSON: %v", err)
	}
	if strings.Contains(raw, `"conflicts":null`) {
		t.Errorf("conflicts sérialisé en null: %s", raw)
	}

	raw, err = app.ListDrivesJSON()
	if err != nil {
		t.Fatalf("ListDrivesJSON: %v", err)
	}
	if raw == "null" {
		t.Error("la liste des espaces est sérialisée en null")
	}
}

func TestRestoreSansEspaceEnregistre(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := app.Restore("un-token"); err == nil {
		t.Error("Restore aurait dû échouer sans espace enregistré")
	}
}

// Une adresse en http:// est refusée avant tout appel réseau, et le refus doit
// porter le code qu'Android sait traduire, pour les deux modes de connexion.
func TestConnectHTTPEstCategorise(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	for nom, connecter := range map[string]func() error{
		"App Token": func() error { return app.Connect("http://cloud.exemple.fr", "alice", "un-token") },
		"OIDC":      func() error { return app.ConnectOIDC("http://cloud.exemple.fr", "alice", "un-jeton") },
	} {
		err := connecter()
		if err == nil {
			t.Errorf("%s : une adresse http:// aurait dû être refusée", nom)
			continue
		}
		if got := ErrorCode(err.Error()); got != "SERVER_URL_INVALID" {
			t.Errorf("%s : ErrorCode(%q) = %q, attendu SERVER_URL_INVALID", nom, err.Error(), got)
		}
	}
}

// Un token invalide doit être reconnaissable par sa catégorie, jamais par le
// texte français du message.
func TestTokenInvalideEstCategorise(t *testing.T) {
	server := newFakeServer(t)

	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	err = app.Connect(server.URL, fakeUser, "mauvais-token")
	if err == nil {
		t.Fatal("Connect aurait dû échouer")
	}
	if !IsAuthError(err.Error()) {
		t.Errorf("IsAuthError(%q) = false", err.Error())
	}
	if got := ErrorCode(err.Error()); got != "AUTH" {
		t.Errorf("ErrorCode = %q, attendu AUTH", got)
	}
}

// Une synchronisation refusée pour cause de token expiré doit être signalée
// comme telle : réessayer indéfiniment ne servirait à rien.
func TestSyncSignaleLaCategorieDErreur(t *testing.T) {
	app, server, dataDir := prepare(t)

	if _, err := app.CreateNoteJSON("", "note", "v1"); err != nil {
		t.Fatalf("CreateNoteJSON: %v", err)
	}
	if _, err := app.SyncJSON(); err != nil {
		t.Fatalf("SyncJSON: %v", err)
	}

	// On remonte la session avec un token que le serveur refuse.
	expired, err := NewApp(dataDir)
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := expired.Restore("token-expire"); err != nil {
		t.Fatalf("Restore: %v", err)
	}
	if err := expired.WriteNote("note.md", "v2"); err != nil {
		t.Fatalf("WriteNote: %v", err)
	}

	raw, err := expired.SyncJSON()
	if err != nil {
		t.Fatalf("SyncJSON: %v", err)
	}
	var result syncResult
	decodeJSON(t, raw, &result)

	if result.ErrorCode != "AUTH" {
		t.Errorf("ErrorCode = %q, attendu AUTH (message: %s)", result.ErrorCode, result.Error)
	}
	_ = server
}

// Après SelectWorkspace, la configuration doit contenir de quoi remonter la
// session sans réseau.
func TestConfigurationPermetLeDemarrageHorsConnexion(t *testing.T) {
	app, _, _ := prepare(t)

	raw, err := app.StateJSON()
	if err != nil {
		t.Fatalf("StateJSON: %v", err)
	}
	var state appState
	decodeJSON(t, raw, &state)

	if !state.HasWorkspace {
		t.Fatal("HasWorkspace devrait être vrai")
	}
	if state.DriveID != fakeSpaceID {
		t.Errorf("DriveID = %q", state.DriveID)
	}
}

func TestParcoursCompletSurServeurFactice(t *testing.T) {
	app, _, _ := prepare(t)

	var created noteRef
	raw, err := app.CreateNoteJSON("", "Réunion du 15", "# Réunion\n")
	if err != nil {
		t.Fatalf("CreateNoteJSON: %v", err)
	}
	decodeJSON(t, raw, &created)
	if created.Name != "Réunion du 15.md" {
		t.Errorf("Name = %q", created.Name)
	}

	if err := app.WriteNote(created.Path, "# Réunion\n\n- [x] salle réservée 😀\n"); err != nil {
		t.Fatalf("WriteNote: %v", err)
	}

	var sync syncResult
	raw, err = app.SyncJSON()
	if err != nil {
		t.Fatalf("SyncJSON: %v", err)
	}
	decodeJSON(t, raw, &sync)
	if sync.Error != "" {
		t.Fatalf("erreur de synchronisation: %s", sync.Error)
	}
	if sync.Pushed < 1 {
		t.Errorf("Pushed = %d", sync.Pushed)
	}

	newPath, err := app.Rename(created.Path, "Réunion reportée")
	if err != nil {
		t.Fatalf("Rename: %v", err)
	}
	if newPath != "Réunion reportée.md" {
		t.Errorf("chemin après renommage = %q", newPath)
	}
	if err := app.Delete(newPath); err != nil {
		t.Fatalf("Delete: %v", err)
	}
}

func TestApplyFormatJSON(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	req, _ := json.Marshal(formatRequest{Text: "été 😀 mot", Start: 7, End: 10, Action: "bold"})
	raw, err := app.ApplyFormatJSON(string(req))
	if err != nil {
		t.Fatalf("ApplyFormatJSON: %v", err)
	}

	var got formatResult
	decodeJSON(t, raw, &got)
	if got.Text != "été 😀 **mot**" {
		t.Errorf("texte = %q", got.Text)
	}

	if _, err := app.ApplyFormatJSON(`{"action":"inexistante"}`); err == nil {
		t.Error("une action inconnue devrait produire une erreur")
	}
	if _, err := app.ApplyFormatJSON("pas du json"); err == nil {
		t.Error("un JSON invalide devrait produire une erreur")
	}
}

// L'aperçu est une fonction pure : aucun espace de travail n'est ouvert ici.
//
// C'est ce qui le rend utilisable hors connexion et sur un brouillon jamais
// enregistré — l'interface passe le texte qu'elle a déjà sous les yeux.
func TestRenderNoteJSONMarkdown(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	raw, err := app.RenderNoteJSON("note.md", "# Titre\n\né😀 **gras**\n")
	if err != nil {
		t.Fatalf("RenderNoteJSON: %v", err)
	}

	var blocks []noteBlock
	decodeJSON(t, raw, &blocks)
	if len(blocks) != 2 {
		t.Fatalf("%d blocs, 2 attendus: %+v", len(blocks), blocks)
	}
	if b := blocks[0]; b.Kind != "heading" || b.Level != 1 || b.Text != "Titre" {
		t.Errorf("bloc 0 = %+v", b)
	}

	b := blocks[1]
	if b.Kind != "paragraph" || b.Text != "é😀 gras" {
		t.Fatalf("bloc 1 = %+v", b)
	}
	if len(b.Spans) != 1 {
		t.Fatalf("%d spans, 1 attendu: %+v", len(b.Spans), b.Spans)
	}
	// Bornes en unités UTF-16 : « é » 1, « 😀 » 2, espace 1. En octets, la
	// frontière livrerait {7, 11} et Compose graisserait au mauvais endroit.
	if s := b.Spans[0]; s.Style != "bold" || s.Start != 4 || s.End != 8 {
		t.Errorf("span = %+v, attendu {4, 8, bold}", s)
	}
}

// La position d'une case traverse la frontière en unités UTF-16 du texte
// reçu : c'est là que l'aperçu écrira le « x ».
func TestRenderNoteJSONPositionDesCases(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	raw, err := app.RenderNoteJSON("note.md", "😀\n\n- [ ] pain\n")
	if err != nil {
		t.Fatalf("RenderNoteJSON: %v", err)
	}
	if !strings.Contains(raw, `"source":6`) {
		t.Errorf("JSON = %s ; attendu \"source\":6 sur la tâche", raw)
	}
	var blocks []noteBlock
	decodeJSON(t, raw, &blocks)
	if len(blocks) != 2 || blocks[1].Kind != "task" || blocks[1].Source == nil || *blocks[1].Source != 6 {
		t.Fatalf("blocs = %+v", blocks)
	}

	// Un texte que le décodage modifie (fins de ligne, BOM) n'a plus les
	// positions de celui que Kotlin a sous la main : aucune n'est émise,
	// plutôt qu'une position qui ferait écrire à côté de la case.
	raw, err = app.RenderNoteJSON("note.md", "titre\r\n\r\n- [ ] pain\r\n")
	if err != nil {
		t.Fatalf("RenderNoteJSON: %v", err)
	}
	if strings.Contains(raw, `"source"`) {
		t.Errorf("JSON = %s ; aucune position attendue sur un texte en CRLF", raw)
	}
}

// C'est le nom qui décide de l'interprétation, pas le contenu.
func TestRenderNoteJSONTexteBrut(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	source := "# pas un titre\n- pas une puce"

	raw, err := app.RenderNoteJSON("note.txt", source)
	if err != nil {
		t.Fatalf("RenderNoteJSON: %v", err)
	}
	var brut []noteBlock
	decodeJSON(t, raw, &brut)
	if len(brut) != 1 {
		t.Fatalf("%d blocs pour un .txt, 1 attendu: %+v", len(brut), brut)
	}
	if brut[0].Kind != "plain" || brut[0].Text != source {
		t.Errorf("bloc = %+v, attendu le contenu inchangé", brut[0])
	}

	// Le même contenu sous un nom .md est interprété : sans quoi le test
	// ci-dessus passerait aussi avec un moteur qui ne rend jamais rien.
	raw, err = app.RenderNoteJSON("note.md", source)
	if err != nil {
		t.Fatalf("RenderNoteJSON: %v", err)
	}
	var md []noteBlock
	decodeJSON(t, raw, &md)
	if len(md) != 2 || md[0].Kind != "heading" || md[1].Kind != "bullet" {
		t.Errorf("blocs pour un .md = %+v, attendu un titre puis une puce", md)
	}
}

// L'aller-retour complet, tel que l'interface l'exécute.
//
// C'est le chemin qui peut détruire une note : si l'interface enregistre le
// texte allégé au lieu du texte restitué, l'image disparaît de la vraie note,
// sur le serveur, sans message. Le test le rejoue de bout en bout.
func TestPrepareEditJSONAllerRetour(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	source := "# Photo\n\n![vacances](data:image/jpeg;base64," +
		strings.Repeat("A", 60000) + ")\n\nUne légende.\n"

	raw, err := app.PrepareEditJSON("note.md", source)
	if err != nil {
		t.Fatalf("PrepareEditJSON: %v", err)
	}
	var prepare preparedEdit
	decodeJSON(t, raw, &prepare)

	if !prepare.Editable {
		t.Errorf("la note allégée devrait être modifiable, plus long mot = %d", prepare.LongestWord)
	}
	if strings.Contains(prepare.Text, "base64") {
		t.Fatal("la donnée est restée dans le texte confié au champ de saisie")
	}
	if len(prepare.Images) != 1 {
		t.Fatalf("%d images retirées, 1 attendue", len(prepare.Images))
	}

	imagesJSON, _ := json.Marshal(prepare.Images)
	restitue, err := app.RestoreImages(prepare.Text, string(imagesJSON))
	if err != nil {
		t.Fatalf("RestoreImages: %v", err)
	}
	if restitue != source {
		t.Error("le contenu restitué diffère de l'original : la note serait écrasée")
	}
}

// L'aller-retour tel que l'interface l'exécute avec une session d'édition :
// les images ne quittent jamais Go, et la note écrite est l'original.
func TestOpenEditJSONAllerRetour(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := app.StartLocal(); err != nil {
		t.Fatalf("StartLocal: %v", err)
	}

	source := "# Photo\n\n![vacances](data:image/jpeg;base64," +
		strings.Repeat("A", 60000) + ")\n\nUne légende.\n"

	raw, err := app.OpenEditJSON("note.md", source)
	if err != nil {
		t.Fatalf("OpenEditJSON: %v", err)
	}
	if strings.Contains(raw, "base64") {
		t.Fatal("la donnée a traversé la frontière")
	}
	var ouverte openedEdit
	decodeJSON(t, raw, &ouverte)
	if ouverte.Session == "" || !ouverte.Editable || ouverte.Title != "Photo" {
		t.Fatalf("ouverture = %+v, attendu une session, modifiable, titre « Photo »", ouverte)
	}

	modifie := strings.Replace(ouverte.Text, "Une légende.", "Une autre légende.", 1)
	if err := app.WriteEditedNote(ouverte.Session, "note.md", modifie); err != nil {
		t.Fatalf("WriteEditedNote: %v", err)
	}
	lu, err := app.ReadNote("note.md")
	if err != nil {
		t.Fatalf("ReadNote: %v", err)
	}
	attendu := strings.Replace(source, "Une légende.", "Une autre légende.", 1)
	if lu != attendu {
		t.Errorf("note écrite sans son image restituée (%d octets, %d attendus)", len(lu), len(attendu))
	}
}

// Une session fermée ou inconnue ne doit jamais écrire le texte à jetons.
func TestWriteEditedNoteRefuseUneSessionInconnue(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := app.StartLocal(); err != nil {
		t.Fatalf("StartLocal: %v", err)
	}
	source := "![x](data:image/png;base64," + strings.Repeat("B", 60000) + ")\n"
	if err := app.WriteNote("note.md", source); err != nil {
		t.Fatalf("WriteNote: %v", err)
	}

	raw, err := app.OpenEditJSON("note.md", source)
	if err != nil {
		t.Fatalf("OpenEditJSON: %v", err)
	}
	var ouverte openedEdit
	decodeJSON(t, raw, &ouverte)
	app.CloseEdit(ouverte.Session)

	for _, session := range []string{ouverte.Session, "edit-inconnue"} {
		if err := app.WriteEditedNote(session, "note.md", ouverte.Text); err == nil {
			t.Errorf("session %q : écriture acceptée", session)
		}
	}
	lu, err := app.ReadNote("note.md")
	if err != nil {
		t.Fatalf("ReadNote: %v", err)
	}
	if lu != source {
		t.Error("la note a été remplacée par son texte à jetons")
	}
}

// Sans image, pas de session : le texte s'écrit tel quel.
func TestOpenEditJSONSansImageSansSession(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	if err := app.StartLocal(); err != nil {
		t.Fatalf("StartLocal: %v", err)
	}
	raw, err := app.OpenEditJSON("note.md", "# Note\n\nRien.\n")
	if err != nil {
		t.Fatalf("OpenEditJSON: %v", err)
	}
	var ouverte openedEdit
	decodeJSON(t, raw, &ouverte)
	if ouverte.Session != "" {
		t.Errorf("session %q ouverte pour une note sans image", ouverte.Session)
	}
	if err := app.WriteEditedNote("", "note.md", "# Note\n\nModifiée.\n"); err != nil {
		t.Fatalf("WriteEditedNote: %v", err)
	}
	if lu, _ := app.ReadNote("note.md"); lu != "# Note\n\nModifiée.\n" {
		t.Errorf("lu %q", lu)
	}
	if len(app.edits) != 0 {
		t.Errorf("%d sessions retenues", len(app.edits))
	}
}

// Un fichier sans image traverse sans être touché, et « images » reste un
// tableau — jamais null, comme le reste du contrat.
func TestPrepareEditJSONSansImage(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	source := "# Note\n\nRien de spécial.\n"
	raw, err := app.PrepareEditJSON("note.md", source)
	if err != nil {
		t.Fatalf("PrepareEditJSON: %v", err)
	}
	if !strings.Contains(raw, `"images":[]`) {
		t.Errorf("images devrait être un tableau vide, pas null: %s", raw)
	}

	var prepare preparedEdit
	decodeJSON(t, raw, &prepare)
	if prepare.Text != source || !prepare.Editable {
		t.Errorf("prepare = %+v, attendu le contenu inchangé et modifiable", prepare)
	}
}

// Un mot démesuré qui n'est pas une image ferme quand même l'édition.
func TestPrepareEditJSONMotDemesureResteNonModifiable(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	source := "début\n" + strings.Repeat("z", 50000) + "\nfin\n"
	for _, nom := range []string{"note.md", "note.txt"} {
		raw, err := app.PrepareEditJSON(nom, source)
		if err != nil {
			t.Fatalf("PrepareEditJSON(%s): %v", nom, err)
		}
		var prepare preparedEdit
		decodeJSON(t, raw, &prepare)

		if prepare.Editable {
			t.Errorf("%s : la note devrait être en lecture seule", nom)
		}
		if prepare.Text != source {
			t.Errorf("%s : le contenu a été modifié alors qu'il n'y avait rien à extraire", nom)
		}
	}
}

// Le plan doit voir exactement les titres que l'aperçu voit : même texte,
// même niveau, même position. Un `#` dans un bloc de code n'en est pas un.
func TestOutlineNoteJSONMemesTitresQueLeRendu(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}

	contenu := "😀 intro\n\n## Deux **gras**\n\n```\n# pas un titre\n```\n\n| a |\n|---|\n| 1 |\n\n#### Quatre\n\nSetext\n======\n"
	rendu, err := app.RenderNoteJSON("note.md", contenu)
	if err != nil {
		t.Fatalf("RenderNoteJSON: %v", err)
	}
	var blocs []noteBlock
	decodeJSON(t, rendu, &blocs)
	var attendus []noteBlock
	for _, b := range blocs {
		if b.Kind == "heading" {
			attendus = append(attendus, noteBlock{Kind: b.Kind, Text: b.Text, Level: b.Level, Source: b.Source})
		}
	}

	raw, err := app.OutlineNoteJSON("note.md", contenu)
	if err != nil {
		t.Fatalf("OutlineNoteJSON: %v", err)
	}
	var titres []noteBlock
	decodeJSON(t, raw, &titres)

	if len(titres) != 3 || len(attendus) != 3 {
		t.Fatalf("titres = %+v ; attendus = %+v", titres, attendus)
	}
	for i := range titres {
		g, w := titres[i], attendus[i]
		if g.Kind != w.Kind || g.Text != w.Text || g.Level != w.Level || g.Source == nil || w.Source == nil || *g.Source != *w.Source || len(g.Spans) != 0 {
			t.Errorf("titre %d = %+v (source %v), attendu %+v (source %v)", i, g, g.Source, w, w.Source)
		}
	}
	// « 😀 intro\n\n## » : 2 + 6 + 2 unités UTF-16, puis « ## ».
	if *titres[0].Source != 13 {
		t.Errorf("source du premier titre = %d, attendu 13", *titres[0].Source)
	}
}

func TestOutlineNoteJSONSansTitreRendUnTableauVide(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	for _, nom := range []string{"note.md", "notes.txt"} {
		raw, err := app.OutlineNoteJSON(nom, "# dièse\n\ntexte\n")
		if err != nil {
			t.Fatalf("OutlineNoteJSON(%s): %v", nom, err)
		}
		if nom == "notes.txt" && raw != "[]" {
			t.Errorf("%s : %s ; un .txt n'a pas de titre", nom, raw)
		}
	}
	if _, err := app.OutlineNoteJSON("doc.docx", "x"); err == nil {
		t.Error("un document doit être refusé, comme pour RenderNoteJSON")
	}
}

// La carte des balises traverse en binaire ; un fichier texte n'en a pas, et un
// document ne passe pas par une chaîne.
func TestVisualMap(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatalf("NewApp: %v", err)
	}
	for nom, attendu := range map[string]byte{"note.md": 2, "note.txt": 0} {
		b, err := app.VisualMap(nom, "**a**")
		if err != nil {
			t.Fatalf("VisualMap(%s): %v", nom, err)
		}
		// Version, puis nombre d'éléments et de marques, sur quatre octets.
		if len(b) < 12 || b[0] != 1 || b[4] != attendu || b[8] != attendu {
			t.Errorf("VisualMap(%s) : en-tête inattendu %v", nom, b[:min(len(b), 12)])
		}
	}
	if _, err := app.VisualMap("doc.docx", "x"); err == nil {
		t.Error("un document devrait être refusé")
	}
}

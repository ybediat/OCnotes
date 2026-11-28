package store

import (
	"context"
	"testing"
	"time"
)

var jadis = time.Date(2026, 8, 20, 9, 0, 0, 0, time.UTC)

// cheminsIndex liste l'inventaire, dans l'ordre où le cache le rend.
func cheminsIndex(s *Store) []string {
	out := make([]string, 0)
	for _, k := range s.Index() {
		out = append(out, k.Path)
	}
	return out
}

func contient(liste []string, cible string) bool {
	for _, v := range liste {
		if v == cible {
			return true
		}
	}
	return false
}

func TestIndexVideAvantToutInventaire(t *testing.T) {
	s := newStore(t)
	if s.HasIndex() {
		t.Error("HasIndex vrai avant tout inventaire")
	}
	if got := cheminsIndex(s); len(got) != 0 {
		t.Errorf("inventaire = %v, attendu vide", got)
	}
}

func TestSetIndexPuisIndex(t *testing.T) {
	s := newStore(t)

	err := s.SetIndex([]Known{
		{Path: "a.md", Size: 10, ModTime: jadis},
		{Path: "dossier/b.md", Size: 20, ModTime: jadis},
	}, []string{"dossier"})
	if err != nil {
		t.Fatalf("SetIndex: %v", err)
	}

	if !s.HasIndex() {
		t.Error("HasIndex faux après un inventaire")
	}
	attendu := []string{"a.md", "dossier/b.md"}
	if got := cheminsIndex(s); len(got) != 2 || got[0] != attendu[0] || got[1] != attendu[1] {
		t.Errorf("inventaire = %v, attendu %v", got, attendu)
	}
	if got := s.Folders(); len(got) != 1 || got[0] != "dossier" {
		t.Errorf("dossiers = %v, attendu [dossier]", got)
	}
}

// LA règle. L'inventaire du serveur retarde de ~1,3 s sur une écriture : s'il
// écrasait l'état local, la note qu'on vient de créer disparaîtrait de la
// liste, et l'application aurait l'air d'avoir perdu le travail.
func TestSetIndexNEffacePasUneNoteEcriteLocalement(t *testing.T) {
	s := newStore(t)

	if err := s.Put("toute-neuve.md", []byte("# Toute neuve\n")); err != nil {
		t.Fatalf("Put: %v", err)
	}

	// L'inventaire arrive du serveur sans elle : elle vient d'être écrite.
	if err := s.SetIndex([]Known{{Path: "ancienne.md", Size: 5, ModTime: jadis}}, nil); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}

	if got := cheminsIndex(s); !contient(got, "toute-neuve.md") {
		t.Fatalf("la note écrite localement a disparu de l'inventaire : %v", got)
	}
}

// Symétrique : une suppression pas encore poussée ne doit pas ressusciter.
func TestSetIndexNeRessuscitePasUneNoteSupprimee(t *testing.T) {
	s := newStore(t)

	if err := s.SetIndex([]Known{{Path: "a.md", Size: 1, ModTime: jadis}}, nil); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}
	if err := s.Delete("a.md"); err != nil {
		t.Fatalf("Delete: %v", err)
	}

	// Le serveur la voit encore : la suppression n'est pas encore partie.
	if err := s.SetIndex([]Known{{Path: "a.md", Size: 1, ModTime: jadis}}, nil); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}

	if got := cheminsIndex(s); contient(got, "a.md") {
		t.Fatalf("note supprimée localement revenue dans l'inventaire : %v", got)
	}
}

// Un dossier vide créé hors connexion n'existe nulle part ailleurs que dans le
// cache : un inventaire distant ne doit pas l'emporter.
func TestSetIndexConserveUnDossierCreeHorsConnexion(t *testing.T) {
	s := newStore(t)

	if err := s.EnsureFolder("brouillons"); err != nil {
		t.Fatalf("EnsureFolder: %v", err)
	}
	if err := s.SetIndex(nil, []string{"Projets"}); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}

	dossiers := s.Folders()
	if !contient(dossiers, "brouillons") {
		t.Errorf("dossier créé hors connexion perdu : %v", dossiers)
	}
	if !contient(dossiers, "Projets") {
		t.Errorf("dossier du serveur absent : %v", dossiers)
	}
}

// Une note modifiée après le dernier inventaire doit apparaître avec sa date
// locale, sans attendre l'inventaire suivant.
func TestIndexPrefereLEtatLocalQuandIlEstPlusFrais(t *testing.T) {
	s := newStore(t)

	if err := s.SetIndex([]Known{{Path: "a.md", Size: 3, ModTime: jadis}}, nil); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}
	if err := s.Put("a.md", []byte("beaucoup plus long qu'avant")); err != nil {
		t.Fatalf("Put: %v", err)
	}

	for _, k := range s.Index() {
		if k.Path != "a.md" {
			continue
		}
		if k.Size == 3 {
			t.Error("taille du serveur conservée alors que le cache est plus frais")
		}
		if !k.ModTime.After(jadis) {
			t.Errorf("date = %v, attendue postérieure à %v", k.ModTime, jadis)
		}
		return
	}
	t.Fatal("a.md absente de l'inventaire")
}

// L'inventaire est la seule chose qui rende la liste plate utilisable au
// démarrage hors connexion : il doit survivre à la fermeture.
func TestIndexSurvitALaReouverture(t *testing.T) {
	dir := t.TempDir()

	s, err := Open(dir)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	if err := s.SetIndex([]Known{{Path: "a.md", Size: 7, ModTime: jadis}}, []string{"d"}); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}

	relu, err := Open(dir)
	if err != nil {
		t.Fatalf("réouverture: %v", err)
	}
	if !relu.HasIndex() {
		t.Error("HasIndex faux après réouverture")
	}
	if got := cheminsIndex(relu); len(got) != 1 || got[0] != "a.md" {
		t.Errorf("inventaire relu = %v, attendu [a.md]", got)
	}
	if got := relu.Folders(); len(got) != 1 || got[0] != "d" {
		t.Errorf("dossiers relus = %v, attendu [d]", got)
	}
}

func TestIndexSuitRenommageEtSuppression(t *testing.T) {
	s := newStore(t)

	err := s.SetIndex([]Known{
		{Path: "dossier/a.md", Size: 1, ModTime: jadis},
		{Path: "dossier/b.md", Size: 1, ModTime: jadis},
	}, []string{"dossier"})
	if err != nil {
		t.Fatalf("SetIndex: %v", err)
	}

	if err := s.RenameLocal("dossier/a.md", "dossier/renommee.md"); err != nil {
		t.Fatalf("RenameLocal: %v", err)
	}
	got := cheminsIndex(s)
	if contient(got, "dossier/a.md") || !contient(got, "dossier/renommee.md") {
		t.Errorf("renommage non suivi dans l'inventaire : %v", got)
	}

	if err := s.Forget("dossier/b.md"); err != nil {
		t.Fatalf("Forget: %v", err)
	}
	if got := cheminsIndex(s); contient(got, "dossier/b.md") {
		t.Errorf("suppression non suivie dans l'inventaire : %v", got)
	}
}

// Un dossier renommé emporte son contenu, dans l'inventaire comme ailleurs.
func TestIndexSuitLeRenommageDUnDossier(t *testing.T) {
	s := newStore(t)

	err := s.SetIndex([]Known{
		{Path: "vieux/a.md", Size: 1, ModTime: jadis},
		{Path: "vieux/sous/b.md", Size: 1, ModTime: jadis},
	}, []string{"vieux", "vieux/sous"})
	if err != nil {
		t.Fatalf("SetIndex: %v", err)
	}

	if err := s.RenameLocal("vieux", "neuf"); err != nil {
		t.Fatalf("RenameLocal: %v", err)
	}

	got := cheminsIndex(s)
	if !contient(got, "neuf/a.md") || !contient(got, "neuf/sous/b.md") {
		t.Errorf("descendance non suivie : %v", got)
	}
	if contient(got, "vieux/a.md") {
		t.Errorf("ancien chemin conservé : %v", got)
	}
}

// L'inventaire par recherche arrive sans ETag (le serveur le renvoie vide,
// constaté le 28/11/2026). Une note jamais ouverte, supprimée hors connexion,
// doit pourtant partir : la version de référence vient du listing du dossier,
// et un inventaire suivant sans ETag ne l'efface pas.
func TestSuppressionHorsConnexionDUneNoteConnueParLaRecherche(t *testing.T) {
	s := newStore(t)
	r := newFakeRemote()
	r.files["a.md"] = "contenu"
	r.etags["a.md"] = `"e1"`

	// Recherche (sans ETag), puis listing du dossier (avec), puis de nouveau
	// la recherche : l'ordre que suit l'application en arborescence. La liste
	// plate ne liste aucun dossier : voir
	// TestListePlateSuppressionHorsConnexionSansETag.
	if err := s.SetIndex([]Known{{Path: "a.md", Size: 7, ModTime: jadis}}, nil); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}
	if err := s.RememberPermissions(FolderKnown{}, []Known{{Path: "a.md", ETag: `"e1"`, Size: 7, ModTime: jadis}}, nil); err != nil {
		t.Fatalf("RememberPermissions: %v", err)
	}
	if err := s.SetIndex([]Known{{Path: "a.md", Size: 7, ModTime: jadis}}, nil); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}

	if err := s.Delete("a.md"); err != nil {
		t.Fatalf("Delete: %v", err)
	}
	report, err := s.Push(context.Background(), r)
	if err != nil {
		t.Fatalf("Push: %v", err)
	}
	if len(report.Conflicts) != 0 {
		t.Fatalf("conflit sur une note que personne n'a modifiée : %+v", report.Conflicts)
	}
	if _, reste := r.files["a.md"]; reste {
		t.Error("la note est toujours sur le serveur")
	}
}

// remoteAvecVersion ajoute au serveur factice la lecture de la taille et de la
// date, comme *notes.Library. La taille est celle du contenu ; la date est
// celle qu'on lui donne, jadis par défaut.
type remoteAvecVersion struct {
	*fakeRemote
	dates map[string]time.Time
}

func (r *remoteAvecVersion) StatVersion(ctx context.Context, p string) (string, int64, time.Time, error) {
	etag, err := r.fakeRemote.Stat(ctx, p)
	if err != nil {
		return "", 0, time.Time{}, err
	}
	date, ok := r.dates[p]
	if !ok {
		date = jadis
	}
	return etag, int64(len(r.files[p])), date, nil
}

// La liste plate ne fait que la recherche : aucun listing de dossier ne vient
// compléter l'ETag. La taille et la date vues dans la liste servent alors de
// référence, et une note que personne n'a touchée part sans conflit.
func TestListePlateSuppressionHorsConnexionSansETag(t *testing.T) {
	s := newStore(t)
	r := &remoteAvecVersion{fakeRemote: newFakeRemote()}
	r.files["Projets/a.md"] = "contenu"
	r.etags["Projets/a.md"] = `"e1"`

	// Date vue avec une précision que getlastmodified n'a pas : la
	// comparaison se fait à la seconde.
	vue := jadis.Add(300 * time.Millisecond)
	if err := s.SetIndex([]Known{{Path: "Projets/a.md", Size: 7, ModTime: vue}}, nil); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}
	if err := s.Delete("Projets/a.md"); err != nil {
		t.Fatalf("Delete: %v", err)
	}
	report, err := s.Push(context.Background(), r)
	if err != nil {
		t.Fatalf("Push: %v", err)
	}
	if len(report.Conflicts) != 0 {
		t.Fatalf("conflit sur une note que personne n'a modifiée : %+v", report.Conflicts)
	}
	if _, reste := r.files["Projets/a.md"]; reste {
		t.Error("la note est toujours sur le serveur")
	}
}

// Modifiée sur le serveur depuis ce que la liste montrait, la note n'est pas
// supprimée : elle revient, avec un conflit.
func TestListePlateSuppressionHorsConnexionNoteModifieeAilleurs(t *testing.T) {
	for nom, modifier := range map[string]func(r *remoteAvecVersion){
		"date":   func(r *remoteAvecVersion) { r.dates["Projets/a.md"] = jadis.Add(time.Minute) },
		"taille": func(r *remoteAvecVersion) { r.files["Projets/a.md"] = "contenu modifié" },
	} {
		t.Run(nom, func(t *testing.T) {
			s := newStore(t)
			r := &remoteAvecVersion{fakeRemote: newFakeRemote(), dates: map[string]time.Time{}}
			r.files["Projets/a.md"] = "contenu"
			r.etags["Projets/a.md"] = `"e1"`
			if err := s.SetIndex([]Known{{Path: "Projets/a.md", Size: 7, ModTime: jadis}}, nil); err != nil {
				t.Fatalf("SetIndex: %v", err)
			}
			if err := s.Delete("Projets/a.md"); err != nil {
				t.Fatalf("Delete: %v", err)
			}
			modifier(r)

			report, err := s.Push(context.Background(), r)
			if err != nil {
				t.Fatalf("Push: %v", err)
			}
			if len(report.Conflicts) != 1 {
				t.Errorf("%d conflits, attendu 1", len(report.Conflicts))
			}
			if _, reste := r.files["Projets/a.md"]; !reste {
				t.Error("note supprimée alors qu'elle avait changé sur le serveur")
			}
		})
	}
}

// Le renommage hors connexion suit la même règle. Sans référence, il ne
// pouvait même pas aboutir à un conflit : la résolution exige une copie
// locale, qu'une note jamais ouverte n'a pas.
func TestListePlateRenommageHorsConnexionSansETag(t *testing.T) {
	s := newStore(t)
	r := &remoteAvecVersion{fakeRemote: newFakeRemote()}
	r.files["Projets/a.md"] = "contenu"
	r.etags["Projets/a.md"] = `"e1"`
	if err := s.SetIndex([]Known{{Path: "Projets/a.md", Size: 7, ModTime: jadis}}, nil); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}
	if err := s.Rename("Projets/a.md", "Projets/b.md"); err != nil {
		t.Fatalf("Rename: %v", err)
	}
	report, err := s.Push(context.Background(), r)
	if err != nil {
		t.Fatalf("Push: %v", err)
	}
	if report.Moved != 1 || len(report.Conflicts) != 0 {
		t.Errorf("Moved = %d, conflits = %d ; attendu 1 et 0", report.Moved, len(report.Conflicts))
	}
	if _, ok := r.files["Projets/b.md"]; !ok {
		t.Error("la note n'a pas été renommée sur le serveur")
	}
}

// Un serveur qui ne sait pas relire taille et date ne doit rien autoriser
// de plus qu'avant : la suppression sans ETag reste un conflit.
func TestSuppressionSansETagNiVersionReste(t *testing.T) {
	s := newStore(t)
	r := newFakeRemote()
	r.files["Projets/a.md"] = "contenu"
	r.etags["Projets/a.md"] = `"e1"`
	if err := s.SetIndex([]Known{{Path: "Projets/a.md", Size: 7, ModTime: jadis}}, nil); err != nil {
		t.Fatalf("SetIndex: %v", err)
	}
	if err := s.Delete("Projets/a.md"); err != nil {
		t.Fatalf("Delete: %v", err)
	}
	if _, err := s.Push(context.Background(), r); err != nil {
		t.Fatalf("Push: %v", err)
	}
	if _, reste := r.files["Projets/a.md"]; !reste {
		t.Error("note supprimée sans aucune référence de version")
	}
}

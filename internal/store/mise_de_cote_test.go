package store

import (
	"os"
	"testing"
)

// bloqueIndex empêche l'écriture de l'index, comme un disque plein : un
// dossier à la place du fichier temporaire fait échouer writeAtomic.
func bloqueIndex(t *testing.T, s *Store) func() {
	t.Helper()
	tmp := s.indexPath() + ".tmp"
	if err := os.Mkdir(tmp, 0o700); err != nil {
		t.Fatalf("blocage de l'index: %v", err)
	}
	return func() {
		if err := os.Remove(tmp); err != nil {
			t.Fatalf("déblocage de l'index: %v", err)
		}
	}
}

// ST-4 : un profil local qui perd son index (et sa configuration) voit ses
// notes remises en file par la reconstruction. Le passage en mode local doit
// vider cette file, sans quoi une opération « en attente » reste pour toujours.
func TestSetLocalOnlyVideLaFileDUnIndexReconstruit(t *testing.T) {
	dir := t.TempDir()
	s := rouvre(t, dir)
	if err := s.SetLocalOnly(true); err != nil {
		t.Fatalf("SetLocalOnly: %v", err)
	}
	if err := s.Put("carnet.md", []byte("# Carnet")); err != nil {
		t.Fatalf("Put: %v", err)
	}
	casseIndex(t, dir)

	reconstruit := rouvre(t, dir)
	if len(reconstruit.Pending()) == 0 {
		t.Fatal("prémisse : la reconstruction devait remettre la note en file")
	}
	if err := reconstruit.SetLocalOnly(true); err != nil {
		t.Fatalf("SetLocalOnly: %v", err)
	}
	if pending := reconstruit.Pending(); len(pending) != 0 {
		t.Fatalf("file non vide après le passage en mode local : %v", pending)
	}
	if entry, ok := reconstruit.CachedEntry("carnet.md"); !ok || entry.Dirty {
		t.Fatalf("note absente ou encore « en attente » : %+v, %v", entry, ok)
	}

	rouverte := rouvre(t, dir)
	if pending := rouverte.Pending(); len(pending) != 0 {
		t.Fatalf("file non vide après redémarrage : %v", pending)
	}
}

// ST-5 : une suppression dont l'index ne peut pas être écrit ne doit pas
// laisser de note fantôme. Au redémarrage, la note est toujours là et
// s'ouvre : rien n'a été enregistré, rien n'est perdu.
func TestSuppressionSansIndexEcritNeLaissePasDeFantome(t *testing.T) {
	dir := t.TempDir()
	s := rouvre(t, dir)
	if err := s.SetLocalOnly(true); err != nil {
		t.Fatalf("SetLocalOnly: %v", err)
	}
	if err := s.Put("carnet.md", []byte("# Carnet")); err != nil {
		t.Fatalf("Put: %v", err)
	}

	debloque := bloqueIndex(t, s)
	if err := s.Forget("carnet.md"); err == nil {
		t.Fatal("prémisse : l'écriture de l'index devait échouer")
	}
	debloque()

	rouverte := rouvre(t, dir)
	contenu, _, ok := rouverte.Get("carnet.md")
	if !ok {
		t.Fatal("la note listée par l'index ne s'ouvre plus (fantôme)")
	}
	if string(contenu) != "# Carnet" {
		t.Fatalf("contenu inattendu : %q", contenu)
	}
}

// Suite de ST-5 : si l'index finit par s'écrire, la suppression est acquise
// et le blob mis de côté disparaît, double compris.
func TestSuppressionAcquiseALaProchaineEcriture(t *testing.T) {
	dir := t.TempDir()
	s := rouvre(t, dir)
	if err := s.SetLocalOnly(true); err != nil {
		t.Fatalf("SetLocalOnly: %v", err)
	}
	if err := s.Put("carnet.md", []byte("# Carnet")); err != nil {
		t.Fatalf("Put: %v", err)
	}
	cache := s.entries["carnet.md"].Cache

	debloque := bloqueIndex(t, s)
	_ = s.Forget("carnet.md")
	debloque()
	if err := s.Put("autre.md", []byte("autre")); err != nil {
		t.Fatalf("Put: %v", err)
	}

	for _, chemin := range []string{s.blobPath(cache), s.blobPath(cache) + deletingExt, s.sidecarPath(cache)} {
		if _, err := os.Stat(chemin); !os.IsNotExist(err) {
			t.Errorf("%s encore présent : %v", chemin, err)
		}
	}
	rouverte := rouvre(t, dir)
	if _, _, ok := rouverte.Get("carnet.md"); ok {
		t.Error("la note supprimée est revenue")
	}
}

// Une suppression réussie ne laisse aucun fichier derrière elle.
func TestSuppressionNeLaisseRienSurLeDisque(t *testing.T) {
	s := newLocalStore(t)
	if err := s.Put("carnet.md", []byte("x")); err != nil {
		t.Fatalf("Put: %v", err)
	}
	cache := s.entries["carnet.md"].Cache
	if err := s.Forget("carnet.md"); err != nil {
		t.Fatalf("Forget: %v", err)
	}
	if _, err := os.Stat(s.blobPath(cache) + deletingExt); !os.IsNotExist(err) {
		t.Errorf("blob mis de côté encore présent : %v", err)
	}
}

// ST-6 : un fichier .evicting que plus rien ne désigne est effacé à
// l'ouverture, au lieu de rester pour toujours.
func TestEvictionInterrompueEstNettoyee(t *testing.T) {
	dir := t.TempDir()
	s := rouvre(t, dir)
	if err := s.Put("garde.md", []byte("x")); err != nil {
		t.Fatalf("Put: %v", err)
	}
	reste := s.blobPath(remoteCachePrefix+"0123456789abcdef0123456789abcdef.md") + evictingExt
	if err := os.WriteFile(reste, []byte("évincé"), 0o600); err != nil {
		t.Fatalf("écriture: %v", err)
	}

	rouvre(t, dir)
	if _, err := os.Stat(reste); !os.IsNotExist(err) {
		t.Errorf("fichier .evicting encore présent : %v", err)
	}
}

// Une éviction arrêtée avant l'écriture de l'index : l'entrée désigne encore
// le blob, qui reprend sa place plutôt que d'être perdu.
func TestEvictionNonEnregistreeRemetLeBlob(t *testing.T) {
	dir := t.TempDir()
	s := rouvre(t, dir)
	if err := s.Put("note.md", []byte("contenu")); err != nil {
		t.Fatalf("Put: %v", err)
	}
	blob := s.blobPath(s.entries["note.md"].Cache)
	if err := os.Rename(blob, blob+evictingExt); err != nil {
		t.Fatalf("renommage: %v", err)
	}

	rouverte := rouvre(t, dir)
	contenu, _, ok := rouverte.Get("note.md")
	if !ok || string(contenu) != "contenu" {
		t.Fatalf("blob non remis en place : %q, %v", contenu, ok)
	}
	if _, err := os.Stat(blob + evictingExt); !os.IsNotExist(err) {
		t.Errorf("fichier .evicting encore présent : %v", err)
	}
}

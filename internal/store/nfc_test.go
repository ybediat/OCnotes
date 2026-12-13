package store

import "testing"

// Deux écritures Unicode d'un même nom (« é » précomposé, ou « e » suivi d'un
// accent combinant) désignent la même note pour l'utilisateur : le cache ne
// doit pas les laisser coexister.
const (
	cafeNFC = "café.md"
	cafeNFD = "café.md"
)

func TestPutNewNumeroteUnNomEquivalent(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.PutNew(cafeNFD, []byte("mac")); err != nil {
		t.Fatal(err)
	}
	chemin, err := s.PutNew(cafeNFC, []byte("android"))
	if err != nil {
		t.Fatal(err)
	}
	if chemin != "café (2).md" {
		t.Fatalf("chemin = %q, attendu « café (2).md »", chemin)
	}
}

func TestRenommerVersSaFormeNFCEstPermis(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if err := s.SetLocalOnly(true); err != nil {
		t.Fatal(err)
	}
	if err := s.Put(cafeNFD, []byte("x")); err != nil {
		t.Fatal(err)
	}
	// Corriger l'écriture de son propre nom ne bute pas sur soi-même.
	if err := s.RenameOnDevice(cafeNFD, cafeNFC); err != nil {
		t.Fatalf("RenameOnDevice: %v", err)
	}
	if _, _, ok := s.Get(cafeNFC); !ok {
		t.Fatal("la note renommée est introuvable")
	}
}

func TestRenommerVersUnNomEquivalentEstRefuse(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if err := s.SetLocalOnly(true); err != nil {
		t.Fatal(err)
	}
	_ = s.Put(cafeNFD, []byte("mac"))
	_ = s.Put("autre.md", []byte("x"))
	if err := s.RenameOnDevice("autre.md", cafeNFC); err == nil {
		t.Fatal("renommage accepté vers un nom déjà pris sous une autre écriture")
	}
}

func TestDossierEquivalentRefuse(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if err := s.EnsureFolder("été"); err != nil {
		t.Fatal(err)
	}
	if err := s.EnsureFolder("été"); err == nil {
		t.Fatal("dossier équivalent accepté")
	}
	// Le même dossier, écrit pareil, reste un geste sans effet.
	if err := s.EnsureFolder("été"); err != nil {
		t.Fatalf("EnsureFolder répété: %v", err)
	}
}

func TestOccupeEquivalentIgnoreLeCheminIdentique(t *testing.T) {
	s, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	_ = s.Put(cafeNFD, []byte("x"))
	if s.OccupeEquivalent(cafeNFD, "") {
		t.Fatal("le chemin identique ne doit pas compter : le serveur le voit déjà")
	}
	if !s.OccupeEquivalent(cafeNFC, "") {
		t.Fatal("l'écriture NFC équivalente doit compter")
	}
	if s.OccupeEquivalent(cafeNFC, cafeNFD) {
		t.Fatal("la source du geste doit être ignorée")
	}
}

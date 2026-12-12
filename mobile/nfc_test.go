package mobile

import (
	"strings"
	"testing"
)

// Une note créée sur un Mac arrive souvent en NFD (« e » + accent combinant).
// La même note tapée sur Android est en NFC. Le serveur accepte les deux côte
// à côte : l'application ne doit pas les créer.
func TestCreationEnLigneEviteUnNomEquivalent(t *testing.T) {
	app, server, _ := prepare(t)
	server.mu.Lock()
	server.files["Notes/café.md"] = []byte("mac")
	server.etags["Notes/café.md"] = server.nextETag()
	server.mu.Unlock()
	if _, err := app.ListFolderJSON(""); err != nil {
		t.Fatal(err)
	}

	raw, err := app.CreateNoteJSON("", "café", "android")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(raw, "café (2).md") {
		t.Fatalf("création = %s, attendu « café (2).md »", raw)
	}
}

func TestNomSaisiEnNFDDevientNFC(t *testing.T) {
	app, err := NewApp(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if err := app.StartLocal(); err != nil {
		t.Fatal(err)
	}
	raw, err := app.CreateNoteJSON("", "  café ", "x")
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(raw, "\"café.md\"") {
		t.Fatalf("création = %s, attendu le nom en NFC", raw)
	}
}

func TestRenommageEnLigneVersNomEquivalentRefuse(t *testing.T) {
	app, server, _ := prepare(t)
	server.mu.Lock()
	server.files["Notes/café.md"] = []byte("mac")
	server.etags["Notes/café.md"] = server.nextETag()
	server.files["Notes/autre.md"] = []byte("x")
	server.etags["Notes/autre.md"] = server.nextETag()
	server.mu.Unlock()
	if _, err := app.ListFolderJSON(""); err != nil {
		t.Fatal(err)
	}
	_, err := app.Rename("autre.md", "café")
	if err == nil || ErrorCode(err.Error()) != "TARGET_EXISTS" {
		t.Fatalf("Rename = %v, attendu TARGET_EXISTS", err)
	}
	// Corriger l'écriture de la note elle-même reste possible.
	if _, err := app.Rename("café.md", "café"); err != nil {
		t.Fatalf("Rename NFD vers NFC: %v", err)
	}
}

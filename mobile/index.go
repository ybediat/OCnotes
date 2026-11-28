package mobile

import (
	"errors"
	"time"

	"github.com/ybediat/OpenNote/internal/notes"
	"github.com/ybediat/OpenNote/internal/opencloud"
	"github.com/ybediat/OpenNote/internal/store"
)

// folderRef décrit un dossier pour le sélecteur de destination.
//
// Le dossier de notes lui-même a un chemin vide : c'est la racine, et
// l'interface lui donne le nom qu'elle affiche déjà en titre. Le lui faire
// traverser la frontière obligerait à choisir un nom en Go pour un libellé qui
// est déjà connu de Kotlin.
type folderRef struct {
	Path            string `json:"path"`
	Name            string `json:"name"`
	CanCreateFile   bool   `json:"canCreateFile"`
	CanCreateFolder bool   `json:"canCreateFolder"`
}

// ListAllJSON renvoie l'inventaire complet du dossier de notes, à plat.
//
// Toutes les notes, quel que soit leur dossier, sans aucune entrée de type
// dossier : c'est une liste de notes, pas un arbre. Le dossier de chaque note
// se lit dans son `path`, dont il est le préfixe — inutile de le dupliquer
// dans un champ, et le contrat de la façade reste inchangé.
//
// # Ce que la fraîcheur veut dire ici
//
// L'inventaire vient du serveur quand il répond, du cache sinon. Dans les deux
// cas il est **fusionné avec ce que le cache sait de plus récent** : une note
// écrite il y a deux secondes n'est pas encore dans l'index du serveur, et la
// faire disparaître de la liste serait le pire symptôme possible.
//
// `fromCache` signale que le réseau a manqué, comme pour ListFolderJSON.
func (a *App) ListAllJSON() (string, error) {
	lib, local := a.session()

	if local {
		// L'inventaire est le cache : il n'y a pas de version plus fraîche à
		// aller chercher, donc pas de « reconstitué depuis le cache » à
		// signaler non plus.
		return toJSON(a.listingDepuisIndex(false))
	}
	if lib == nil {
		return "", errNoWorkspace()
	}

	ctx, cancel := a.ctx()
	defer cancel()

	index, err := lib.ListAll(ctx)
	if err != nil {
		a.noteNetworkResult(err)
		// Le cache prend le relais dès qu'un inventaire a été constitué une
		// fois. Sans inventaire, mieux vaut remonter l'erreur que d'annoncer
		// une bibliothèque vide.
		if a.cache.HasIndex() {
			return toJSON(a.listingDepuisIndex(true))
		}
		return "", err
	}
	a.noteNetworkResult(nil)

	connues := make([]store.Known, 0, len(index.Notes))
	for _, n := range index.Notes {
		connues = append(connues, store.Known{Path: n.Path, ETag: n.ETag, Size: n.Size, ModTime: n.ModTime, Permissions: n.Permissions})
	}
	dossiers := make([]store.FolderKnown, 0, len(index.Folders)+1)
	dossiers = append(dossiers, store.FolderKnown{Path: "", Permissions: index.RootPermissions})
	for _, f := range index.Folders {
		dossiers = append(dossiers, store.FolderKnown{Path: f.Path, Permissions: f.Permissions})
	}
	if err := a.cache.SetIndexWithPermissions(connues, dossiers); err != nil {
		return "", err
	}

	out := a.listingDepuisIndex(false)
	out.Incomplete = index.Incomplete
	return toJSON(out)
}

// listingDepuisIndex met en forme l'inventaire du cache.
//
// La lecture passe toujours par le cache, même quand le serveur vient de
// répondre : c'est lui qui applique la fusion avec les écritures locales, et
// avoir deux chemins de mise en forme ferait diverger la liste selon l'état du
// réseau.
func (a *App) listingDepuisIndex(fromCache bool) folderListing {
	rootCaps := permissionsFields(a.cache.FolderPermissions(""))
	out := folderListing{Path: "", FromCache: fromCache, Entries: []folderEntry{}, CanCreateFile: rootCaps.CanCreateFile, CanCreateFolder: rootCaps.CanCreateFolder}

	for _, k := range a.cache.Index() {
		nom := lastSegment(k.Path)
		entry, cached := a.cache.CachedEntry(k.Path)
		out.Entries = append(out.Entries, folderEntryCapabilities(folderEntry{
			Path:     k.Path,
			Name:     nom,
			Display:  notes.DisplayName(nom),
			Size:     k.Size,
			ModTime:  k.ModTime.UTC().Format(time.RFC3339),
			Pending:  cached && entry.Dirty,
			ReadOnly: notes.IsReadOnly(nom),
		}, k.Permissions))
	}
	return out
}

// FoldersJSON renvoie tous les dossiers connus, pour choisir une destination.
//
// La racine du dossier de notes en fait partie, avec un chemin vide : créer
// une note à la racine est le cas le plus courant, et l'absenter du sélecteur
// obligerait l'interface à l'y rajouter elle-même.
//
// La liste vient du cache, jamais du réseau : un sélecteur doit s'ouvrir tout
// de suite. Elle est alimentée par ListAllJSON et par la navigation.
func (a *App) FoldersJSON() (string, error) {
	lib, local := a.session()

	if lib == nil && !local {
		return "", errNoWorkspace()
	}

	root := permissionsFields(a.cache.FolderPermissions(""))
	out := []folderRef{{
		Path:            "",
		Name:            "",
		CanCreateFile:   root.CanCreateFile,
		CanCreateFolder: root.CanCreateFolder,
	}}
	for _, d := range a.cache.Folders() {
		caps := permissionsFields(a.cache.FolderPermissions(d))
		out = append(out, folderRef{
			Path:            d,
			Name:            lastSegment(d),
			CanCreateFile:   caps.CanCreateFile,
			CanCreateFolder: caps.CanCreateFolder,
		})
	}
	return toJSON(out)
}

// RefreshIndex reconstruit l'inventaire sans rien renvoyer.
//
// Sert au travailleur de synchronisation : il vient de pousser des écritures,
// donc l'inventaire du serveur a changé, mais personne ne regarde l'écran.
// Renvoyer le listing entier pour le jeter serait du travail perdu.
func (a *App) RefreshIndex() error {
	if _, local := a.session(); local {
		// L'inventaire est le cache lui-même : il n'y a rien à reconstruire,
		// et rien à jeter.
		return nil
	}

	_, err := a.ListAllJSON()
	if err != nil && errors.Is(err, opencloud.ErrOffline) {
		// Hors connexion, il n'y a rien à reconstruire et rien à signaler :
		// l'inventaire précédent reste valable.
		return nil
	}
	return err
}

// lastSegment renvoie le dernier segment d'un chemin.
func lastSegment(p string) string {
	for i := len(p) - 1; i >= 0; i-- {
		if p[i] == '/' {
			return p[i+1:]
		}
	}
	return p
}

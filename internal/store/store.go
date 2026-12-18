// Package store tient le cache local des notes et la file des opérations en
// attente de synchronisation.
//
// Le principe est « local-first » : une écriture est enregistrée localement et
// visible immédiatement, puis poussée vers le serveur dès que le réseau le
// permet. L'application reste utilisable hors connexion, et une écriture n'est
// jamais perdue parce que le téléphone a changé de réseau au mauvais moment.
package store

import (
	"bytes"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"

	"golang.org/x/text/unicode/norm"
)

// CodeStorageIO étiquette les pannes du support local : disque plein, cache
// illisible, remplacement atomique refusé.
//
// Même valeur que config.CodeStorageIO, et volontairement redéclarée : les
// deux paquets sont indépendants et aucun n'importe l'autre. TestCodesLocaux
// dans mobile/ vérifie que les deux ne divergent pas.
const CodeStorageIO = "STORAGE_IO"

// CodeTargetExists étiquette un renommage ou un déplacement vers un chemin que
// le cache sait déjà occupé. Le serveur refuse le même geste (Overwrite: F) ;
// sans ce refus, le cache écraserait la note visée — et en mode local, c'est
// la seule copie.
const CodeTargetExists = "TARGET_EXISTS"

// CodeQuotaProtected étiquette un quota retenu mais que les seuls contenus
// protégés — brouillons, copies de conflit, opérations en attente — dépassent
// déjà. Rien n'est en panne et rien n'est perdu : ce n'est pas une STORAGE_IO,
// qui envoyait l'utilisateur vérifier un disque qui avait toute la place
// voulue. Seul SetQuota le renvoie ; une écriture n'est jamais refusée pour
// cela.
const CodeQuotaProtected = "QUOTA_PROTECTED"

// indexVersion permet de reconnaître un index écrit par une version
// antérieure du format. Un index d'une version inconnue n'est pas interprété :
// il est traité comme perdu, et l'index se reconstruit depuis les doubles.
//
// La version 5 introduit les doubles ; la migration les écrit pour les notes
// déjà présentes.
const indexVersion = 5

// sidecarExt est l'extension du double d'un blob. Tout blob porte à côté de
// lui le chemin logique de sa note, dans « <blob>.meta » : l'index n'est
// ainsi plus la seule trace de ce que le dossier contient, et sa perte ne
// coûte que les métadonnées de synchronisation — jamais un texte ni son nom.
const sidecarExt = ".meta"

// sidecar est le contenu d'un double. Il ne porte que ce qui change rarement :
// le chemin, réécrit à la création et au renommage. Ce qui change à chaque
// frappe ou à chaque synchronisation reste dans l'index seul, sans quoi chaque
// écriture coûterait deux fichiers.
type sidecar struct {
	Path string `json:"path"`
}

// DefaultQuotaBytes est la limite appliquée tant que l'interface n'a pas
// chargé la préférence de l'appareil.
const DefaultQuotaBytes int64 = 250 * 1024 * 1024

// UnlimitedQuota désactive l'éviction liée au quota. Le disque peut toujours
// refuser une écriture : cette erreur reste une STORAGE_IO normale.
const UnlimitedQuota int64 = 0

// MinLocalQuota est le plancher appliqué en entrant en mode local.
//
// En mode local le quota n'évince plus rien — voir SetLocalOnly — mais il
// reste affiché comme seuil d'alerte. Le laisser à 250 Mo ferait crier
// l'interface bien avant que le téléphone ne soit gêné. L'utilisateur peut
// l'abaisser ensuite s'il préfère être averti plus tôt.
const MinLocalQuota int64 = 1 << 30

// Entry est ce que le cache sait d'une note.
type Entry struct {
	// Path est relatif à la racine des notes.
	Path string `json:"path"`

	// Cache est le nom du fichier dans le dossier de cache.
	Cache string `json:"cache"`

	// ETag est la version du serveur sur laquelle le cache est aligné.
	// Vide pour une note créée hors connexion, jamais encore poussée.
	ETag string `json:"etag,omitempty"`

	// Dirty indique une modification locale pas encore acceptée par le serveur.
	Dirty bool `json:"dirty,omitempty"`

	// BaseHash est l'empreinte du dernier contenu sur lequel le cache et le
	// serveur étaient d'accord — la « base » au sens des trois versions d'un
	// conflit. Dirty dit qu'une écriture reste à propager ; BaseHash dit si
	// elle a quelque chose à propager, ce qui n'est pas la même question.
	//
	// Vide pour une entrée écrite par une version antérieure du format :
	// l'index n'est pas invalidé pour autant — il porte la file d'attente, et
	// la jeter perdrait des écritures hors connexion. Chaque lecture retombe
	// donc sur l'ancien comportement quand l'empreinte manque.
	BaseHash string `json:"baseHash,omitempty"`

	// Conflict protège une copie créée lors d'un conflit. Elle reste locale tant
	// que l'utilisateur ne l'a pas supprimée : être déjà synchronisée ne la rend
	// pas moins importante.
	Conflict bool `json:"conflict,omitempty"`

	// Encoding est l'encodage d'un contenu qui n'est pas de l'UTF-8 simple,
	// tel que l'application l'a écrit ou que l'utilisateur l'a choisi — une
	// étiquette opaque pour le cache, que mobile/ produit et relit.
	//
	// Il ne vaut que pour le contenu dont EncodedHash est l'empreinte : un
	// encodage sur 8 bits ne se lit pas dans les octets, il se devine, et la
	// supposition peut changer d'avis sur un texte qu'on vient pourtant
	// d'écrire nous-mêmes. Tant que le contenu est celui-là — qu'il soit resté
	// en cache ou revenu du serveur à l'identique —, on sait ; dès qu'il
	// change ailleurs, on ne sait plus, et la détection reprend la main.
	Encoding    string `json:"encoding,omitempty"`
	EncodedHash string `json:"encodedHash,omitempty"`

	Size       int64     `json:"size"`
	LocalMod   time.Time `json:"localMod"`
	LastAccess time.Time `json:"lastAccess,omitempty"`

	// gen change à chaque modification de l'entrée. Il n'est pas persisté :
	// il ne sert qu'à comparer deux états observés par le même processus, de
	// part et d'autre d'un appel réseau. Voir Observation.
	gen uint64
}

// Observation fige l'état d'une entrée avant un appel réseau.
//
// Entre la lecture d'une note et le retour du serveur, l'utilisateur a pu
// taper, renommer ou se déconnecter. Tout ce qui écrit dans le cache une
// réponse du serveur doit donc vérifier que l'entrée est restée celle qu'il a
// observée : sinon il remplacerait un texte qu'il n'a jamais vu, et le
// marquerait propre — la frappe disparaîtrait sans laisser de trace.
type Observation struct {
	present bool
	gen     uint64
	epoch   uint64
}

// Store est le cache local.
//
// Toutes les méthodes sont sûres pour un usage concurrent : sur mobile,
// l'éditeur écrit depuis l'interface pendant que le worker de
// synchronisation draine la file.
type Store struct {
	dir string

	mu        sync.Mutex
	entries   map[string]*Entry
	queue     []Operation
	quota     int64
	conflicts map[string]Conflict

	// known est l'inventaire : toutes les notes de l'espace, y compris celles
	// dont le contenu n'a jamais été téléchargé. Voir index.go — c'est ce qui
	// permet à la liste plate de s'ouvrir hors connexion.
	known map[string]*Known

	// indexed distingue « inventaire vide » de « inventaire jamais fait ».
	indexed bool

	// folders retient les dossiers connus. Le cache ne matérialise pas les
	// dossiers sur le disque — seules les notes y sont stockées — mais un
	// dossier vide créé hors connexion doit rester visible dans le
	// navigateur, ce qu'une simple déduction à partir des chemins de notes ne
	// permettrait pas.
	folders map[string]bool
	// folderPermissions garde les droits WebDAV des dossiers, racine comprise.
	// Séparée de folders pour lire sans migration les anciens index map[string]bool.
	folderPermissions map[string]string

	// localOnly dit qu'aucun serveur ne double ce cache : il n'est plus un
	// cache mais le stockage. Voir SetLocalOnly pour ce que cela change.
	localOnly bool

	// owner désigne le compte dont ce cache double les notes. Opaque ici :
	// c'est la façade qui l'écrit et le compare. Il survit à la perte de la
	// configuration, et c'est sa raison d'être — sans lui, le travail en
	// attente partirait vers le premier compte saisi à l'écran de connexion.
	owner string

	// gen alimente Entry.gen ; epoch change à chaque purge, pour qu'aucune
	// réponse arrivée après une déconnexion ne réécrive le cache vidé.
	gen   uint64
	epoch uint64

	// accesPersiste date la dernière écriture de l'index faite pour garder
	// les dates d'accès (voir noterAccesSansChangement).
	accesPersiste time.Time

	// suppressions liste les blobs mis de côté par dropLocked (suffixe
	// deletingExt) en attendant que l'index qui les oublie soit écrit. Tant
	// qu'il ne l'est pas, l'index sur le disque les désigne encore : effacer
	// le blob trop tôt en ferait une note fantôme (voir save).
	suppressions []string
}

// Suffixes des blobs mis de côté pendant un retrait. Le blob est renommé
// avant que l'index ne soit écrit, puis effacé après : un arrêt entre les
// deux laisse un fichier que repairBlobsLocked sait remettre en place (index
// pas encore écrit) ou effacer (index écrit).
const (
	deletingExt = ".deleting"
	evictingExt = ".evicting"
)

// persisted est la forme sérialisée de l'état du cache.
type persisted struct {
	Version           int                 `json:"version"`
	Entries           map[string]*Entry   `json:"entries"`
	Queue             []Operation         `json:"queue"`
	Folders           map[string]bool     `json:"folders,omitempty"`
	FolderPermissions map[string]string   `json:"folderPermissions,omitempty"`
	Known             map[string]*Known   `json:"known,omitempty"`
	Indexed           bool                `json:"indexed,omitempty"`
	Conflicts         map[string]Conflict `json:"conflicts,omitempty"`

	// LocalOnly n'a pas demandé de version d'index : un champ dont la valeur
	// nulle est le comportement d'avant ne casse aucune lecture.
	LocalOnly bool `json:"localOnly,omitempty"`

	// Owner non plus : un index qui ne le porte pas — ancien, ou reconstruit
	// depuis les doubles — ne sait pas à qui il appartient, et le dit.
	Owner string `json:"owner,omitempty"`
}

// Open ouvre — ou crée — un cache dans le dossier indiqué.
//
// Un index absent, illisible ou d'une version inconnue n'empêche jamais de
// démarrer : l'index se reconstruit depuis les blobs et leurs doubles. Refuser
// d'ouvrir ne protégerait rien — la seule issue laissée à l'utilisateur serait
// d'effacer les données de l'application, blobs compris.
func Open(dir string) (*Store, error) {
	if err := os.MkdirAll(filepath.Join(dir, "notes"), 0o700); err != nil {
		return nil, fmt.Errorf("store: [%s] création du cache dans %s: %w", CodeStorageIO, dir, err)
	}

	s := &Store{
		dir:               dir,
		entries:           map[string]*Entry{},
		folders:           map[string]bool{},
		folderPermissions: map[string]string{},
		known:             map[string]*Known{},
		quota:             DefaultQuotaBytes,
		conflicts:         map[string]Conflict{},
	}

	state, found, err := s.loadIndex()
	if err != nil {
		return nil, err
	}
	if !found {
		// Un stockage neuf n'a aucun blob : rien n'est reconstruit, et rien
		// n'est écrit tant que rien n'est à retenir.
		changed, err := s.repairBlobsLocked(true)
		if err != nil {
			return nil, err
		}
		if !changed {
			return s, nil
		}
		_ = s.removeLegacyGenerations()
		if err := s.save(); err != nil {
			return nil, err
		}
		return s, nil
	}
	if state.Entries != nil {
		s.entries = state.Entries
	}
	if state.Folders != nil {
		s.folders = state.Folders
	}
	if state.FolderPermissions != nil {
		s.folderPermissions = state.FolderPermissions
	}
	if state.Known != nil {
		s.known = state.Known
	}
	if state.Conflicts != nil {
		s.conflicts = state.Conflicts
	}
	s.indexed = state.Indexed
	s.queue = state.Queue
	s.localOnly = state.LocalOnly
	s.owner = state.Owner
	migrated := state.Version != indexVersion
	for _, entry := range s.entries {
		// Les index de la version 1 ne portaient pas LastAccess. LocalMod est
		// une valeur de repli stable : aucune note n'est soudain considérée
		// comme plus ancienne parce que l'application a été mise à jour.
		if entry.LastAccess.IsZero() {
			entry.LastAccess = entry.LocalMod
			migrated = true
		}
	}
	// Avant la version 5, aucun blob n'avait de double. La version 4 gardait
	// en outre dix générations d'index, que plus rien ne lit.
	if state.Version < 5 {
		for _, entry := range s.entries {
			s.writeSidecarLocked(entry)
		}
		_ = s.removeLegacyGenerations()
	}
	changed, err := s.repairBlobsLocked(false)
	if err != nil {
		return nil, err
	}
	if changed {
		migrated = true
	}

	// Après la réparation des blobs : elle peut supprimer des entrées, et une
	// entrée disparue n'a rien à envoyer.
	if s.requeueOrphanWritesLocked() {
		migrated = true
	}

	if migrated {
		if err := s.save(); err != nil {
			return nil, err
		}
	}
	return s, nil
}

func (s *Store) indexPath() string               { return filepath.Join(s.dir, "index.json") }
func (s *Store) notesDir() string                { return filepath.Join(s.dir, "notes") }
func (s *Store) blobPath(n string) string        { return filepath.Join(s.notesDir(), n) }
func (s *Store) sidecarPath(cache string) string { return s.blobPath(cache) + sidecarExt }

// loadIndex lit l'index principal. Un fichier absent ou un JSON invalide peut
// être reconstruit ; une vraie erreur d'E/S doit en revanche être remontée,
// sans quoi une bibliothèque inaccessible apparaîtrait comme vide.
func (s *Store) loadIndex() (persisted, bool, error) {
	data, err := os.ReadFile(s.indexPath())
	if err != nil {
		if os.IsNotExist(err) {
			return persisted{}, false, nil
		}
		return persisted{}, false, fmt.Errorf("store: [%s] lecture de l'index: %w", CodeStorageIO, err)
	}
	var state persisted
	if json.Unmarshal(data, &state) != nil || state.Version < 1 || state.Version > indexVersion {
		return persisted{}, false, nil
	}
	return state, true, nil
}

func (s *Store) removeLegacyGenerations() error {
	return os.RemoveAll(filepath.Join(s.dir, "indexes"))
}

// SetLocalOnly dit au cache qu'aucun serveur ne le double.
//
// Il cesse alors d'être un cache : c'est le stockage, et chaque note qu'il
// porte est la seule copie qui existe. Six règles en découlent, et elles ne se
// séparent pas :
//
//   - rien n'est mis en file — il n'y a personne à qui pousser ;
//   - rien n'est marqué Dirty — « en attente d'envoi » ne veut plus rien dire ;
//   - tout est protégé de l'éviction — évincer, ici, c'est supprimer ;
//   - le quota n'évince plus ; il ne sert qu'à alerter ;
//   - Index() remonte toutes les entrées, plus seulement les sales — sans quoi
//     la liste plate serait vide, puisque plus rien n'est sale ;
//   - HasIndex() est vrai — l'inventaire, c'est le disque, il n'y a rien à
//     attendre d'un serveur.
//
// Les deux dernières sont la conséquence des deux premières : ne plus armer
// Dirty sans corriger Index() viderait la bibliothèque à l'écran, et corriger
// Index() sans protéger de l'éviction laisserait le quota supprimer des notes
// que rien ne pourrait retélécharger.
func (s *Store) SetLocalOnly(local bool) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.localOnly == local {
		return nil
	}
	s.localOnly = local
	if local {
		// Le stockage d'un profil local n'appartient à aucun compte.
		s.owner = ""
		// Les deux premières règles valent aussi pour ce qui précède la
		// bascule. Un index reconstruit (perdu avec config.json) remet les
		// notes en file comme pour un serveur : sans ce ménage, une opération
		// « en attente » resterait affichée pour toujours.
		s.oublierAttenteLocked()
	}
	return s.save()
}

// Owner renvoie le compte que ce cache double, tel que SetOwner l'a retenu ;
// vide s'il n'en sait rien.
func (s *Store) Owner() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.owner
}

// SetOwner retient le compte que ce cache double. L'index n'est réécrit que si
// la valeur change : la façade l'appelle à chaque enregistrement de sa
// configuration.
func (s *Store) SetOwner(owner string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.owner == owner {
		return nil
	}
	s.owner = owner
	return s.save()
}

// LocalOnly dit si le cache est l'unique dépositaire des notes.
func (s *Store) LocalOnly() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.localOnly
}

// repairBlobsLocked remet l'index en accord avec le dossier de blobs au
// démarrage. Un contenu propre manquant redevient un simple Known. Un blob
// orphelin est récupéré sous le chemin que porte son double : il peut être la
// note créée juste avant une interruption. En mode serveur, les blobs issus
// d'un téléchargement sont jetables, puisque le serveur en porte la copie —
// sauf en reconstruction : l'index perdu, rien ne dit plus s'ils ont été
// modifiés depuis, ni même si l'appareil est encore relié à un serveur.
func (s *Store) repairBlobsLocked(rebuilding bool) (bool, error) {
	changed := false
	if err := s.reprendreBlobsMisDeCoteLocked(); err != nil {
		return changed, err
	}
	referenced := make(map[string]bool, len(s.entries))
	for notePath, entry := range s.entries {
		referenced[entry.Cache] = true
		info, err := os.Stat(s.blobPath(entry.Cache))
		if err == nil {
			if s.catchUpBlobLocked(notePath, entry, info) {
				changed = true
			}
			continue
		}
		if !os.IsNotExist(err) {
			return changed, fmt.Errorf("store: [%s] lecture du cache de %s: %w", CodeStorageIO, notePath, err)
		}
		if s.protectedLocked(notePath, entry) {
			continue
		}
		if _, known := s.known[notePath]; !known {
			s.known[notePath] = &Known{Path: notePath, ETag: entry.ETag, Size: entry.Size, ModTime: entry.LocalMod}
		}
		delete(s.entries, notePath)
		changed = true
	}

	files, err := os.ReadDir(s.notesDir())
	if err != nil {
		return changed, fmt.Errorf("store: [%s] lecture du dossier des notes: %w", CodeStorageIO, err)
	}
	blobs := make(map[string]bool, len(files))
	for _, file := range files {
		if !file.IsDir() && filepath.Ext(file.Name()) == ".md" {
			blobs[file.Name()] = true
		}
	}
	for _, file := range files {
		name := file.Name()
		if file.IsDir() {
			continue
		}
		// Un double sans blob vient d'une création interrompue entre les deux
		// écritures, ou d'une suppression entre les deux effacements.
		if filepath.Ext(name) == sidecarExt {
			if !blobs[strings.TrimSuffix(name, sidecarExt)] {
				_ = os.Remove(filepath.Join(s.notesDir(), name))
			}
			continue
		}
		if !blobs[name] || referenced[name] {
			continue
		}
		if rebuilding || s.localOnly || !strings.HasPrefix(name, remoteCachePrefix) {
			s.recoverOrphanLocked(file, !s.localOnly)
			changed = true
			continue
		}
		if os.Remove(s.blobPath(name)) == nil {
			_ = os.Remove(s.sidecarPath(name))
			changed = true
		}
	}
	return changed, nil
}

// reprendreBlobsMisDeCoteLocked règle le sort des blobs qu'un retrait
// (deletingExt) ou une éviction (evictingExt) avait mis de côté quand
// l'application s'est arrêtée.
//
// Si l'index lu désigne encore le blob, c'est que le retrait n'a jamais été
// enregistré : le blob reprend sa place, sans quoi l'entrée deviendrait une
// note fantôme en mode local. Sinon le retrait est acquis et le fichier part.
// Sans ce nettoyage, rien ne les effacerait jamais : la suite de la réparation
// ne regarde que les fichiers .md et leurs doubles.
func (s *Store) reprendreBlobsMisDeCoteLocked() error {
	files, err := os.ReadDir(s.notesDir())
	if err != nil {
		return fmt.Errorf("store: [%s] lecture du dossier des notes: %w", CodeStorageIO, err)
	}
	referenced := make(map[string]bool, len(s.entries))
	for _, entry := range s.entries {
		referenced[entry.Cache] = true
	}
	for _, file := range files {
		name := file.Name()
		if file.IsDir() {
			continue
		}
		ext := filepath.Ext(name)
		if ext != deletingExt && ext != evictingExt {
			continue
		}
		staged := filepath.Join(s.notesDir(), name)
		cache := strings.TrimSuffix(name, ext)
		if referenced[cache] {
			if _, err := os.Stat(s.blobPath(cache)); os.IsNotExist(err) {
				if os.Rename(staged, s.blobPath(cache)) == nil {
					continue
				}
			}
		}
		_ = os.Remove(staged)
		if !referenced[cache] {
			if _, err := os.Stat(s.blobPath(cache)); os.IsNotExist(err) {
				_ = os.Remove(s.sidecarPath(cache))
			}
		}
	}
	return nil
}

// catchUpBlobLocked rattrape un blob plus récent que ce que l'index en dit.
//
// L'index s'écrit après le blob : un arrêt entre les deux laisse une note
// modifiée que l'index croit encore propre, et le prochain rafraîchissement
// l'aurait remplacée par la version du serveur. La date du fichier trahit le
// cas sans rien lire, puisque LocalMod est posé après l'écriture du blob :
// seul ce cas rare paie la lecture du contenu.
func (s *Store) catchUpBlobLocked(notePath string, entry *Entry, info os.FileInfo) bool {
	if !info.ModTime().After(entry.LocalMod) {
		return false
	}
	entry.Size = info.Size()
	entry.LocalMod = info.ModTime().UTC()
	s.touchLocked(entry)
	// BaseHash décrit la dernière version acceptée par le serveur. Une entrée
	// déjà sale a son écriture en file ; une base vide ne permet pas de
	// comparer, et l'ancien comportement s'applique.
	if s.localOnly || entry.Dirty || entry.BaseHash == "" {
		return true
	}
	content, err := os.ReadFile(s.blobPath(entry.Cache))
	if err != nil || contentHash(content) == entry.BaseHash {
		return true
	}
	entry.Dirty = true
	s.enqueueLocked(Operation{Kind: OpWrite, Path: notePath})
	return true
}

// recoverOrphanLocked inscrit un blob qu'aucune entrée ne désigne. Il reprend
// le chemin de son double quand celui-ci est lisible et libre ; sinon la note
// revient à la racine sous un nom de secours, qui devient son nouveau double.
func (s *Store) recoverOrphanLocked(file os.DirEntry, dirty bool) {
	name := s.sidecarNoteLocked(file.Name())
	if name == "" {
		name = s.availableRecoveredNameLocked()
	}
	info, _ := file.Info()
	modified := time.Now().UTC()
	var size int64
	if info != nil {
		size = info.Size()
		modified = info.ModTime().UTC()
	}
	entry := &Entry{
		Path:       name,
		Cache:      file.Name(),
		Dirty:      dirty,
		Size:       size,
		LocalMod:   modified,
		LastAccess: modified,
	}
	s.touchLocked(entry)
	s.entries[name] = entry
	s.known[name] = &Known{Path: name, Size: size, ModTime: modified}
	if dir := path.Dir(name); dir != "." {
		s.rememberFolderLocked(dir)
	}
	s.writeSidecarLocked(entry)
	if dirty {
		s.enqueueLocked(Operation{Kind: OpWrite, Path: name})
	}
}

// sidecarNoteLocked lit dans le double d'un blob le chemin de sa note. Un
// double absent, illisible, qui sortirait du dossier de notes ou qui vise un
// chemin déjà pris ne donne rien : le double n'est qu'un indice, jamais une
// raison d'écraser une note.
func (s *Store) sidecarNoteLocked(cache string) string {
	data, err := os.ReadFile(s.sidecarPath(cache))
	if err != nil {
		return ""
	}
	var side sidecar
	if json.Unmarshal(data, &side) != nil {
		return ""
	}
	p := side.Path
	if p == "" || p != path.Clean(p) || path.IsAbs(p) || p == ".." || strings.HasPrefix(p, "../") {
		return ""
	}
	if s.takenLocked(p) {
		return ""
	}
	return p
}

// writeSidecarLocked écrit le double d'un blob, avant l'index qui le décrit.
//
// C'est un indice, pas la vérité : l'index fait foi tant qu'il est lisible.
// D'où l'absence de fsync — un renommage de dossier réécrit un double par
// note — et une erreur ignorée : un double perdu ne coûte qu'un nom, la note
// revenant alors sous un nom de secours. Le renommage atomique évite au moins
// qu'une coupure pendant la réécriture efface l'ancien chemin.
func (s *Store) writeSidecarLocked(entry *Entry) {
	data, err := json.Marshal(sidecar{Path: entry.Path})
	if err != nil {
		return
	}
	target := s.sidecarPath(entry.Cache)
	tmp := target + ".tmp"
	if os.WriteFile(tmp, data, 0o600) != nil || os.Rename(tmp, target) != nil {
		_ = os.Remove(tmp)
	}
}

func (s *Store) availableRecoveredNameLocked() string {
	for number := 1; ; number++ {
		name := fmt.Sprintf("Note récupérée %03d.md", number)
		if !s.takenLocked(name) {
			return name
		}
	}
}

// cacheName dérive l'ancien nom de cache d'un chemin de note.
//
// Les index des versions 1 à 3 le portent encore, et les identifiants de
// conflits en utilisent un préfixe stable. Les nouvelles notes passent par
// newCacheName : leur fichier ne dépend plus du chemin logique.
func cacheName(notePath string) string {
	sum := sha256.Sum256([]byte(notePath))
	return hex.EncodeToString(sum[:16]) + ".md"
}

// newCacheName produit l'identifiant physique stable d'une nouvelle note. Le
// préfixe dit si un blob devenu orphelin vient d'une écriture locale à sauver
// ou d'un téléchargement que le serveur peut refaire. Le chemin logique n'en
// fait volontairement pas partie : renommer ou déplacer la note ne touche plus
// au blob.
const (
	localCachePrefix  = "local-"
	remoteCachePrefix = "remote-"
)

func newCacheName(prefix string) (string, error) {
	var id [16]byte
	if _, err := rand.Read(id[:]); err != nil {
		return "", err
	}
	return prefix + hex.EncodeToString(id[:]) + ".md", nil
}

func (s *Store) newCacheNameLocked(prefix string) (string, error) {
	for {
		name, err := newCacheName(prefix)
		if err != nil {
			return "", err
		}
		if _, err := os.Stat(s.blobPath(name)); os.IsNotExist(err) {
			return name, nil
		} else if err != nil {
			return "", err
		}
	}
}

// contentHash est l'empreinte d'un contenu, telle qu'elle est retenue dans
// Entry.BaseHash. Empreinte entière, contrairement à cacheName : ici une
// collision ferait taire un vrai conflit, là elle ne ferait que confondre deux
// fichiers de cache.
func contentHash(content []byte) string {
	sum := sha256.Sum256(content)
	return hex.EncodeToString(sum[:])
}

// save écrit l'index sur disque. L'appelant doit détenir le verrou.
//
// L'écriture passe par un fichier temporaire renommé : une coupure de courant
// au mauvais moment laisserait sinon un index tronqué. Il se reconstruirait
// depuis les doubles, mais en perdant la file d'attente et les versions
// serveur : une seule copie, écrite proprement, coûte moins que d'en garder
// plusieurs.
func (s *Store) save() error {
	state := persisted{
		Version:           indexVersion,
		Entries:           s.entries,
		Queue:             s.queue,
		Folders:           s.folders,
		FolderPermissions: s.folderPermissions,
		Known:             s.known,
		Indexed:           s.indexed,
		Conflicts:         s.conflicts,
		LocalOnly:         s.localOnly,
		Owner:             s.owner,
	}
	data, err := json.Marshal(state)
	if err != nil {
		return fmt.Errorf("store: [%s] sérialisation de l'index: %w", CodeStorageIO, err)
	}

	if err := writeAtomic(s.indexPath(), data); err != nil {
		return fmt.Errorf("store: [%s] remplacement de l'index: %w", CodeStorageIO, err)
	}
	s.finirSuppressionsLocked()
	return nil
}

// finirSuppressionsLocked efface les blobs mis de côté par dropLocked,
// maintenant que l'index écrit ne les désigne plus. Un échec n'est pas
// grave : le fichier mis de côté sera effacé à l'ouverture suivante.
func (s *Store) finirSuppressionsLocked() {
	if len(s.suppressions) == 0 {
		return
	}
	utilises := make(map[string]bool, len(s.entries))
	for _, entry := range s.entries {
		utilises[entry.Cache] = true
	}
	for _, cache := range s.suppressions {
		_ = os.Remove(s.blobPath(cache) + deletingExt)
		// Un ancien nom de cache dérive du chemin : une note recréée au même
		// endroit avant cette écriture le reprend, et son double est le sien.
		if !utilises[cache] {
			_ = os.Remove(s.sidecarPath(cache))
		}
	}
	s.suppressions = nil
}

func writeAtomic(target string, data []byte) error {
	tmp := target + ".tmp"
	file, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	if _, err = file.Write(data); err == nil {
		err = file.Sync()
	}
	if closeErr := file.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		_ = os.Remove(tmp)
		return err
	}
	if err := os.Rename(tmp, target); err != nil {
		_ = os.Remove(tmp)
		return err
	}
	// fsync du fichier ne rend pas forcément son nouveau nom durable. Android
	// repose sur des systèmes de fichiers Unix où synchroniser le dossier ferme
	// cette dernière fenêtre. Windows refuse couramment Sync sur un dossier ; le
	// renommage y garde le comportement testé jusque-là.
	if runtime.GOOS != "windows" {
		dir, err := os.Open(filepath.Dir(target))
		if err != nil {
			return err
		}
		err = dir.Sync()
		if closeErr := dir.Close(); err == nil {
			err = closeErr
		}
		if err != nil {
			return err
		}
	}
	return nil
}

// Peek renvoie le contenu en cache d'une note sans rien modifier — pas même la
// date d'accès que Get met à jour en mémoire. C'est la lecture de l'export :
// copier toutes les notes ne doit pas changer ce que l'éviction croit de leur
// ancienneté, ni ce que le prochain enregistrement de l'index écrira.
func (s *Store) Peek(notePath string) ([]byte, bool) {
	s.mu.Lock()
	entry, ok := s.entries[notePath]
	var blob string
	if ok {
		blob = s.blobPath(entry.Cache)
	}
	s.mu.Unlock()
	if !ok {
		return nil, false
	}
	// La lecture du fichier se fait hors verrou : un export de centaines de
	// notes ne doit pas geler l'éditeur. Une note supprimée entre-temps rend
	// un fichier absent, traité comme une note absente.
	content, err := os.ReadFile(blob)
	if err != nil {
		return nil, false
	}
	return content, true
}

// VersionContenu permet de savoir si le contenu en cache d'une note a
// changé : deux valeurs égales désignent le même contenu. FichierContenu dit
// où le lire.
//
// Elle est comparable avec ==. gen ne suffit pas seul : il vaut zéro pour
// toutes les entrées relues au démarrage. Le nom du double, la taille, la
// date et l'encodage retenu le complètent.
type VersionContenu struct {
	Encoding    string
	EncodedHash string
	cache       string
	size        int64
	localMod    time.Time
	gen         uint64
	epoch       uint64
}

// Taille est l'empreinte mémoire approximative de la version, en octets.
func (v VersionContenu) Taille() int {
	return 96 + len(v.Encoding) + len(v.EncodedHash) + len(v.cache)
}

// VersionsContenus rend, sous un seul verrou, la version de chaque note dont
// le contenu est en cache.
//
// La recherche dans le texte s'en sert pour ne relire que les notes qui ont
// changé. Prendre le verrou une fois par passe, et non une fois par note,
// évite aussi qu'elle attende derrière chaque écriture de l'index quand une
// synchronisation enchaîne les enregistrements. Le chemin du fichier n'est
// pas construit ici, sous le verrou, pour chaque note de la bibliothèque :
// FichierContenu le fait hors verrou, pour les seules notes à relire.
func (s *Store) VersionsContenus() map[string]VersionContenu {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make(map[string]VersionContenu, len(s.entries))
	for chemin, e := range s.entries {
		out[chemin] = VersionContenu{
			Encoding:    e.Encoding,
			EncodedHash: e.EncodedHash,
			cache:       e.Cache,
			size:        e.Size,
			localMod:    e.LocalMod,
			gen:         e.gen,
			epoch:       s.epoch,
		}
	}
	return out
}

// FichierContenu rend le chemin du fichier qui tient le contenu de la version
// v. Sans verrou : le dossier du cache ne change pas de la vie du Store.
func (s *Store) FichierContenu(v VersionContenu) string {
	return s.blobPath(v.cache)
}

// Get renvoie le contenu en cache d'une note.
func (s *Store) Get(notePath string) ([]byte, Entry, bool) {
	content, entry, _, ok := s.getObserved(notePath)
	return content, entry, ok
}

// getObserved lit une note et l'observation qui l'accompagne, d'un seul
// verrou : lues séparément, une frappe pourrait se glisser entre les deux.
func (s *Store) getObserved(notePath string) ([]byte, Entry, Observation, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	obs := s.observeLocked(notePath)
	entry, ok := s.entries[notePath]
	if !ok {
		return nil, Entry{}, obs, false
	}

	content, err := os.ReadFile(s.blobPath(entry.Cache))
	if err != nil {
		// L'index connaît la note mais le fichier a disparu : on traite le
		// cache comme absent plutôt que de propager une erreur d'E/S.
		return nil, Entry{}, obs, false
	}
	// La date d'accès reste en mémoire : l'éviction la voit tout de suite, et
	// la prochaine écriture de l'index l'emporte. La persister ici réécrivait
	// l'index entier à chaque lecture — trois fois par ouverture en ligne, avec
	// l'Accept du rafraîchissement. Un arrêt brutal avant toute écriture perd
	// cette date ; au pire une note lue est évincée un peu tôt et se
	// retélécharge. En mode local, rien n'est évincé.
	entry.LastAccess = time.Now().UTC()
	return content, *entry, obs, true
}

// Observe fige l'état actuel d'une entrée, présente ou non.
func (s *Store) Observe(notePath string) Observation {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.observeLocked(notePath)
}

func (s *Store) observeLocked(notePath string) Observation {
	obs := Observation{epoch: s.epoch}
	if entry, ok := s.entries[notePath]; ok {
		obs.present = true
		obs.gen = entry.gen
	}
	return obs
}

// unchangedSinceLocked dit si l'entrée est toujours celle qui a été observée.
func (s *Store) unchangedSinceLocked(notePath string, obs Observation) bool {
	if s.epoch != obs.epoch {
		return false
	}
	entry, ok := s.entries[notePath]
	if ok != obs.present {
		return false
	}
	return !ok || entry.gen == obs.gen
}

// touchLocked signale qu'une entrée vient de changer.
func (s *Store) touchLocked(entry *Entry) {
	s.gen++
	entry.gen = s.gen
}

// CachedEntry indique si le contenu est disponible sans le lire ni modifier
// son rang LRU. Les listes l'utilisent pour afficher l'état Dirty : les
// parcourir ne doit pas faire croire que toutes les notes ont été ouvertes.
func (s *Store) CachedEntry(notePath string) (Entry, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()

	entry, ok := s.entries[notePath]
	if !ok {
		return Entry{}, false
	}
	if _, err := os.Stat(s.blobPath(entry.Cache)); err != nil {
		return Entry{}, false
	}
	return *entry, true
}

// Entries renvoie l'état du cache, trié par chemin.
func (s *Store) Entries() []Entry {
	s.mu.Lock()
	defer s.mu.Unlock()

	out := make([]Entry, 0, len(s.entries))
	for _, e := range s.entries {
		out = append(out, *e)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Path < out[j].Path })
	return out
}

// Put enregistre une modification locale et l'inscrit dans la file d'attente.
//
// L'écriture est immédiate côté cache : l'utilisateur voit son texte tout de
// suite, indépendamment de l'état du réseau.
//
// Une écriture qui n'écrit rien est ignorée, et ce n'est pas une optimisation.
// L'éditeur enregistre à la sortie de l'écran, y compris quand la note n'a été
// qu'ouverte et refermée : sans ce filtre, lire une note suffit à la marquer
// sale. Elle est alors renvoyée au serveur pour rien, et — bien pire — ReadNote
// refuse de rafraîchir une note sale, donc son ETag vieillit précisément
// pendant la fenêtre où il ne devrait pas. La moindre modification faite
// ailleurs devient un conflit, avec sa copie, alors que le téléphone n'avait
// rien à dire. C'est ce qui rendait les copies de conflit envahissantes.
//
// La garde vit ici plutôt que dans l'interface parce que c'est la seule couche
// que tous les chemins d'écriture traversent, et la seule qui se teste.
func (s *Store) Put(notePath string, content []byte) error {
	return s.PutEncoded(notePath, content, "")
}

// PutEncoded est Put pour un contenu qui n'est pas de l'UTF-8 simple : il
// retient en plus son encodage, pour ce contenu-là (voir Entry.Encoding). Une
// étiquette vide dit « UTF-8 » et efface toute mémoire antérieure.
//
// Un contenu inchangé n'est pas réécrit, mais son encodage est tout de même
// retenu : c'est le même texte, et l'encodeur vient d'en répondre.
func (s *Store) PutEncoded(notePath string, content []byte, encoding string) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	if s.unchangedLocked(notePath, content) {
		if s.entries[notePath].setEncoding(content, encoding) {
			return s.save()
		}
		return nil
	}
	return s.putLocked(notePath, content, encoding, true)
}

// PutNew crée une note sous notePath, ou sous « nom (2) », « nom (3) »… si ce
// chemin est pris, et renvoie le chemin retenu.
//
// Le choix du nom et l'écriture se font sous le même verrou. Choisi à part, le
// même nom libre était vu par deux créations simultanées, et la seconde
// écrasait la première — en mode local, la seule copie. « Pris » s'entend au
// sens de takenLocked, dossiers compris : une note pouvait sinon naître au
// chemin d'un dossier, et la supprimer emportait le dossier avec elle.
func (s *Store) PutNew(notePath string, content []byte) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	candidat := notePath
	for n := 2; s.takenLocked(candidat); n++ {
		candidat = numberedPath(notePath, n)
	}
	return candidat, s.putLocked(candidat, content, "", true)
}

// EncodingOf renvoie l'encodage retenu pour ce contenu précis, et false si
// rien n'est retenu ou si le contenu a changé depuis.
func (s *Store) EncodingOf(notePath string, content []byte) (string, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()

	entry, ok := s.entries[notePath]
	if !ok || entry.Encoding == "" || entry.EncodedHash != contentHash(content) {
		return "", false
	}
	return entry.Encoding, true
}

// RememberEncoding retient un encodage pour le contenu actuellement en cache,
// sans le réécrire — le choix explicite de l'utilisateur, par exemple.
func (s *Store) RememberEncoding(notePath, encoding string) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	entry, ok := s.entries[notePath]
	if !ok {
		return fmt.Errorf("store: %s n'est pas en cache", notePath)
	}
	content, err := os.ReadFile(s.blobPath(entry.Cache))
	if err != nil {
		return fmt.Errorf("store: [%s] lecture du cache de %s: %w", CodeStorageIO, notePath, err)
	}
	if entry.setEncoding(content, encoding) {
		return s.save()
	}
	return nil
}

// setEncoding pose l'encodage d'un contenu, et dit s'il a changé.
func (e *Entry) setEncoding(content []byte, encoding string) bool {
	hash := ""
	if encoding != "" {
		hash = contentHash(content)
	}
	if e.Encoding == encoding && e.EncodedHash == hash {
		return false
	}
	e.Encoding, e.EncodedHash = encoding, hash
	return true
}

// unchangedLocked dit si réenregistrer ce contenu serait sans effet : le cache
// le porte déjà, et l'état de la file correspond à celui de l'entrée.
//
// La seconde condition n'est pas de la superstition : une note peut se trouver
// sale sans rien avoir en file — la déduplication d'une frappe arrivée pendant
// une passe de synchronisation y suffit. Repasser par le chemin normal la remet
// en file, là où un raccourci l'y laisserait. Ce n'est qu'un demi-remède :
// l'éditeur n'écrit pas ce qu'il n'a pas modifié, donc il n'appelle rien du tout
// sur la note bloquée. requeueOrphanWritesLocked porte l'autre moitié.
func (s *Store) unchangedLocked(notePath string, content []byte) bool {
	entry, ok := s.entries[notePath]
	if !ok || entry.Size != int64(len(content)) {
		return false
	}
	if entry.Dirty && !s.hasQueuedWriteLocked(notePath) {
		return false
	}

	cached, err := os.ReadFile(s.blobPath(entry.Cache))
	if err != nil {
		// Blob illisible : on réécrit plutôt que de conclure à l'identité.
		return false
	}
	return bytes.Equal(cached, content)
}

func (s *Store) hasQueuedWriteLocked(notePath string) bool {
	for _, op := range s.queue {
		if op.Kind == OpWrite && op.Path == notePath {
			return true
		}
	}
	return false
}

// Accept enregistre une version reçue du serveur : le cache est alors aligné,
// donc propre, et rien n'est mis en file.
//
// Sans condition : réservé aux chemins que personne d'autre ne peut toucher
// pendant l'appel réseau — une copie de conflit qu'on vient de nommer, une
// note qu'on vient de créer. Partout ailleurs, AcceptIfUnchanged.
func (s *Store) Accept(notePath string, content []byte, etag string) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	if err := s.acceptLocked(notePath, content, etag); err != nil {
		return err
	}
	return s.save()
}

// AcceptIfUnchanged enregistre une version reçue du serveur seulement si
// l'entrée est restée celle qui a été observée avant l'appel réseau.
//
// Le refus n'est pas une erreur : la note a bougé localement, elle reste telle
// quelle et la synchronisation suivante la confrontera au serveur. Accepter
// quand même remplaçait la frappe par la version distante et la marquait
// propre — elle n'existait plus nulle part.
func (s *Store) AcceptIfUnchanged(notePath string, obs Observation, content []byte, etag string) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if !s.unchangedSinceLocked(notePath, obs) {
		return false, nil
	}
	if err := s.acceptLocked(notePath, content, etag); err != nil {
		return false, err
	}
	return true, s.save()
}

func (s *Store) acceptLocked(notePath string, content []byte, etag string) error {
	cache := ""
	if old, ok := s.entries[notePath]; ok {
		cache = old.Cache
	}
	if cache == "" {
		var err error
		cache, err = s.newCacheNameLocked(remoteCachePrefix)
		if err != nil {
			return fmt.Errorf("store: [%s] génération de l'identifiant de %s: %w", CodeStorageIO, notePath, err)
		}
		s.writeSidecarLocked(&Entry{Path: notePath, Cache: cache})
	}
	if err := s.writeBlob(cache, notePath, content); err != nil {
		return err
	}
	entry := &Entry{
		Path:       notePath,
		Cache:      cache,
		ETag:       etag,
		Dirty:      false,
		BaseHash:   contentHash(content),
		Size:       int64(len(content)),
		LocalMod:   time.Now().UTC(),
		LastAccess: time.Now().UTC(),
	}
	// L'encodage retenu suit : il ne vaut que pour son empreinte, donc il
	// s'applique encore si le serveur a renvoyé le contenu qu'on lui avait
	// écrit, et plus du tout sinon. Le perdre ici l'effaçait à chaque
	// réouverture, puisque ReadNote rafraîchit toute note propre.
	if old, ok := s.entries[notePath]; ok {
		entry.Encoding, entry.EncodedHash = old.Encoding, old.EncodedHash
	}
	s.touchLocked(entry)
	s.entries[notePath] = entry
	return nil
}

func (s *Store) putLocked(notePath string, content []byte, encoding string, enqueue bool) error {
	entry, ok := s.entries[notePath]
	if !ok {
		cache, err := s.newCacheNameLocked(localCachePrefix)
		if err != nil {
			return fmt.Errorf("store: [%s] génération de l'identifiant de %s: %w", CodeStorageIO, notePath, err)
		}
		entry = &Entry{Path: notePath, Cache: cache}
		s.writeSidecarLocked(entry)
	}
	if err := s.writeBlob(entry.Cache, notePath, content); err != nil {
		return err
	}
	if !ok {
		s.entries[notePath] = entry
	}
	// En mode local, une note n'est jamais « en attente d'envoi » : il n'y a
	// pas d'envoi. La marquer sale ferait compter des opérations qui
	// n'existent pas et ferait chercher à requeueOrphanWritesLocked une file
	// à réparer.
	entry.Dirty = !s.localOnly
	entry.setEncoding(content, encoding)
	entry.Size = int64(len(content))
	entry.LocalMod = time.Now().UTC()
	entry.LastAccess = entry.LocalMod
	s.touchLocked(entry)

	if enqueue {
		s.enqueueLocked(Operation{Kind: OpWrite, Path: notePath})
	}
	return s.save()
}

func (s *Store) writeBlob(cache, notePath string, content []byte) error {
	if err := s.ensureSpaceLocked(notePath, int64(len(content))); err != nil {
		return err
	}
	if err := writeAtomic(s.blobPath(cache), content); err != nil {
		return fmt.Errorf("store: [%s] remplacement du cache de %s: %w", CodeStorageIO, notePath, err)
	}
	return nil
}

// Delete retire une note ou un dossier du cache et inscrit la suppression en
// file. Sur un dossier, la descendance part avec lui, comme côté serveur.
func (s *Store) Delete(itemPath string) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	expectedETag, vue := s.expectedVersionLocked(itemPath)
	if s.folders[itemPath] {
		return fmt.Errorf("store: [STRUCTURAL_OFFLINE_FOLDER] suppression différée du dossier %s refusée", itemPath)
	}
	s.dropLocked(itemPath)
	s.enqueueLocked(Operation{Kind: OpDelete, Path: itemPath, ExpectedETag: expectedETag, ExpectedSeen: vue})
	return s.save()
}

// expectedVersionLocked retrouve la version observée avant qu'une opération
// locale ne retire ou ne déplace son entrée. Un ETag vide est volontairement
// conservé : une ancienne file ne doit jamais autoriser une mutation distante
// destructive sans version de référence.
//
// Une note connue sans ETag ni contenu — vue par la seule recherche — a
// encore sa taille et sa date : elles servent de référence à défaut (voir
// SeenVersion). Une entrée du cache n'en reçoit jamais : sans ETag, c'est une
// note créée ici, que le serveur n'a jamais vue.
func (s *Store) expectedVersionLocked(itemPath string) (string, *SeenVersion) {
	if entry, ok := s.entries[itemPath]; ok {
		return entry.ETag, nil
	}
	if known, ok := s.known[itemPath]; ok {
		if known.ETag == "" && !known.ModTime.IsZero() {
			return "", &SeenVersion{Size: known.Size, ModTime: known.ModTime}
		}
		return known.ETag, nil
	}
	return "", nil
}

// dropLocked retire du cache un chemin et tout ce qu'il contient.
//
// Les blobs ne sont pas effacés ici : ils sont mis de côté, et save les efface
// une fois l'index écrit. Effacés d'abord, un index impossible à écrire
// (disque plein) les aurait encore désignés, et une note locale serait restée
// listée sans pouvoir s'ouvrir.
func (s *Store) dropLocked(itemPath string) {
	for p, entry := range s.entries {
		if p == itemPath || strings.HasPrefix(p, itemPath+"/") {
			blob := s.blobPath(entry.Cache)
			if err := os.Rename(blob, blob+deletingExt); err == nil {
				s.suppressions = append(s.suppressions, entry.Cache)
			} else {
				// Blob déjà absent, ou impossible à renommer : on ne peut
				// plus que tenter de l'effacer, comme avant.
				_ = os.Remove(blob)
				_ = os.Remove(s.sidecarPath(entry.Cache))
			}
			delete(s.entries, p)
		}
	}
	s.forgetFolderLocked(itemPath)
	s.forgetKnownLocked(itemPath)
}

// Rename déplace une note dans le cache et inscrit le déplacement en file.
// À utiliser quand le renommage n'a pas encore atteint le serveur. Une cible
// que le cache sait occupée est refusée : le serveur la refuserait aussi, et
// d'ici là la note visée aurait été écrasée dans le cache.
func (s *Store) Rename(from, to string) error {
	return s.rename(from, to, true, true)
}

// RenameLocal déplace une note dans le cache sans rien inscrire en file.
// À utiliser quand le serveur a déjà appliqué le renommage : le rejouer
// échouerait, la source n'existant plus là-bas. Le serveur fait foi, donc une
// entrée qui occuperait encore la cible est périmée et se laisse écraser.
func (s *Store) RenameLocal(from, to string) error {
	return s.rename(from, to, false, false)
}

// RenameOnDevice déplace une note ou un dossier quand l'appareil est le seul
// stockage : rien en file, et une cible occupée refusée — il n'y a pas de
// serveur pour dire qu'elle est périmée, c'est une vraie note.
func (s *Store) RenameOnDevice(from, to string) error {
	return s.rename(from, to, false, true)
}

func (s *Store) rename(from, to string, enqueue, refuseTaken bool) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	if err := s.renameLocked(from, to, enqueue, refuseTaken); err != nil {
		return err
	}
	return s.save()
}

// renameLocked porte le renommage sans écrire l'index. L'appelant doit
// détenir le verrou, et sauvegarder.
func (s *Store) renameLocked(from, to string, enqueue, refuseTaken bool) error {
	// Rien à faire, et surtout rien à tenter : le chemin de cache dérive du
	// chemin de note, donc la boucle plus bas réécrirait le fichier puis le
	// supprimerait comme s'il s'agissait de l'ancien. Renommer une note sous
	// son propre nom effaçait ainsi son contenu.
	if from == to {
		return nil
	}

	expectedETag, vue := s.expectedVersionLocked(from)
	if enqueue && s.folders[from] {
		return fmt.Errorf("store: [STRUCTURAL_OFFLINE_FOLDER] déplacement différé du dossier %s refusé", from)
	}
	if refuseTaken && s.occupeLocked(to, from, false) {
		return fmt.Errorf("store: [%s] %s existe déjà", CodeTargetExists, to)
	}

	// Les sous-dossiers suivent leur parent, vides compris : ne réinscrire que
	// la cible les faisait disparaître du sélecteur de destination, et pour
	// de bon en mode local, où aucun listing serveur ne les rapporte.
	type dossierDeplace struct {
		path        string
		permissions string
	}
	dossiers := make([]dossierDeplace, 0)
	for d := range s.folders {
		if suffixe, ok := sousChemin(d, from); ok {
			dossiers = append(dossiers, dossierDeplace{
				path:        to + suffixe,
				permissions: s.folderPermissions[d],
			})
		}
	}
	if len(dossiers) > 0 {
		s.forgetFolderLocked(from)
		for _, d := range dossiers {
			s.rememberFolderLocked(d.path)
			s.folderPermissions[d.path] = d.permissions
		}
	}

	// La descendance suit. Le cas ne se présente que pour un dossier renommé
	// côté serveur — le renommage différé d'un dossier est refusé plus haut —
	// et une note laissée sous l'ancien chemin décrirait alors un fichier qui
	// n'existe plus là-bas : illisible hors connexion, et prétendant une
	// version que le prochain envoi opposerait à un chemin disparu.
	deplacees := make([]string, 0, 1)
	for chemin := range s.entries {
		if _, ok := sousChemin(chemin, from); ok {
			deplacees = append(deplacees, chemin)
		}
	}
	sort.Strings(deplacees)

	// Le nom physique est stable : un déplacement ne touche jamais au blob,
	// seulement à son double. Si le processus s'arrête avant la sauvegarde de
	// l'index, l'index retrouvé désigne encore le blob sous l'ancien chemin.
	for _, chemin := range deplacees {
		suffixe, _ := sousChemin(chemin, from)
		cible := to + suffixe
		entry := s.entries[chemin]
		entry.Path = cible
		s.writeSidecarLocked(entry)
		s.touchLocked(entry)
		delete(s.entries, chemin)
		s.entries[cible] = entry
	}

	// Les écritures en attente suivent aussi, et c'est le cœur du correctif.
	// Laissée sous l'ancien chemin, une écriture est perdue : la passe suivante
	// n'y trouve plus de contenu à envoyer et la retire de la file, laissant la
	// note marquée « en attente d'envoi » pour toujours et sa modification à
	// quai. C'est arrivé en conditions réelles.
	ecritures := s.dequeueWritesUnderLocked(from)

	s.renameKnownLocked(from, to)

	if enqueue {
		s.enqueueLocked(Operation{Kind: OpMove, Path: from, Target: to, ExpectedETag: expectedETag, ExpectedSeen: vue})
	}
	// Réinscrites après le déplacement, jamais avant : tant que le serveur n'a
	// pas vu le nouveau chemin, il n'y a rien à y écrire.
	for _, chemin := range ecritures {
		suffixe, _ := sousChemin(chemin, from)
		s.enqueueLocked(Operation{Kind: OpWrite, Path: to + suffixe})
	}
	return nil
}

// dequeueWritesUnderLocked retire de la file les écritures visant un chemin ou
// sa descendance, et renvoie ces chemins dans l'ordre où ils y figuraient.
func (s *Store) dequeueWritesUnderLocked(base string) []string {
	var retirees []string
	restantes := s.queue[:0]
	for _, op := range s.queue {
		if op.Kind == OpWrite {
			if _, ok := sousChemin(op.Path, base); ok {
				retirees = append(retirees, op.Path)
				continue
			}
		}
		restantes = append(restantes, op)
	}
	s.queue = restantes
	return retirees
}

// takenLocked dit si le cache connaît déjà quelque chose à ce chemin : une
// note détenue ou seulement inventoriée, un dossier retenu, ou un dossier
// implicite — le parent d'une note, que rien n'a inscrit comme dossier.
//
// La comparaison se fait en forme Unicode NFC : « café » écrit d'un seul
// caractère et « café » écrit avec un accent combinant s'affichent pareil, et
// les laisser coexister donnait deux notes au nom identique à l'écran.
func (s *Store) takenLocked(chemin string) bool {
	return s.occupeLocked(chemin, "", false)
}

// occupeLocked est takenLocked avec deux réglages :
//
//   - sauf : un chemin dont la descendance est ignorée, "" pour aucun. Un
//     renommage ne doit pas buter sur sa propre source, sans quoi renommer
//     « café » (NFD) en « café » (NFC) pour le corriger serait refusé ;
//   - seulementEquivalent : ne compter que les chemins équivalents mais
//     écrits autrement. Le serveur, lui, voit déjà les chemins identiques ;
//     c'est la seule chose qu'il ne voit pas.
func (s *Store) occupeLocked(chemin, sauf string, seulementEquivalent bool) bool {
	cle := cleNom(chemin)
	occupe := func(p string) bool {
		if sauf != "" {
			if _, ok := sousChemin(p, sauf); ok {
				return false
			}
		}
		if _, ok := sousChemin(cleNom(p), cle); !ok {
			return false
		}
		if seulementEquivalent {
			_, identique := sousChemin(p, chemin)
			return !identique
		}
		return true
	}
	for p := range s.entries {
		if occupe(p) {
			return true
		}
	}
	for p := range s.known {
		if occupe(p) {
			return true
		}
	}
	for d := range s.folders {
		if occupe(d) {
			return true
		}
	}
	return false
}

// cleNom rend la forme de comparaison d'un chemin : NFC. Sans allocation pour
// un chemin déjà en NFC, ce qui est le cas courant.
func cleNom(chemin string) string {
	return norm.NFC.String(chemin)
}

// OccupeEquivalent dit si le cache connaît, à un chemin qui s'affiche comme
// celui-ci mais s'écrit autrement en Unicode, une note ou un dossier — hors
// de la descendance de sauf ("" pour aucun).
//
// Les gestes faits en ligne s'en servent avant d'appeler le serveur : il
// refuse un nom déjà pris, mais il accepte « café » (NFC) à côté de « café »
// (NFD).
func (s *Store) OccupeEquivalent(chemin, sauf string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.occupeLocked(chemin, sauf, true)
}

// EnsureFolder retient un dossier et inscrit sa création en file d'attente.
//
// Refusé si une note occupe ce chemin ou l'un de ses parents : le serveur le
// refuserait, et dans le cache la note et le dossier se confondraient —
// supprimer l'un effaçait l'autre.
func (s *Store) EnsureFolder(dir string) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	for chemin := strings.Trim(dir, "/"); chemin != "." && chemin != ""; chemin = path.Dir(chemin) {
		_, detenue := s.entries[chemin]
		_, connue := s.known[chemin]
		if detenue || connue {
			return fmt.Errorf("store: [%s] une note occupe déjà %s", CodeTargetExists, chemin)
		}
	}
	// Un dossier au même nom à l'écran, mais écrit autrement en Unicode, ferait
	// un doublon visuel : refusé comme une cible occupée.
	if s.occupeLocked(strings.Trim(dir, "/"), "", true) {
		return fmt.Errorf("store: [%s] %s existe déjà", CodeTargetExists, dir)
	}
	s.rememberFolderLocked(dir)
	s.enqueueLocked(Operation{Kind: OpMkdir, Path: dir})
	return s.save()
}

// RememberFolder retient un dossier vu sur le serveur, sans rien mettre en
// file : il existe déjà là-bas.
func (s *Store) RememberFolder(dir string) error {
	return s.RememberFolderPermissions(dir, "")
}

// RememberFolderPermissions retient un dossier et les capacités annoncées par
// le serveur. Le chemin vide désigne la racine du dossier de notes.
func (s *Store) RememberFolderPermissions(dir, permissions string) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	s.rememberFolderLocked(dir)
	if s.folderPermissions == nil {
		s.folderPermissions = map[string]string{}
	}
	s.folderPermissions[strings.Trim(dir, "/")] = permissions
	return s.save()
}

// rememberFolderLocked retient un dossier et tous ses parents.
func (s *Store) rememberFolderLocked(dir string) {
	dir = strings.Trim(dir, "/")
	current := ""
	for _, segment := range strings.Split(dir, "/") {
		if segment == "" {
			continue
		}
		if current == "" {
			current = segment
		} else {
			current += "/" + segment
		}
		s.folders[current] = true
	}
}

// Folders renvoie les dossiers connus, triés.
func (s *Store) Folders() []string {
	s.mu.Lock()
	defer s.mu.Unlock()

	out := make([]string, 0, len(s.folders))
	for d := range s.folders {
		out = append(out, d)
	}
	sort.Strings(out)
	return out
}

// FolderPermissions renvoie les droits mémorisés d'un dossier. Une chaîne vide
// signifie « inconnus » et doit conserver le comportement permissif historique.
func (s *Store) FolderPermissions(dir string) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.folderPermissions[strings.Trim(dir, "/")]
}

// Permissions renvoie les droits connus d'une note ou, à défaut, d'un dossier.
func (s *Store) Permissions(itemPath string) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	itemPath = strings.Trim(itemPath, "/")
	if known, ok := s.known[itemPath]; ok {
		return known.Permissions
	}
	return s.folderPermissions[itemPath]
}

// forgetFolderLocked oublie un dossier et sa descendance.
func (s *Store) forgetFolderLocked(dir string) {
	for d := range s.folders {
		if d == dir || strings.HasPrefix(d, dir+"/") {
			delete(s.folders, d)
		}
	}
	for d := range s.folderPermissions {
		if d == dir || strings.HasPrefix(d, dir+"/") {
			delete(s.folderPermissions, d)
		}
	}
}

// Forget retire un chemin du cache sans rien inscrire en file. Sert quand le
// serveur signale qu'une note ou un dossier a disparu.
func (s *Store) Forget(itemPath string) error {
	s.mu.Lock()
	defer s.mu.Unlock()

	s.dropLocked(itemPath)
	return s.save()
}

// ForgetIfUnchanged est à Forget ce qu'AcceptIfUnchanged est à Accept : une
// note modifiée pendant l'appel réseau n'est pas oubliée, sa frappe avec.
func (s *Store) ForgetIfUnchanged(itemPath string, obs Observation) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()

	if !s.unchangedSinceLocked(itemPath, obs) {
		return false, nil
	}
	s.dropLocked(itemPath)
	return true, s.save()
}

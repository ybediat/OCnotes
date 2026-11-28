package opencloud

import (
	"errors"
	"fmt"
	"net/http"
)

// Erreurs sentinelles, à tester avec errors.Is.
//
// ErrConflict est la plus importante : c'est elle qui signale qu'une écriture
// a été refusée parce que la version distante avait changé. Toute la
// stratégie de synchronisation repose dessus.
var (
	ErrNotFound     = errors.New("opencloud: ressource introuvable")
	ErrConflict     = errors.New("opencloud: la version distante a changé")
	ErrExists       = errors.New("opencloud: la ressource existe déjà")
	ErrUnauthorized = errors.New("opencloud: authentification refusée")
	ErrForbidden    = errors.New("opencloud: opération non autorisée")

	// ErrOffline signale que le serveur n'a pas pu être joint : la requête
	// n'a jamais abouti, par opposition à un serveur qui répond une erreur.
	//
	// La distinction est ce qui permet aux couches hautes de basculer sur le
	// cache plutôt que de remonter un échec. Un 404 veut dire « ça n'existe
	// pas » ; une coupure réseau ne veut rien dire du tout sur le contenu.
	ErrOffline = errors.New("opencloud: serveur injoignable")
)

// Étiquettes de catégorie d'erreur.
//
// Elles apparaissent entre crochets dans le message et permettent de
// reconnaître la nature d'une erreur sans analyser du texte en français.
// C'est indispensable à la façade Android : gomobile ne transmet qu'une
// chaîne de caractères, l'erreur typée ne franchit pas la frontière.
const (
	CodeUnauthorized = "AUTH"
	CodeForbidden    = "FORBIDDEN"
	CodeConflict     = "CONFLICT"
	CodeNotFound     = "NOTFOUND"
	CodeHTTP         = "HTTP"
	CodeOffline      = "OFFLINE"

	// CodeLocked : 423, la ressource est verrouillée par un autre client
	// (application Office, client de bureau). Le serveur annonce « Dav: 1, 3 »
	// sans la classe 2, mais un LOCK y fonctionne bel et bien : un verrou fait
	// refuser PUT, MOVE et DELETE (constaté le 28/11/2026). L'éditeur web
	// Markdown, lui, ne verrouille pas.
	CodeLocked = "LOCKED"
	// CodeQuotaExceeded : 507, l'espace de l'utilisateur est plein. Un PUT
	// qui tient dans le reste passe encore (constaté le 28/11/2026).
	CodeQuotaExceeded = "QUOTA_EXCEEDED"
)

// HTTPError porte le détail d'une réponse HTTP en échec.
type HTTPError struct {
	Method string
	URL    string
	Status int
	Body   string

	// Conflict force la lecture « conflit » d'un statut qui ne l'est pas
	// d'ordinaire. ownCloud Infinite Scale répond 409 (et non 412) à un PUT
	// dont l'If-Match est périmé ; le client le pose sur les écritures
	// conditionnelles, là seulement où ce 409 ne peut pas dire autre chose.
	Conflict bool
}

func (e *HTTPError) isConflict() bool {
	return e.Status == http.StatusPreconditionFailed || e.Conflict
}

// Code renvoie l'étiquette de catégorie correspondant au statut.
func (e *HTTPError) Code() string {
	if e.isConflict() {
		return CodeConflict
	}
	switch e.Status {
	case http.StatusNotFound:
		return CodeNotFound
	case http.StatusUnauthorized:
		return CodeUnauthorized
	case http.StatusForbidden:
		return CodeForbidden
	case http.StatusLocked:
		return CodeLocked
	case http.StatusInsufficientStorage:
		return CodeQuotaExceeded
	}
	return CodeHTTP
}

func (e *HTTPError) Error() string {
	base := fmt.Sprintf("opencloud: [%s] %s %s: HTTP %d", e.Code(), e.Method, e.URL, e.Status)
	if e.Body != "" {
		return base + ": " + e.Body
	}
	return base
}

// Unwrap rattache les codes HTTP sans ambiguïté à une erreur sentinelle.
//
// 405 n'y figure pas volontairement : sa signification dépend de la méthode
// (sur MKCOL il indique que la ressource existe déjà, ailleurs que le verbe
// est refusé). Mkdir fait cette traduction lui-même.
func (e *HTTPError) Unwrap() error {
	if e.isConflict() {
		return ErrConflict
	}
	switch e.Status {
	case http.StatusNotFound:
		return ErrNotFound
	case http.StatusUnauthorized:
		return ErrUnauthorized
	case http.StatusForbidden:
		return ErrForbidden
	}
	return nil
}

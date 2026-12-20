[English version below](#english-version)
# Connexion OIDC expérimentale

OCnotes conserve la connexion par App Token comme méthode principale. Le
bouton **Se connecter avec le navigateur** utilise Authorization Code avec
PKCE et exige que l'administrateur du serveur ait enregistré OCnotes comme
client public.

Deux façons d'y parvenir, selon la façon dont le serveur authentifie :

- **IdP externe** (Keycloak, Authentik, Zitadel, Entra ID…) — **méthode
  recommandée.** Le client se déclare sur le fournisseur ; la configuration
  d'OpenCloud n'est pas touchée. Voir [IdP externe](#idp-externe-keycloak-authentik-zitadel-entra-id).
- **IdP intégré d'OpenCloud** — possible, mais l'admin devient responsable de
  **toute** la liste des clients. Lire l'avertissement ci-dessous avant de s'y
  engager.
- **ownCloud Infinite Scale (OCIS)** — compatible, avec une procédure
  d'enregistrement différente de celle d'OpenCloud. Voir
  [ownCloud Infinite Scale](#owncloud-infinite-scale).

## Client du serveur OpenCloud intégré

> ⚠️ **Déclarer un client, c'est reprendre la liste entière.**
>
> Dès que la section `clients` du service IDP est définie, OpenCloud **cesse
> de générer** les clients standard (`web`, `OpenCloudDesktop`,
> `OpenCloudAndroid`, `OpenCloudIOS`). La doc OpenCloud est explicite : la
> section « doit contenir la configuration de **tous** les clients, y compris
> les standard ». Il n'y a **ni fusion, ni dossier *drop-in*, ni
> enregistrement dynamique** : impossible de n'ajouter qu'OCnotes.
>
> Conséquence : si une mise à jour d'OpenCloud change un client par défaut
> (nouveau `redirect_uri` du client `web`, par exemple) et que votre liste
> figée ne suit pas, c'est l'interface web ou les applications officielles qui
> cassent — pas OCnotes.

Pour limiter ce risque :

1. **La liste par défaut n'est dans aucun fichier de votre serveur** : c'est un
   défaut *compilé* du service IDP. `opencloud init` ne l'écrit pas. La
   référence qui fait foi est la page
   [IDP YAML config](https://docs.opencloud.eu/docs/dev/server/services/idp/yaml-config)
   de la documentation — un export autogénéré de la config par défaut — **à la
   version de votre serveur** (sélecteur de version de la doc, ou le dossier
   `services/idp` du dépôt `opencloud-eu/opencloud` au tag correspondant).
2. **Recopiez ce bloc `clients` de référence** dans votre fichier, normalement vous n'avez pas besoin de
   remplacer `{{OC_URL}}` par l'URL publique de votre serveur dans l'entrée
   `web`. Si ça ne marche pas vous pouvez essayer de remplacé par votre nom de domaine.
4. **Ajoutez l'entrée `OCnotesAndroid`** en fin de liste, sans toucher aux
   autres.
5. **À chaque montée de version d'OpenCloud**, rouvrez la même page de doc pour
   la nouvelle version, `diff` contre votre fichier, reportez les écarts sur
   les entrées standard.

La liste par défaut verifié en version 7.2.4 :

```yaml
clients:
  - id: web
    name: OpenCloud Web App
    trusted: true
    secret: ""
    redirect_uris:
      - '{{OC_URL}}/'
      - '{{OC_URL}}/oidc-callback.html'
      - '{{OC_URL}}/oidc-silent-redirect.html'
    post_logout_redirect_uris: []
    origins:
      - '{{OC_URL}}'
    application_type: ""
  - id: OpenCloudDesktop
    name: OpenCloud Desktop Client
    trusted: false
    secret: ""
    redirect_uris:
      - http://127.0.0.1
      - http://localhost
    post_logout_redirect_uris: []
    origins: []
    application_type: native
  - id: OpenCloudAndroid
    name: OpenCloud Android App
    trusted: false
    secret: ""
    redirect_uris:
      - oc://android.opencloud.eu
    post_logout_redirect_uris:
      - oc://android.opencloud.eu
    origins: []
    application_type: native
  - id: OpenCloudIOS
    name: OpenCloud iOS App
    trusted: false
    secret: ""
    redirect_uris:
      - oc://ios.opencloud.eu
    post_logout_redirect_uris:
      - oc://ios.opencloud.eu
    origins: []
    application_type: native
  # --- ajout OCnotes, ne touche pas aux entrées ci-dessus ---
  - id: OCnotesAndroid
    name: OCnotes Android App
    trusted: false
    secret: ""
    redirect_uris:
      - eu.ocnotes://oauth2redirect
    post_logout_redirect_uris: []
    origins: []
    application_type: native
```

Le client OCnotes est public : aucun secret statique ne doit être embarqué dans
l'APK. OCnotes demande les scopes `openid profile email offline_access` et
génère une preuve PKCE S256 pour chaque connexion.

### Où poser cette liste

Selon l'installation :

| Déploiement | Fichier |
|---|---|
| Paquet Linux `.deb` / `.rpm` (systemd, utilisateur `opencloud`) | `/var/lib/opencloud/config/idp.yaml` |
| Binaire / installation locale | `$HOME/.opencloud/config/idp.yaml` |
| Docker / compose | `/etc/opencloud/idp.yaml` (volume monté) |

Trois pièges de configuration :

- **Les variables d'environnement l'emportent toujours** sur les fichiers, et
  `idp.yaml` l'emporte sur `opencloud.yaml`. Si des `IDP_*` ou un bloc
  `idp: { clients: [...] }` de `opencloud.yaml` définissent déjà des clients,
  votre `idp.yaml` peut être masqué ou fusionné de façon inattendue.
- **`idp.yaml` peut être régénéré** par l'outillage de déploiement (templates,
  ré-init, montée de version), ce qui écraserait votre liste. Si c'est le cas
  chez vous, mettez plutôt le bloc `clients` dans `opencloud.yaml`.
- Les clés `flow`, `pkce` et `scopes` ne font **pas** partie des entrées
  `clients` : le protocole et les scopes sont portés par la requête de
  l'application, inutile de les ajouter au YAML.

Il n'est pas nécessaire de remplacer `OpenCloudAndroid` dans WebFinger :
OCnotes s'en sert pour découvrir l'issuer et les scopes, puis emploie son
identifiant propre `OCnotesAndroid`. L'application OpenCloud officielle
continue d'utiliser son client et son URI de retour.

## Contrôle rapide (IdP intégré)

La requête suivante doit renvoyer une redirection vers la page de connexion,
et non une erreur `invalid_client` ou `invalid_redirect_uri` :

```text
GET /signin/v1/identifier/_/authorize
    ?client_id=OCnotesAndroid
    &redirect_uri=eu.ocnotes%3A%2F%2Foauth2redirect
    &response_type=code
    &scope=openid%20profile%20email%20offline_access
    &code_challenge=<preuve-PKCE>
    &code_challenge_method=S256
```

Après modification de la configuration, redémarrer le service IDP ou le
conteneur OpenCloud qui le porte.

## ownCloud Infinite Scale

> ⚠️ **Compatibilité expérimentale.** Testée en **7.x** (IdP 7.2.0) et en
> **8.2.0**, en Docker : les opérations de fichiers (App Token) passent les
> tests d'intégration, et la connexion OIDC par navigateur a abouti — création
> et écriture d'une note dans l'application, relue ensuite depuis l'interface
> web. Le renouvellement du jeton sur la durée et les autres versions d'OCIS
> n'ont pas été vérifiés.

OCIS et OpenCloud partagent la même base : WebFinger, LibreGraph, WebDAV et
l'IdP intégré sont compatibles. Trois différences à connaître.

### Différences avec OpenCloud

- **Conflits d'écriture : 409 au lieu de 412.** Sur un `If-Match` périmé, OCIS
  répond `409`. OCnotes le traite comme un conflit sur les écritures
  conditionnelles ; rien à configurer.
- **`If-None-Match: *` est ignoré** par OCIS. La protection des notes créées
  hors connexion repose sur la vérification d'existence faite par l'application.
- **WebFinger sans scopes.** OCIS ne publie pas la propriété de scopes propre à
  OpenCloud : OCnotes retombe sur `openid profile email offline_access`, que
  l'IdP d'OCIS accepte.

### Enregistrer le client OCnotes

Il n'existe **aucune variable d'environnement** pour désigner le fichier de
registration de l'IdP. Le fichier `…/idp/tmp/identifier-registration.yaml` est
**regénéré à chaque démarrage** à partir de la configuration du service : le
modifier à la main est inutile, il est écrasé.

La liste des clients se déclare dans **`idp.yaml`**, à côté de `ocis.yaml`
(`/etc/ocis/idp.yaml` dans le conteneur, si `OCIS_CONFIG_DIR=/etc/ocis`).

> ⚠️ Comme avec OpenCloud, **déclarer `clients` remplace toute la liste par
> défaut** (`web`, applications de bureau, Android et iOS). Il faut donc la
> recopier en entier avant d'ajouter OCnotes.

1. **Partez du fichier généré**, qui contient les clients par défaut de *votre*
   version, avec vos URL déjà substituées :
   ```bash
   cp <data>/idp/tmp/identifier-registration.yaml <config>/idp.yaml
   ```
2. **Ajoutez l'entrée OCnotes en fin de liste**, avec **la même indentation que
   les entrées existantes** :
   ```yaml
   - id: OCnotesAndroid
     name: OCnotes Android App
     trusted: false
     secret: ""
     redirect_uris:
     - eu.ocnotes://oauth2redirect
     origins: []
     application_type: native
   ```
   Les clés d'une entrée OCIS sont `id`, `name`, `trusted`, `secret`,
   `redirect_uris`, `origins` et `application_type`. Il n'y a pas de
   `post_logout_redirect_uris`, contrairement à OpenCloud.
3. **Vérifiez que le YAML est valide** avant de redémarrer :
   ```bash
   python3 -c "import yaml; print([c['id'][:12] for c in yaml.safe_load(open('idp.yaml'))['clients']])"
   ```
4. **Redémarrez** le service puis contrôlez que le client est pris en compte :
   ```bash
   docker compose restart ocis
   docker exec ocis grep -n OCnotes /var/lib/ocis/idp/tmp/identifier-registration.yaml
   ```

Une erreur d'indentation sur la nouvelle entrée rend le YAML invalide : l'IdP
ignore alors la liste, retombe sur ses défauts et refuse OCnotes. Le journal
affiche `Unknown redirect uri: eu.ocnotes://oauth2redirect`.

### Contrôle rapide (OCIS)

La requête de [contrôle de l'IdP intégré](#contrôle-rapide-idp-intégré) doit
renvoyer un `302` vers la page de connexion (et non un `500`). Un échange de
code sans secret doit répondre `invalid_grant` — preuve que le client est
accepté comme **client public** — et non `invalid client_secret`.

> Les clients Android et iOS par défaut d'OCIS portent un **secret** : ils
> exigent qu'il soit envoyé à l'échange du code. OCnotes n'en envoie pas, d'où
> la nécessité d'un client dédié, déclaré avec `secret: ""`.

## IdP externe (Keycloak, Authentik, Zitadel, Entra ID…)

Quand OpenCloud délègue l'authentification à un fournisseur externe plutôt qu'à
son IdP intégré, OCnotes n'a rien de spécifique à faire côté protocole : il lit
l'`issuer` annoncé par le **WebFinger du serveur OpenCloud**, puis le
`/.well-known/openid-configuration` de cet issuer. Trois conditions sont à
réunir côté fournisseur, une côté OpenCloud.

### Côté fournisseur : un client public natif

Déclarer un client avec **exactement** cet identifiant — il est compilé dans
l'APK, l'administrateur ne peut pas en choisir un autre :

| Champ | Valeur |
|---|---|
| Client ID | `OCnotesAndroid` |
| Type | public / natif, **sans secret** |
| Flux autorisé | Authorization Code |
| PKCE | obligatoire, méthode `S256` |
| Redirect URI | `eu.ocnotes://oauth2redirect` |
| Scopes accordables | `openid`, `profile`, `email`, `offline_access` |

`offline_access` — ou l'équivalent qui déclenche l'émission d'un refresh token —
est indispensable : sans lui, la session meurt à l'expiration du premier access
token, sans renouvellement silencieux possible.

Le fournisseur doit émettre un **ID token** portant un claim `sub` stable :
OCnotes s'en sert comme identifiant de compte local. Un `sub` qui change d'une
connexion à l'autre ferait réapparaître un nouveau compte à chaque fois.

Certains IdP refusent les schémas d'URI personnalisés (`eu.ocnotes://…`) dans un
client « web » et exigent le type « natif » / « application mobile » : c'est
celui-là qu'il faut choisir.

### Côté OpenCloud : accepter les jetons de ce client

OCnotes envoie l'access token du fournisseur en `Bearer` aux API LibreGraph et
WebDAV. OpenCloud ne l'accepte que si sa propre configuration OIDC pointe le
**même issuer** et si l'**audience** (`aud`) du jeton est reconnue. Selon le
fournisseur, il faut soit ajouter `OCnotesAndroid` à la liste des audiences
admises par OpenCloud, soit configurer le fournisseur pour qu'il place
l'audience attendue par OpenCloud dans les jetons délivrés à ce client. Un
`401` systématique sur `me/drives` juste après une connexion navigateur réussie
est le symptôme d'une audience non reconnue.

### WebFinger

Aucune entrée à ajouter pour OCnotes : il réutilise le lien `issuer` que le
serveur OpenCloud publie déjà pour ses propres clients. Si le WebFinger expose
un bloc `properties` avec `http://opencloud.eu/ns/oidc/scopes`, OCnotes en tire
la liste des scopes ; sinon il retombe sur `openid profile email
offline_access`.

### Contrôle rapide

1. `GET <serveur>/.well-known/webfinger?resource=<serveur>&rel=http://openid.net/specs/connect/1.0/issuer`
   → un lien `href` vers l'issuer externe, en HTTPS.
2. `GET <issuer>/.well-known/openid-configuration`
   → `authorization_endpoint`, `token_endpoint`, et
   `code_challenge_methods_supported` contenant `S256`.
3. Une requête `authorize` sur cet `authorization_endpoint`, avec
   `client_id=OCnotesAndroid` et
   `redirect_uri=eu.ocnotes%3A%2F%2Foauth2redirect`, doit mener à la page de
   connexion du fournisseur — pas à `invalid_client` ni
   `invalid_redirect_uri`.

### Limites

Le redirect URI est un schéma personnalisé : une autre application installée
peut l'enregistrer aussi. PKCE empêche l'échange du code par un tiers, pas son
interception. Il n'y a pas d'enregistrement dynamique — l'identifiant
`OCnotesAndroid` est figé dans le binaire.


<a id="english-version"></a>

# English version

# Experimental OIDC sign-in

OCnotes keeps App Token sign-in as its primary authentication method. The **Sign in with browser** button uses Authorization Code with PKCE and requires the server administrator to register OCnotes as a public client.

There are two ways to do this, depending on how the server handles authentication:

- **External IdP** (Keycloak, Authentik, Zitadel, Entra ID, etc.) — **recommended method.** Register the client with the identity provider; no OpenCloud configuration needs to be changed. See [External IdP](https://github.com/ybediat/OCnotes/blob/main/docs/OIDC.md#external-idp-keycloak-authentik-zitadel-entra-id).
- **OpenCloud built-in IdP** — possible, but the administrator becomes responsible for the **entire** client list. Read the warning below before proceeding.
- **ownCloud Infinite Scale (OCIS)** — supported, with a registration procedure that differs from OpenCloud. See [ownCloud Infinite Scale](https://github.com/ybediat/OCnotes/blob/main/docs/OIDC.md#owncloud-infinite-scale).

## OpenCloud built-in IdP client

> ⚠️ **Registering one client means taking over the entire list.**
>
> As soon as the IDP service's `clients` section is defined, OpenCloud **stops generating** the standard clients (`web`, `OpenCloudDesktop`, `OpenCloudAndroid`, `OpenCloudIOS`). The OpenCloud documentation is explicit: this section **must contain the configuration for all clients, including the standard ones**. There is **no merging, no drop-in directory, and no dynamic registration**: you cannot simply add OCnotes.
>
> As a result, if an OpenCloud update changes a default client (for example, a new `redirect_uri` for the `web` client) and your fixed list is not updated accordingly, the web interface or official apps may stop working — not OCnotes.

To limit this risk:

1. **The default list is not stored in any file on your server**: it is a *compiled-in* default of the IDP service. `opencloud init` does not write it to disk. The authoritative reference is the [IDP YAML config](https://docs.opencloud.eu/docs/dev/server/services/idp/yaml-config) page in the documentation — an autogenerated export of the default configuration — **for the version running on your server** (use the documentation version selector, or the `services/idp` directory in the `opencloud-eu/opencloud` repository at the corresponding tag).
2. **Copy the reference `clients` block** into your file. Normally, you do not need to replace `{{OC_URL}}` with your server's public URL in the `web` entry. If that does not work, try replacing it with your domain name.
3. **Add the `OCnotesAndroid` entry** at the end of the list, without changing the other entries.
4. **Whenever you upgrade OpenCloud**, reopen the documentation page for the new version, run `diff` against your file, and apply any differences to the standard entries.

The default list below was verified against version 7.2.4:

```yaml
clients:
  - id: web
    name: OpenCloud Web App
    trusted: true
    secret: ""
    redirect_uris:
      - '{{OC_URL}}/'
      - '{{OC_URL}}/oidc-callback.html'
      - '{{OC_URL}}/oidc-silent-redirect.html'
    post_logout_redirect_uris: []
    origins:
      - '{{OC_URL}}'
    application_type: ""
  - id: OpenCloudDesktop
    name: OpenCloud Desktop Client
    trusted: false
    secret: ""
    redirect_uris:
      - http://127.0.0.1
      - http://localhost
    post_logout_redirect_uris: []
    origins: []
    application_type: native
  - id: OpenCloudAndroid
    name: OpenCloud Android App
    trusted: false
    secret: ""
    redirect_uris:
      - oc://android.opencloud.eu
    post_logout_redirect_uris:
      - oc://android.opencloud.eu
    origins: []
    application_type: native
  - id: OpenCloudIOS
    name: OpenCloud iOS App
    trusted: false
    secret: ""
    redirect_uris:
      - oc://ios.opencloud.eu
    post_logout_redirect_uris:
      - oc://ios.opencloud.eu
    origins: []
    application_type: native
  # --- OCnotes addition; do not modify the entries above ---
  - id: OCnotesAndroid
    name: OCnotes Android App
    trusted: false
    secret: ""
    redirect_uris:
      - eu.ocnotes://oauth2redirect
    post_logout_redirect_uris: []
    origins: []
    application_type: native
```

The OCnotes client is public: no static secret must be embedded in the APK. OCnotes requests the `openid profile email offline_access` scopes and generates an S256 PKCE proof for each sign-in.

### Where to put this list

Depending on your installation:

| Deployment | File |
| --- | --- |
| Linux `.deb` / `.rpm` package (systemd, `opencloud` user) | `/var/lib/opencloud/config/idp.yaml` |
| Binary / local installation | `$HOME/.opencloud/config/idp.yaml` |
| Docker / Compose | `/etc/opencloud/idp.yaml` (mounted volume) |

Three configuration pitfalls:

- **Environment variables always take precedence** over files, and `idp.yaml` takes precedence over `opencloud.yaml`. If `IDP_*` variables or an `idp: { clients: [...] }` block in `opencloud.yaml` already define clients, your `idp.yaml` may be overridden or merged unexpectedly.
- **`idp.yaml` may be regenerated** by deployment tooling (templates, re-initialization, upgrades), which would overwrite your list. If this happens in your setup, put the `clients` block in `opencloud.yaml` instead.
- The `flow`, `pkce`, and `scopes` keys are **not** part of the `clients` entries: the protocol and scopes are carried in the application request, so there is no need to add them to the YAML.

There is no need to replace `OpenCloudAndroid` in WebFinger: OCnotes uses it to discover the issuer and scopes, then uses its own client ID, `OCnotesAndroid`. The official OpenCloud app continues to use its own client and redirect URI.

## Quick check (built-in IdP)

The following request should return a redirect to the sign-in page, not an `invalid_client` or `invalid_redirect_uri` error:

```http
GET /signin/v1/identifier/_/authorize
    ?client_id=OCnotesAndroid
    &redirect_uri=eu.ocnotes%3A%2F%2Foauth2redirect
    &response_type=code
    &scope=openid%20profile%20email%20offline_access
    &code_challenge=<PKCE-proof>
    &code_challenge_method=S256
```

After changing the configuration, restart the IDP service or the OpenCloud container that hosts it.

## ownCloud Infinite Scale

> ⚠️ **Experimental compatibility.** Tested on **7.x** (IdP 7.2.0) and **8.2.0**, using Docker: file operations (App Token) pass the integration tests, and browser-based OIDC sign-in succeeded — a note was created and edited in the app, then read back from the web interface. Long-term token renewal and other OCIS versions have not been verified.

OCIS and OpenCloud share the same foundation: WebFinger, LibreGraph, WebDAV, and the built-in IdP are compatible. There are three differences to be aware of.

### Differences from OpenCloud

- **Write conflicts: 409 instead of 412.** For a stale `If-Match`, OCIS returns `409`. OCnotes treats this as a conflict on conditional writes; no configuration is required.
- **`If-None-Match: *` is ignored** by OCIS. Protection for notes created offline relies on the existence check performed by the application.
- **WebFinger does not provide scopes.** OCIS does not publish the OpenCloud-specific scopes property. OCnotes therefore falls back to `openid profile email offline_access`, which the OCIS IdP accepts.

### Registering the OCnotes client

There is **no environment variable** for specifying the IdP registration file. The `…/idp/tmp/identifier-registration.yaml` file is **regenerated at every startup** from the service configuration, so editing it manually is pointless: your changes will be overwritten.

The client list must be declared in **`idp.yaml`**, alongside `ocis.yaml` (`/etc/ocis/idp.yaml` in the container, if `OCIS_CONFIG_DIR=/etc/ocis`).

> ⚠️ As with OpenCloud, **defining `clients` replaces the entire default list** (`web`, desktop, Android, and iOS apps). You must therefore copy the full list before adding OCnotes.

1. **Start from the generated file**, which contains the default clients for *your* version, with your URLs already substituted:

   ```bash
   cp <data>/idp/tmp/identifier-registration.yaml <config>/idp.yaml
   ```

2. **Add the OCnotes entry at the end of the list**, using **the same indentation as the existing entries**:

   ```yaml
   - id: OCnotesAndroid
     name: OCnotes Android App
     trusted: false
     secret: ""
     redirect_uris:
       - eu.ocnotes://oauth2redirect
     origins: []
     application_type: native
   ```

   The keys in an OCIS entry are `id`, `name`, `trusted`, `secret`, `redirect_uris`, `origins`, and `application_type`. There is no `post_logout_redirect_uris`, unlike OpenCloud.

3. **Check that the YAML is valid** before restarting:

   ```bash
   python3 -c "import yaml; print([c['id'][:12] for c in yaml.safe_load(open('idp.yaml'))['clients']])"
   ```

4. **Restart** the service, then check that the client has been picked up:

   ```bash
   docker compose restart ocis
   docker exec ocis grep -n OCnotes /var/lib/ocis/idp/tmp/identifier-registration.yaml
   ```

An indentation error in the new entry makes the YAML invalid: the IdP then ignores the list, falls back to its defaults, and rejects OCnotes. The log shows `Unknown redirect uri: eu.ocnotes://oauth2redirect`.

### Quick check (OCIS)

The request described in [Quick check (built-in IdP)](https://github.com/ybediat/OCnotes/blob/main/docs/OIDC.md#quick-check-built-in-idp) should return a `302` redirect to the sign-in page (not a `500`). A code exchange without a secret should return `invalid_grant` — proof that the client is accepted as a **public client** — rather than `invalid client_secret`.

> OCIS's default Android and iOS clients have a **secret**: they require it to be sent when exchanging the code. OCnotes does not send one, hence the need for a dedicated client declared with `secret: ""`.

## External IdP (Keycloak, Authentik, Zitadel, Entra ID, etc.)

When OpenCloud delegates authentication to an external provider rather than its built-in IdP, OCnotes does not need anything special at the protocol level: it reads the `issuer` advertised by the **OpenCloud server's WebFinger**, then retrieves that issuer's `/.well-known/openid-configuration`. Three conditions must be met on the provider side, and one on the OpenCloud side.

### Provider side: a native public client

Register a client with **exactly** this ID — it is compiled into the APK, so the administrator cannot choose another one:

| Field | Value |
| --- | --- |
| Client ID | `OCnotesAndroid` |
| Type | public / native, **no secret** |
| Allowed flow | Authorization Code |
| PKCE | required, method `S256` |
| Redirect URI | `eu.ocnotes://oauth2redirect` |
| Allowed scopes | `openid`, `profile`, `email`, `offline_access` |

`offline_access` — or the equivalent setting that triggers the issuance of a refresh token — is essential. Without it, the session ends when the first access token expires, with no possibility of silent renewal.

The provider must issue an **ID token** containing a stable `sub` claim: OCnotes uses it as the local account identifier. If `sub` changes between sign-ins, a new account will appear each time.

Some IdPs reject custom URI schemes (`eu.ocnotes://…`) for a “web” client and require the “native” / “mobile application” type. Choose that type.

### OpenCloud side: accept this client's tokens

OCnotes sends the provider's access token as a `Bearer` token to the LibreGraph and WebDAV APIs. OpenCloud only accepts it if its own OIDC configuration points to the **same issuer** and the token's **audience** (`aud`) is recognized. Depending on the provider, you may need to add `OCnotesAndroid` to the list of audiences accepted by OpenCloud, or configure the provider to include the audience expected by OpenCloud in the tokens issued to this client. A persistent `401` on `me/drives` immediately after a successful browser sign-in is a symptom of an unrecognized audience.

### WebFinger

There is no need to add an entry for OCnotes: it reuses the `issuer` link that the OpenCloud server already publishes for its own clients. If WebFinger exposes a `properties` block containing `http://opencloud.eu/ns/oidc/scopes`, OCnotes uses that scope list; otherwise, it falls back to `openid profile email offline_access`.

### Quick check

1. `GET <server>/.well-known/webfinger?resource=<server>&rel=http://openid.net/specs/connect/1.0/issuer` → a link `href` pointing to the external issuer over HTTPS.
2. `GET <issuer>/.well-known/openid-configuration` → `authorization_endpoint`, `token_endpoint`, and `code_challenge_methods_supported` containing `S256`.
3. An `authorize` request to that `authorization_endpoint`, with `client_id=OCnotesAndroid` and `redirect_uri=eu.ocnotes%3A%2F%2Foauth2redirect`, should lead to the provider's sign-in page — not to `invalid_client` or `invalid_redirect_uri`.

### Limitations

The redirect URI uses a custom scheme: another installed application could register the same scheme. PKCE prevents a third party from exchanging the code, but not from intercepting it. There is no dynamic registration — the `OCnotesAndroid` client ID is hard-coded in the binary.

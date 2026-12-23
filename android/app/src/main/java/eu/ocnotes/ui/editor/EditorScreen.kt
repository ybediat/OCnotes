package eu.ocnotes.ui.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.font.FontWeight
import eu.ocnotes.data.BlockKind
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TextDecrease
import androidx.compose.material.icons.filled.TextIncrease
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedAssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.toArgb
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import eu.ocnotes.R
import eu.ocnotes.appContainer
import eu.ocnotes.data.PaliersLecture
import eu.ocnotes.ui.common.ChargementPleinEcran
import eu.ocnotes.ui.common.EtatVide
import eu.ocnotes.ui.common.resoudre
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first

/**
 * Éditeur plein écran.
 *
 * La saisie est un unique `EditText` Android portant toute la note préparée
 * (voir [EditeurNatif]). Son `Editable` est la source de vérité pendant la
 * frappe ; le ViewModel n'en reçoit que des instantanés, aux frontières qui en
 * ont besoin.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    chemin: String,
    onRetour: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: EditorViewModel = viewModel(
        key = chemin,
        factory = EditorViewModel.factory(LocalContext.current.appContainer, chemin),
    ),
) {
    val etat by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    // `chargements` en clé : une note rechargée dans un autre encodage a besoin
    // d'un champ neuf. Quand le rechargement tient dans une seule image, rien
    // d'autre ne le recréerait : l'ancien texte resterait dedans, sous une
    // attente que plus aucun premier dessin ne viendrait lever.
    val sessionNative = remember(chemin, etat.chargements) { SessionEditeurNatif() }
    // `chargements` en clé : une note rechargée dans un autre encodage ne doit
    // pas retrouver la photo du champ d'avant, décodée autrement.
    var dernierInstantaneNatif by remember(chemin, viewModel, etat.chargements) {
        mutableStateOf(viewModel.instantaneNatifConserve())
    }
    val vueLocale = LocalView.current
    val garderEcranAllume = if (etat.apercu) {
        etat.garderEcranAllumeLecture
    } else {
        etat.garderEcranAllumeEdition
    }

    DisposableEffect(garderEcranAllume) {
        if (garderEcranAllume) {
            vueLocale.keepScreenOn = true
        }
        onDispose {
            if (garderEcranAllume) {
                vueLocale.keepScreenOn = false
            }
        }
    }

    // Fil d'Ariane du diagnostic : une mort de processus sur une note trop
    // lourde ne laisse aucune trace Kotlin, et ces deux mesures sont les
    // seules qui la relient à quelque chose. Réévaluées par paliers, pour ne
    // pas ajouter un appel système à chaque frappe.
    val rapporteur = LocalContext.current.appContainer.crashReporter
    LaunchedEffect(rapporteur, chemin, etat.document.length / PALIER_FIL_ARIANE) {
        rapporteur.noterEcran(
            ecran = ECRAN_EDITEUR,
            lignes = etat.document.count { it == '\n' } + 1,
            caracteres = etat.document.length,
        )
    }

    // Mémorisée pour que `EditeurNatif` reste « skippable » : recréée à chaque
    // frappe, cette lambda forcerait la recomposition de l'`AndroidView` natif
    // et le réglage des styles qu'elle porte, alors que le champ se suffit.
    val onDetachementNatif: (InstantaneEditeurNatif) -> Unit = remember(chemin, viewModel, etat.chargements) {
        val chargement = etat.chargements
        val deposer = { instantane: InstantaneEditeurNatif ->
            // Le champ d'avant un rechargement part après lui, avec un texte
            // décodé autrement : le garder le remettrait à l'écran, et la
            // frappe suivante l'écrirait dans la note.
            if (chargement == viewModel.uiState.value.chargements) {
                dernierInstantaneNatif = instantane
                viewModel.enregistrerInstantaneNatif(instantane, survivreEcran = true)
            }
        }
        deposer
    }

    // Overlay d'attente tant que le champ natif n'a pas dessiné une fois. Sans
    // lui, le spinner de chargement disparaît puis l'UI gèle ~700 ms sur le
    // layout de la note : ça se lit comme un plantage. Aucune clé sur
    // `apercu` : le champ survit à l'aperçu, il ne redessine pas « une
    // première fois » au retour, et l'overlay ne se lèverait plus.
    var natifPret by remember(chemin, etat.chargements) { mutableStateOf(false) }
    val onPretNatif = remember(chemin, etat.chargements) { { natifPret = true } }

    // Rédigé hors du `LaunchedEffect` : une coroutine n'est pas un contexte
    // de composition, elle ne peut pas lire de ressource.
    val messageErreur = etat.erreur?.resoudre()

    LaunchedEffect(messageErreur) {
        messageErreur?.let {
            snackbar.showSnackbar(it)
            viewModel.erreurConsommee()
        }
    }

    // Une frappe native ne publie que sa révision. Après 700 ms de calme, et
    // seulement alors, l'Editable devient une String immuable à enregistrer.
    // La révision est suivie dans la coroutine, jamais lue par la composition :
    // une frappe ne recompose rien, `collectLatest` relance seulement le délai.
    //
    // Le délai court aussi en aperçu : le champ y survit, masqué, et une case
    // cochée l'y modifie. Plusieurs cases cochées d'affilée partent dans une
    // seule écriture ; sans lui, une liste cochée puis l'application tuée
    // serait une liste perdue.
    LaunchedEffect(viewModel, sessionNative) {
        viewModel.revisionNative.collectLatest {
            if (!viewModel.uiState.value.modifie) return@collectLatest
            delay(DELAI_ENREGISTREMENT_MS)
            sessionNative.instantane()?.let { instantane ->
                viewModel.enregistrerInstantaneNatif(instantane, survivreEcran = false)
            }
        }
    }

    // Le retour arrière enregistre avant de quitter. `WriteNote` écrit dans le
    // cache local : l'opération est immédiate et ne peut pas échouer faute de
    // réseau. Elle peut en revanche refuser un caractère que l'encodage du
    // fichier ne sait pas écrire : le ViewModel vérifie alors avant de sortir.
    val quitter = {
        viewModel.quitter(sessionNative.instantane() ?: dernierInstantaneNatif, onRetour)
    }
    BackHandler(onBack = quitter)

    // L'état de la liste de l'aperçu, levé ici pour que le plan sache ce
    // qu'elle montre et puisse la faire défiler. Une liste neuve à chaque
    // entrée en aperçu, comme quand l'aperçu la créait lui-même.
    val etatListeApercu = rememberSaveable(etat.apercu, etat.chargements, saver = LazyListState.Saver) {
        LazyListState()
    }
    val plan by viewModel.plan.collectAsStateWithLifecycle()
    val portee = rememberCoroutineScope()

    // --- Recherche dans la note --------------------------------------------
    val recherche by viewModel.recherche.collectAsStateWithLifecycle()
    val surlignageApercu by viewModel.surlignageApercu.collectAsStateWithLifecycle()
    val rechercheOuverte = recherche != null

    // Cherche là où l'on est : les blocs affichés en aperçu, une photo du
    // champ en saisie. Le repère visible ne sert qu'en arrivant de l'autre
    // mode ; sinon la recherche repart de l'occurrence courante. `defiler`
    // faux : en saisie, l'occurrence est marquée sans faire défiler le champ.
    val relancerRecherche = rememberUpdatedState { defiler: Boolean ->
        if (viewModel.uiState.value.apercu) {
            viewModel.chercherApercu(etatListeApercu.firstVisibleItemIndex)
        } else {
            sessionNative.positionVisible()?.let { depuis ->
                viewModel.chercherSaisie(sessionNative.instantane(), depuis, defiler)
            }
        }
    }

    // Recalcul au terme changé (150 ms de calme), à la bascule de mode et à
    // l'arrivée de nouveaux blocs d'aperçu. `natifPret` : en saisie, le champ
    // n'a rien à photographier avant son premier dessin. Les blocs ne comptent
    // qu'en aperçu : en saisie, ils changent après une frappe, que l'effet
    // suivant traite déjà sans faire défiler.
    val termeRecherche = recherche?.terme
    val blocsCherches = etat.blocs.takeIf { etat.apercu }
    LaunchedEffect(termeRecherche, etat.apercu, blocsCherches, natifPret) {
        if (termeRecherche == null) return@LaunchedEffect
        delay(DELAI_RECHERCHE_TERME_MS)
        relancerRecherche.value(true)
    }

    // En saisie, une frappe pendant la recherche décale les occurrences : la
    // photo est reprise après le même calme que l'enregistrement, jamais à
    // chaque touche. Le champ ne défile pas : on tape peut-être loin de
    // l'occurrence courante, ou on vient de la corriger.
    LaunchedEffect(rechercheOuverte, etat.apercu, viewModel) {
        if (!rechercheOuverte || etat.apercu) return@LaunchedEffect
        viewModel.revisionNative.drop(1).collectLatest {
            delay(DELAI_ENREGISTREMENT_MS)
            relancerRecherche.value(false)
        }
    }

    // En saisie : une seule occurrence marquée, amenée à l'écran. Une
    // révision périmée ne déplace rien ; on recherche.
    val deplacement = recherche?.deplacement
    val couleurs = couleursRecherche()
    val couleurOccurrence = couleurs.occurrence.toArgb()
    val couleurCourante = couleurs.courante.toArgb()
    LaunchedEffect(deplacement, etat.apercu, natifPret, couleurCourante) {
        val ouverte = viewModel.recherche.value
        val plage = ouverte?.plage?.takeIf { !ouverte.enApercu }
        if (etat.apercu) return@LaunchedEffect
        if (plage == null) {
            sessionNative.effacerOccurrence()
            return@LaunchedEffect
        }
        if (!natifPret) return@LaunchedEffect
        if (!sessionNative.montrerOccurrence(
                ouverte.revision,
                plage,
                couleurOccurrence,
                couleurCourante,
                defiler = ouverte.defiler,
            )
        ) {
            relancerRecherche.value(ouverte.defiler)
        }
    }

    // En aperçu : la ligne de l'occurrence courante est amenée au quart haut
    // de la liste, sauf si elle est déjà à l'écran au-dessus du clavier — on ne
    // fait pas sauter ce qu'on lit. Un élément peut dépasser l'écran : la
    // hauteur de la ligne dans l'élément vient de la mise en page de son
    // texte, qui n'existe qu'une fois l'élément composé — d'où deux temps.
    val positionOccurrence = remember(etatListeApercu) { PositionOccurrence() }
    LaunchedEffect(deplacement, etat.apercu) {
        val occurrence = viewModel.recherche.value?.takeIf { it.enApercu }?.occurrenceApercu
        if (!etat.apercu || occurrence == null) return@LaunchedEffect
        val element = occurrence.element
        val debut = occurrence.plage.first
        val info = etatListeApercu.layoutInfo
        // L'aperçu s'arrête au-dessus du clavier (`imePadding`) : la fin de
        // la liste, et donc la dernière occurrence, n'est jamais dessous.
        val basVisible = info.viewportEndOffset
        val visible = info.visibleItemsInfo.firstOrNull { it.index == element }
        val ligne = positionOccurrence.hautDeLigne(element, debut)
        if (visible != null) {
            // Sans mise en page (cellule de tableau), l'élément entier compte.
            val haut = visible.offset + (ligne ?: 0)
            val bas = if (ligne != null) haut + HAUTEUR_LIGNE_MIN_PX else visible.offset + visible.size
            if (haut >= info.viewportStartOffset && bas <= basVisible) return@LaunchedEffect
        }
        etatListeApercu.scrollToItem(element)
        // Attendre le dessin de l'élément, pour lire la mise en page de son texte.
        withFrameNanos { }
        val dansElement = positionOccurrence.hautDeLigne(element, debut) ?: return@LaunchedEffect
        val hauteur = (basVisible - info.viewportStartOffset).coerceAtLeast(0)
        val decalage = dansElement - hauteur / 4
        if (decalage > 0) etatListeApercu.scrollToItem(element, decalage)
    }

    // Fermer rend le titre et retire la mise en évidence ; en saisie, le
    // curseur reste sur la dernière occurrence visitée, champ actif.
    val fermerRecherche = {
        val fermee = viewModel.fermerRecherche()
        sessionNative.effacerOccurrence()
        val plage = fermee?.plage?.takeIf { !fermee.enApercu }
        if (!viewModel.uiState.value.apercu && plage != null &&
            sessionNative.poserCurseur(fermee.revision, plage.first)
        ) {
            sessionNative.demanderFocusEtClavier()
        }
    }
    // Déclaré après celui de la sortie : le dernier inscrit passe en premier.
    // Retour arrière ferme d'abord la recherche, quitte la note ensuite.
    BackHandler(enabled = rechercheOuverte, onBack = fermerRecherche)

    // Le plan se demande là où l'on est : en aperçu, les blocs affichés
    // suffisent ; en saisie, le texte du champ est rendu à la demande.
    val ouvrirPlan: () -> Unit = {
        if (viewModel.uiState.value.apercu) {
            viewModel.ouvrirPlanApercu(etatListeApercu.firstVisibleItemIndex)
        } else {
            sessionNative.repereVisible()?.let { repere ->
                viewModel.ouvrirPlanSaisie(sessionNative.instantane(), repere)
            }
        }
    }
    plan?.let { ouvert ->
        FeuillePlan(
            plan = ouvert,
            onFermer = viewModel::fermerPlan,
            onChoisir = { entree ->
                viewModel.fermerPlan()
                if (ouvert.enApercu) {
                    // Une case cochée ne change que l'état d'une tâche : les
                    // indices restent bons. Un bloc qui n'est plus un titre
                    // dit que l'aperçu a été rendu de nouveau : plan à refaire.
                    val blocs = viewModel.uiState.value.blocs
                    if (blocs.getOrNull(entree.indiceBloc)?.kind == BlockKind.TITRE) {
                        portee.launch { etatListeApercu.scrollToItem(indiceElement(blocs, entree.indiceBloc)) }
                    } else {
                        ouvrirPlan()
                    }
                } else {
                    val source = entree.source
                    if (source != null && !sessionNative.sauterVers(ouvert.revision, source)) {
                        // Le champ a bougé depuis le rendu : la position ne
                        // désigne plus le titre. On refait le plan.
                        ouvrirPlan()
                    }
                }
            },
        )
    }

    // Taille du texte de l'aperçu, commune à toutes les notes : lue
    // directement dans les préférences, comme la police dans `MainActivity`.
    val preferences = LocalContext.current.appContainer.preferencesAffichage
    val tailleLecture by preferences.tailleLecture.collectAsStateWithLifecycle()

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            // La recherche remplace la barre de titre tant qu'elle est ouverte.
            recherche?.let { ouverte ->
                BarreRecherche(
                    recherche = ouverte,
                    onTerme = viewModel::changerTermeRecherche,
                    onPrecedente = { viewModel.occurrenceVoisine(-1) },
                    onSuivante = { viewModel.occurrenceVoisine(1) },
                    onFermer = fermerRecherche,
                )
                return@Scaffold
            }
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = etat.titre.ifBlank { chemin.substringAfterLast('/') },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        // Un état, pas une alerte : « brouillon local » dit ce
                        // qui se passe sans laisser croire à une perte.
                        // L'encodage d'un fichier qui n'est pas en UTF-8 le
                        // rejoint sur la même ligne : il explique d'avance
                        // qu'un emoji y soit refusé.
                        val sousTitre = listOfNotNull(
                            stringResource(R.string.editeur_brouillon).takeIf { etat.brouillon },
                            etat.encodage?.let { stringResource(R.string.editeur_encodage, it) },
                        )
                        if (sousTitre.isNotEmpty()) {
                            Text(
                                text = sousTitre.joinToString(stringResource(R.string.separateur_sous_titre)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = quitter) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_retour),
                        )
                    }
                },
                actions = {
                    // La loupe ne règle que l'aperçu : elle n'apparaît qu'en
                    // lecture, notes en lecture seule comprises, et se place
                    // à gauche du crayon.
                    if (etat.apercu) {
                        MenuTailleLecture(
                            pourcent = tailleLecture,
                            onChoisir = preferences::definirTailleLecture,
                        )
                    }

                    // Rien à basculer sur une note en lecture seule : un
                    // bouton qui ne fait rien vaut moins que pas de bouton.
                    // Le menu d'encodage, lui, reste utile même en lecture
                    // seule : c'est justement là qu'un choix forcé peut
                    // laisser une note coincée, sans aucun champ pour en
                    // sortir autrement.
                    if (etat.modifiable) {
                        // Emplacement provisoire : ce geste rejoindra le menu
                        // latéral, où il sera nommé plutôt que dessiné.
                        IconButton(
                            onClick = { viewModel.basculerApercu(sessionNative.instantane()) },
                        ) {
                            if (etat.apercu) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = stringResource(R.string.apercu_quitter),
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Visibility,
                                    contentDescription = stringResource(R.string.apercu_activer),
                                )
                            }
                        }
                    }

                    // Le plan : sur ce qui a des titres à montrer, donc pas sur
                    // un .txt, où un `#` n'est qu'un dièse. Le retour à la
                    // détection, seulement quand l'encodage a été choisi contre
                    // son avis : c'est l'annulation de « Ouvrir quand même ».
                    val planPossible = etat.charge && !etat.chargement && !etat.texteBrut
                    // La recherche, elle, vaut aussi pour un .txt et pour une
                    // note en lecture seule : il suffit qu'il y ait un texte.
                    val recherchePossible = etat.charge && !etat.chargement
                    if (recherchePossible || etat.encodageForce) {
                        MenuEditeur(
                            onRechercher = viewModel::ouvrirRecherche.takeIf { recherchePossible },
                            onPlan = ouvrirPlan.takeIf { planPossible },
                            onRevenirALaDetection = {
                                viewModel.revenirALaDetection(
                                    sessionNative.instantane() ?: dernierInstantaneNatif,
                                )
                            }.takeIf { etat.encodageForce },
                        )
                    }
                },
            )
        },
    ) { paddings ->
        if (etat.chargement) {
            ChargementPleinEcran(Modifier.padding(paddings))
            return@Scaffold
        }

        // Le chargement a échoué : surtout pas de champ de saisie. Vide, il
        // laisserait croire à une note vide, et ce qu'on y taperait partirait
        // par-dessus un contenu qu'on n'a pas réussi à lire. L'erreur elle-même
        // est déjà passée par le snackbar.
        if (!etat.charge) {
            EtatVide(
                titre = stringResource(R.string.editeur_illisible_titre),
                // En mode local, il n'y a pas de serveur à attendre : la
                // formulation ne doit pas promettre une reconnexion qui
                // n'aura jamais lieu.
                detail = stringResource(
                    if (etat.modeLocal) {
                        R.string.editeur_illisible_detail_local
                    } else {
                        R.string.editeur_illisible_detail
                    },
                ),
                modifier = Modifier.padding(paddings),
            )
            return@Scaffold
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddings),
        ) {
            // Une note non modifiable n'a jamais de champ : c'est tout
            // l'objet de `modifiable`, un mot démesuré tuerait le processus.
            if (etat.modifiable) {
                ZoneSaisie(
                    etat = etat,
                    sessionNative = sessionNative,
                    restauration = dernierInstantaneNatif,
                    natifPret = natifPret,
                    onPretNatif = onPretNatif,
                    onDetachementNatif = onDetachementNatif,
                    viewModel = viewModel,
                    paddings = paddings,
                )
            }

            // L'aperçu se pose **par-dessus** la saisie au lieu de la
            // remplacer : le champ reste composé, masqué. Le reconstruire au
            // retour coûtait 1,4 s sur 285 ko et vidait la pile d'annulation.
            // Côte à côte, deux volets ne laisseraient de place à aucun des
            // deux sur un téléphone.
            if (etat.apercu) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface)
                        // Le clavier n'y paraît que pour la recherche : la
                        // liste raccourcit au-dessus de lui, sans quoi une
                        // occurrence en fin de note restait dessous.
                        .consumeWindowInsets(paddings)
                        .imePadding(),
                ) {
                    if (!etat.modifiable) {
                        BandeauLectureSeule(
                            raison = etat.raisonLectureSeule,
                            encodageForcable = etat.encodageForcable,
                            onOuvrirQuandMeme = viewModel::ouvrirQuandMeme,
                        )
                    }
                    VueMarkdown(
                        blocs = etat.blocs,
                        modifier = Modifier.weight(1f),
                        echelle = tailleLecture / 100f,
                        etatListe = etatListeApercu,
                        surlignage = surlignageApercu,
                        positionOccurrence = positionOccurrence,
                        // Pas de case cliquable sans champ où écrire : une note
                        // en lecture seule garde des cases décoratives.
                        onBasculerTache = if (etat.modifiable) {
                            { bloc ->
                                val position = bloc.source
                                val revision = position?.let {
                                    sessionNative.cocherCase(viewModel.uiState.value.revisionApercu, it)
                                }
                                if (position != null && revision != null) {
                                    viewModel.caseBasculee(position, revision)
                                } else {
                                    // Le rendu ne correspond plus au champ :
                                    // rien n'est écrit, on le refait, puis on
                                    // rejoue le toucher sur la même tâche si
                                    // on la retrouve sûrement — sinon il
                                    // fallait toucher une seconde fois.
                                    val avant = viewModel.uiState.value.blocs
                                    viewModel.rafraichirApercu(sessionNative.instantane()) { apres, revisionRendu ->
                                        val cible = retrouverTache(avant, bloc, apres)?.source
                                        val nouvelle = cible?.let { sessionNative.cocherCase(revisionRendu, it) }
                                        if (cible != null && nouvelle != null) viewModel.caseBasculee(cible, nouvelle)
                                    }
                                }
                            }
                        } else {
                            null
                        },
                    )
                }
            }
        }
    }
}

/**
 * La loupe et son petit menu : A−, le pourcentage (qui ramène à 100 %), A+.
 *
 * Le menu reste ouvert d'un palier à l'autre, pour qu'on voie le texte changer
 * derrière lui et qu'on puisse enchaîner les appuis.
 */
@Composable
private fun MenuTailleLecture(
    pourcent: Int,
    onChoisir: (Int) -> Unit,
) {
    var ouvert by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { ouvert = true }) {
            Icon(
                imageVector = Icons.Default.ZoomIn,
                contentDescription = stringResource(R.string.apercu_taille_texte),
            )
        }
        DropdownMenu(expanded = ouvert, onDismissRequest = { ouvert = false }) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { onChoisir(PaliersLecture.precedent(pourcent)) },
                    enabled = pourcent > PaliersLecture.valeurs.first(),
                ) {
                    Icon(
                        imageVector = Icons.Default.TextDecrease,
                        contentDescription = stringResource(R.string.apercu_taille_reduire),
                    )
                }
                // Le pourcentage sert aussi de bouton de retour à 100 % : le
                // lecteur d'écran annonce les deux, la taille et l'action.
                val normale = stringResource(R.string.apercu_taille_normale)
                TextButton(
                    onClick = { onChoisir(PaliersLecture.NORMAL) },
                    modifier = Modifier.semantics {
                        onClick(label = normale) {
                            onChoisir(PaliersLecture.NORMAL)
                            true
                        }
                    },
                ) {
                    Text(stringResource(R.string.apercu_taille_pourcent, pourcent))
                }
                IconButton(
                    onClick = { onChoisir(PaliersLecture.suivant(pourcent)) },
                    enabled = pourcent < PaliersLecture.valeurs.last(),
                ) {
                    Icon(
                        imageVector = Icons.Default.TextIncrease,
                        contentDescription = stringResource(R.string.apercu_taille_agrandir),
                    )
                }
            }
        }
    }
}

/**
 * Le champ natif, son overlay d'attente et la barre de mise en forme.
 *
 * Composé tant que la note est modifiable, **aperçu compris** : [EditeurNatif]
 * y est seulement masqué.
 */
@Composable
private fun ZoneSaisie(
    etat: EditorUiState,
    sessionNative: SessionEditeurNatif,
    restauration: InstantaneEditeurNatif?,
    natifPret: Boolean,
    onPretNatif: () -> Unit,
    onDetachementNatif: (InstantaneEditeurNatif) -> Unit,
    viewModel: EditorViewModel,
    paddings: PaddingValues,
) {
    // Mises en forme présentes sous le curseur, surlignées dans la barre.
    // `mutableStateOf` compare les ensembles : tant que le curseur reste dans
    // le même contexte, la frappe ne déclenche aucune recomposition.
    val actives = remember { mutableStateOf(emptySet<String>()) }
    val selection = remember(sessionNative) { MutableStateFlow(restauration?.selection ?: SelectionEditeurNatif(0, 0)) }

    // Lien sous le curseur, en édition visuelle : son adresse y est cachée, et
    // un toucher pose le curseur au lieu de l'ouvrir.
    val editionVisuelle = etat.policeVisuelle != null
    val lien = remember(sessionNative) { mutableStateOf("") }
    var lienAConfirmer by remember(sessionNative) { mutableStateOf<String?>(null) }
    lienAConfirmer?.let { ConfirmationLien(it, onFermer = { lienAConfirmer = null }) }

    // Le texte se voit dès son premier dessin ; `natifPret` attend la note
    // entière, qu'une grosse note finit de charger ensuite.
    val natifVisible = remember(sessionNative) { mutableStateOf(false) }

    // Un `.txt` n'est pas interprété : ni balises, ni boutons.
    if (!etat.texteBrut) {
        // L'analyse de la note suit la frappe, hors du thread principal. La
        // première part avant même que le champ ne se dessine, pour que la
        // couleur arrive avec le texte.
        // Un seul effet pour les deux temps : `natifPret` en clé annulerait
        // l'analyse d'ouverture au premier dessin, pour la refaire aussitôt.
        val pret = rememberUpdatedState(natifPret)
        LaunchedEffect(viewModel, sessionNative) {
            val premiere = viewModel.analyser(restauration?.texte ?: etat.document, restauration?.revision ?: 0)
            // Le début d'une grosse note s'habille sans attendre la suite.
            snapshotFlow { natifVisible.value }.first { it }
            val coloree = premiere?.takeIf { sessionNative.colorer(it.revision, it.balises, it.visuelle) }
            snapshotFlow { pret.value }.first { it }
            viewModel.revisionNative.collectLatest { revision ->
                if (viewModel.analyse.value?.revision != revision) {
                    delay(if (etat.document.length < GROSSE_NOTE) DELAI_ANALYSE_MS else DELAI_ANALYSE_GROSSE_NOTE_MS)
                }
                val instantane = sessionNative.instantane() ?: return@collectLatest
                viewModel.analyser(instantane.texte, instantane.revision)?.takeIf { it !== coloree }?.let {
                    sessionNative.colorer(it.revision, it.balises, it.visuelle)
                }
            }
        }
        // Les boutons se recalculent quand le curseur bouge ou qu'une analyse
        // arrive ; entre une frappe et son analyse, ils restent tels quels.
        LaunchedEffect(viewModel, sessionNative, editionVisuelle) {
            combine(selection, viewModel.analyse) { ou, analyse -> ou to analyse }
                .collectLatest { (ou, analyse) ->
                    if (analyse != null && analyse.revision == sessionNative.revisionCourante()) {
                        val calculees = analyse.note.actives(ou.debut, ou.fin)
                        val touche = if (editionVisuelle && ou.debut == ou.fin) analyse.note.lienA(ou.debut) else ""
                        if (analyse === viewModel.analyse.value) {
                            actives.value = calculees
                            lien.value = touche
                        }
                    }
                }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .consumeWindowInsets(paddings)
            .imePadding(),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            EditeurNatif(
                texteInitial = restauration?.texte ?: etat.document,
                session = sessionNative,
                selectionInitiale = restauration?.selection
                    ?: SelectionEditeurNatif(0, 0),
                revisionInitiale = restauration?.revision ?: 0,
                defilementInitialX = restauration?.defilementX ?: 0,
                defilementInitialY = restauration?.defilementY ?: 0,
                masque = etat.apercu,
                saisieAutomatique = etat.saisieAutomatique,
                // Un `.txt` n'est pas interprété : y colorer un `#` ou un `*`
                // ferait croire à une mise en forme qui n'existera pas.
                colorationCode = !etat.texteBrut,
                policeVisuelle = etat.policeVisuelle.takeUnless { etat.texteBrut },
                // Même raison : dans un `.txt`, un `- ` n'ouvre aucune liste.
                suiteListes = !etat.texteBrut,
                indication = stringResource(R.string.editeur_saisie_vide),
                descriptionDefilementRapide = stringResource(
                    R.string.editeur_defilement_rapide,
                ),
                onMutation = viewModel::signalerMutationNative,
                onAvantDetachement = onDetachementNatif,
                onVisible = { natifVisible.value = true },
                onPret = onPretNatif,
                onSelection = { debut, fin -> selection.value = SelectionEditeurNatif(debut, fin) },
                modifier = Modifier.fillMaxSize(),
            )

            if (lien.value.isNotEmpty() && !etat.apercu) {
                ElevatedAssistChip(
                    onClick = { lienAConfirmer = lien.value },
                    label = { Text(stringResource(R.string.editeur_ouvrir_lien)) },
                    // Écarté du bord, où se trouve la bande de défilement.
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 32.dp, bottom = 8.dp),
                )
            }

            // Le champ natif fige le thread principal le temps de sa mise
            // en page ; l'overlay reste opaque par-dessus jusqu'au premier
            // dessin, pour ne pas laisser voir un champ vide ni un gel nu.
            if (!natifVisible.value) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Text(
                            text = stringResource(R.string.editeur_ouverture_longue),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 16.dp),
                        )
                    }
                }
            }
        }

        // Rien à mettre en forme dans un .txt : les marqueurs y
        // resteraient des marqueurs, y compris à l'aperçu. Rien non plus
        // pendant l'aperçu, qui recouvre la barre.
        if (!etat.texteBrut && !etat.apercu) {
            FormatToolbar(
                actions = etat.actions,
                actives = { actives.value },
                onAction = { action ->
                    sessionNative.instantane()?.let { instantane ->
                        viewModel.appliquer(action, instantane) { resultat ->
                            sessionNative.appliquerRemplacement(
                                revisionAttendue = resultat.revisionSource,
                                remplacement = resultat.remplacement,
                                selection = resultat.selection,
                            )
                        }
                    }
                },
            )
        }
    }
}

/**
 * Explique pourquoi la note ne s'ouvre pas en saisie.
 *
 * Sans ce bandeau, l'absence de champ de texte passerait pour une panne. Le
 * message dit la cause — document Office, format que l'application n'écrit
 * pas, encodage, suite de caractères démesurée — plutôt que la mécanique,
 * dont l'utilisateur n'a rien à faire.
 */
@Composable
private fun BandeauLectureSeule(
    raison: RaisonLectureSeule,
    encodageForcable: String?,
    onOuvrirQuandMeme: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(end = 12.dp),
            )
            Column {
                Text(
                    text = stringResource(
                        when (raison) {
                            RaisonLectureSeule.MOT_TROP_LONG -> R.string.apercu_lecture_seule
                            RaisonLectureSeule.DOCUMENT -> R.string.apercu_document_lecture_seule
                            RaisonLectureSeule.FORMAT_TEXTE -> R.string.apercu_texte_lecture_seule
                            RaisonLectureSeule.AUTORISATION -> R.string.apercu_autorisation_lecture_seule
                            RaisonLectureSeule.ENCODAGE -> R.string.apercu_encodage_lecture_seule
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                // La détection doute parfois à tort ; l'utilisateur, lui, sait
                // ce que contient son fichier. Aucun bouton quand aucun
                // encodage ne rend le fichier à l'identique.
                if (raison == RaisonLectureSeule.ENCODAGE && encodageForcable != null) {
                    TextButton(onClick = onOuvrirQuandMeme) {
                        Text(stringResource(R.string.apercu_ouvrir_quand_meme, encodageForcable))
                    }
                }
            }
        }
    }
}

/**
 * Le menu ⋮ de l'éditeur. Une entrée nulle n'est pas proposée ; l'écran ne
 * compose pas le menu quand aucune ne l'est.
 */
@Composable
private fun MenuEditeur(
    onRechercher: (() -> Unit)?,
    onPlan: (() -> Unit)?,
    onRevenirALaDetection: (() -> Unit)?,
) {
    var ouvert by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { ouvert = true }) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = stringResource(R.string.editeur_plus_actions),
            )
        }
        DropdownMenu(expanded = ouvert, onDismissRequest = { ouvert = false }) {
            onRechercher?.let { action ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.recherche_action)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    onClick = {
                        ouvert = false
                        action()
                    },
                )
            }
            onPlan?.let { action ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.editeur_plan)) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.List, contentDescription = null) },
                    onClick = {
                        ouvert = false
                        action()
                    },
                )
            }
            onRevenirALaDetection?.let { action ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.editeur_detection_automatique)) },
                    onClick = {
                        ouvert = false
                        action()
                    },
                )
            }
        }
    }
}

/**
 * La feuille du plan : les titres dans l'ordre, indentés selon leur niveau,
 * une ligne chacun. Elle s'ouvre défilée sur la section où l'on se trouve, mise
 * en évidence ; une note sans titre le dit plutôt que de montrer une feuille
 * vide.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FeuillePlan(
    plan: PlanOuvert,
    onFermer: () -> Unit,
    onChoisir: (EntreePlan) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onFermer) {
        Text(
            text = stringResource(R.string.editeur_plan_titre),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
        )
        if (plan.entrees.isEmpty()) {
            Text(
                text = stringResource(R.string.editeur_plan_vide),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 32.dp),
            )
            return@ModalBottomSheet
        }
        // Deux lignes de contexte au-dessus de la section courante : on voit
        // d'où l'on vient, pas seulement où l'on est.
        val etatListe = rememberLazyListState(
            initialFirstVisibleItemIndex = (plan.courante - LIGNES_AVANT_COURANTE).coerceAtLeast(0),
        )
        // L'application est bord à bord : sans la hauteur de la barre de
        // navigation, les derniers titres passaient sous ses boutons.
        val barreNavigation = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LazyColumn(
            state = etatListe,
            contentPadding = PaddingValues(bottom = 24.dp + barreNavigation),
        ) {
            itemsIndexed(plan.entrees) { index, entree ->
                val courante = index == plan.courante
                Text(
                    text = entree.texte,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (entree.niveau == 0 || courante) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (courante) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (courante) {
                                Modifier.background(MaterialTheme.colorScheme.secondaryContainer)
                            } else {
                                Modifier
                            },
                        )
                        .clickable { onChoisir(entree) }
                        .padding(
                            start = 24.dp + RETRAIT_NIVEAU_PLAN * entree.niveau,
                            end = 24.dp,
                            top = 12.dp,
                            bottom = 12.dp,
                        ),
                )
            }
        }
    }
}

/** Retrait d'un niveau de titre dans la feuille du plan. */
private val RETRAIT_NIVEAU_PLAN = 16.dp

/** Entrées montrées au-dessus de la section courante à l'ouverture du plan. */
private const val LIGNES_AVANT_COURANTE = 2

/**
 * Calme exigé avant l'enregistrement différé, en millisecondes.
 *
 * Le cache absorbe déjà les écritures répétées — la file n'en garde qu'une par
 * chemin — mais photographier l'`Editable` et traverser la frontière gomobile
 * à chaque frappe resterait du gaspillage. La synchronisation, elle, a son
 * propre anti-rebond dans `SyncScheduler`.
 */
private const val DELAI_ENREGISTREMENT_MS = 700L

/** Pause dans la frappe avant de relire les balises : à peine plus qu'une image. */
private const val DELAI_ANALYSE_MS = 30L

/**
 * Au-delà de [GROSSE_NOTE] caractères, l'analyse coûte des dizaines de
 * millisecondes : elle attend une vraie pause au lieu de courir après chaque
 * touche.
 */
private const val DELAI_ANALYSE_GROSSE_NOTE_MS = 200L
private const val GROSSE_NOTE = 50_000

/**
 * Hauteur d'une ligne de texte de l'aperçu, en pixels, pour juger qu'une ligne
 * est à l'écran : une borne basse suffit, la ligne est ensuite placée au quart.
 */
private const val HAUTEUR_LIGNE_MIN_PX = 48

/** Calme exigé après une lettre tapée dans la recherche avant de chercher, en millisecondes. */
private const val DELAI_RECHERCHE_TERME_MS = 150L

/** Nom d'écran du fil d'Ariane de diagnostic. */
private const val ECRAN_EDITEUR = "editeur" // i18n-ok

/**
 * Palier de réévaluation du fil d'Ariane, en caractères.
 *
 * Le mettre à jour à chaque frappe ajouterait un appel système par caractère,
 * sur l'écran qui est déjà le plus coûteux de l'application.
 */
private const val PALIER_FIL_ARIANE = 4096

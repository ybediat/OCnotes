package eu.ocnotes.ui.editor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.Layout
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inspector.WindowInspector
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Stable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.DrawableCompat
import eu.ocnotes.data.PoliceInterface
import eu.ocnotes.ui.theme.typefaceDePolice
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Opacité du code coloré : en retrait du texte, mais lisible. */
private const val COLORATION_ALPHA = 0.85f

/** Classe des poignées de sélection d'`Editor` : seul moyen de les reconnaître. */
private const val CLASSE_POIGNEE = "\$SelectionHandleView"

/** Après un changement de sélection, le temps qu'`Editor` montre ses poignées. */
private const val DELAI_RECHERCHE_POIGNEES_MS = 250L

/** Étiquette des traces de diagnostic de l'éditeur (logcat). */
private const val TAG_EDITEUR = "OCnotes.Editeur"
private const val ESSAIS_RECHERCHE_POIGNEES = 8

/** Un geste de défilement compte encore ce temps après son dernier mouvement. */
private const val REPOS_APRES_GESTE_MS = 250L

/** Sélection exprimée dans les offsets UTF-16 natifs d'Android et de Compose. */
data class SelectionEditeurNatif(val debut: Int, val fin: Int)

/** Copie immuable qui peut quitter le thread principal sans exposer l'Editable. */
data class InstantaneEditeurNatif(
    val texte: String,
    val selection: SelectionEditeurNatif,
    val revision: Long,
    val defilementX: Int,
    val defilementY: Int,
)

/**
 * Pont possédé par la composition, jamais par le ViewModel.
 *
 * Il retient le champ uniquement entre [attacher] et [detacher]. Tout texte
 * remis à une coroutine passe d'abord par [instantane], qui crée une String.
 *
 * `@Stable` : identité fixe et aucun état mutable *public* — ses champs sont
 * privés et pilotés à la main. Sans cette annotation, Compose le juge instable
 * et [EditeurNatif] recompose son `AndroidView` à chaque frappe.
 */
@Stable
class SessionEditeurNatif {
    private var champ: EditText? = null
    private var revision: Long = 0

    /**
     * La note entière, tant que le champ n'en porte que le début
     * ([ChargementParMorceaux]) : l'aperçu, le plan et la sortie ne doivent
     * jamais lire un texte partiel, ni attendre la fin.
     */
    private var enChargement: InstantaneEditeurNatif? = null

    /** Titre choisi dans le plan pendant ce chargement, ou -1. */
    private var sautEnAttente = -1

    /** Le chargement est fini : va au titre choisi entre-temps. Vrai s'il y en avait un. */
    @MainThread
    internal fun reprendreSaut(): Boolean {
        val position = sautEnAttente
        sautEnAttente = -1
        return position >= 0 && sauterVers(revision, position)
    }

    @MainThread
    internal fun chargerParMorceaux(texte: String, revisionInitiale: Long) {
        revision = revisionInitiale
        enChargement = InstantaneEditeurNatif(texte, SelectionEditeurNatif(0, 0), revisionInitiale, 0, 0)
    }

    /** Posée par [EditeurNatif] avec le champ ; `null` sans coloration. */
    internal var coloration: Habillage? = null

    @MainThread
    fun instantane(): InstantaneEditeurNatif? = champ?.let { vue ->
        InstantaneEditeurNatif(
            texte = vue.text.toString(),
            selection = SelectionEditeurNatif(vue.selectionStart, vue.selectionEnd),
            revision = revision,
            defilementX = vue.scrollX,
            defilementY = vue.scrollY,
        )
    } ?: enChargement

    /** La révision du texte affiché, à comparer à celle d'un calcul fait dessus. */
    @MainThread
    fun revisionCourante(): Long = revision

    /** Colore les balises, si elles ont été calculées sur le texte affiché. Faux sinon. */
    @MainThread
    internal fun colorer(
        revisionAttendue: Long,
        balises: Balises,
        visuelle: CarteVisuelle = CarteVisuelle.AUCUNE,
    ): Boolean {
        if (!revisionNativeToujoursCourante(revisionAttendue, revision)) return false
        val coloration = coloration ?: return false
        coloration.recevoir(balises, visuelle)
        return true
    }

    @MainThread
    fun selection(): SelectionEditeurNatif? = champ?.let {
        SelectionEditeurNatif(it.selectionStart, it.selectionEnd)
    }

    @MainThread
    fun restaurerSelection(selection: SelectionEditeurNatif): Boolean {
        val vue = champ ?: return false
        vue.setSelection(
            selection.debut.coerceIn(0, vue.length()),
            selection.fin.coerceIn(0, vue.length()),
        )
        return true
    }

    /** Remplace une plage sans recréer le champ ni effacer sa pile d'annulation. */
    @MainThread
    fun appliquerRemplacement(
        revisionAttendue: Long,
        remplacement: RemplacementNatif,
        selection: SelectionEditeurNatif,
    ): Boolean {
        val vue = champ ?: return false
        if (!revisionNativeToujoursCourante(revisionAttendue, revision)) return false
        val editable = vue.text
        val borneDebut = remplacement.debut.coerceIn(0, editable.length)
        val borneFin = remplacement.fin.coerceIn(borneDebut, editable.length)
        if (!remplacement.vide) editable.replace(borneDebut, borneFin, remplacement.texte)
        restaurerSelection(selection)
        // Le bouton Compose de la barre de format prend temporairement le focus.
        // Le rendre au champ permet notamment à l'annulation Android de recevoir
        // immédiatement Ctrl+Z après le remplacement ciblé.
        vue.requestFocus()
        return true
    }

    /**
     * Coche ou décoche la case dont le « [ » est à [position], depuis l'aperçu.
     *
     * Rien n'est écrit si le champ a changé depuis le rendu affiché
     * ([revisionAttendue]) ou s'il ne porte pas une case à cet endroit
     * ([basculerCase]) : l'appelant refait alors le rendu. Renvoie la nouvelle
     * révision, ou `null`.
     *
     * Un seul `Editable.replace`, comme une mise en forme : la pile
     * d'annulation garde la bascule, et le `TextWatcher` signale la mutation
     * qui programme l'enregistrement. Contrairement à [appliquerRemplacement],
     * ni focus ni curseur : le champ est masqué sous l'aperçu, et il doit s'y
     * retrouver tel qu'on l'a laissé — sélection, défilement compris.
     */
    @MainThread
    fun cocherCase(revisionAttendue: Long, position: Int): Long? {
        val vue = champ ?: return null
        if (!revisionNativeToujoursCourante(revisionAttendue, revision)) return null
        val editable = vue.text
        val remplacement = basculerCase(editable, position) ?: return null
        val debut = vue.selectionStart
        val fin = vue.selectionEnd
        val defilementX = vue.scrollX
        val defilementY = vue.scrollY
        val ecrire = {
            editable.replace(remplacement.debut, remplacement.fin, remplacement.texte)
            // Longueur inchangée : la sélection d'avant reste valide telle quelle.
            if (debut >= 0 && fin >= 0) vue.setSelection(debut, fin)
        }
        // Pendant le `replace`, `TextView.updateAfterEdit` appelle aussitôt
        // `bringPointIntoView` : retirer le droit de suivi *après* coup laissait
        // le champ masqué se recadrer sur le curseur, et le retour en saisie ne
        // retrouvait plus l'endroit où l'on lisait. Le suivi est donc coupé
        // pendant toute l'écriture, puis le droit accordé par le changement de
        // texte est retiré, pour le dessin qui suivra.
        if (vue is ChampEditeur) vue.sansSuiviCurseur(ecrire) else ecrire()
        // Ceinture et bretelles : un `EditText` ordinaire (harnais debug) n'a
        // pas ce garde ; le défilement d'avant est remis tel quel.
        if (vue.scrollX != defilementX || vue.scrollY != defilementY) vue.scrollTo(defilementX, defilementY)
        return revision
    }

    @MainThread
    fun demanderFocusEtClavier(): Boolean {
        val vue = champ ?: return false
        vue.requestFocus()
        vue.post {
            (vue.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(vue, InputMethodManager.SHOW_IMPLICIT)
        }
        return true
    }

    /** Déplace le champ sans modifier texte, sélection ni historique d'annulation. */
    @MainThread
    fun defilerVers(progression: Float): Boolean {
        val vue = champ ?: return false
        val maximum = vue.etatDefilementNatif().maximum
        vue.scrollTo(
            vue.scrollX,
            (maximum * progression.coerceIn(0f, 1f)).roundToInt(),
        )
        return true
    }

    /**
     * L'endroit du texte où l'on se trouve, pour le plan : la ligne du curseur
     * si elle est à l'écran, sinon la première ligne visible — on lit
     * peut-être loin de l'endroit où l'on a tapé.
     *
     * Rendu en **fin** de ligne : un titre commence après son `## `, et un
     * curseur posé en tête de la ligne du titre doit déjà compter comme dans
     * sa section (vu sur le téléphone : à l'ouverture, curseur à 0, le
     * premier titre n'était pas mis en évidence).
     */
    @MainThread
    fun repereVisible(): Int? {
        // Une grosse note se charge encore : on en lit le début.
        val vue = champ ?: return enChargement?.let { finLigne(it.texte, 0) }
        val mise = vue.layout ?: return vue.selectionStart.coerceAtLeast(0)
        val haut = vue.scrollY
        val bas = haut + vue.etatDefilementNatif().hauteurVisible
        val curseur = vue.selectionStart.coerceIn(0, vue.length())
        val ligneCurseur = mise.getLineForOffset(curseur)
        val ligne = if (mise.getLineBottom(ligneCurseur) > haut && mise.getLineTop(ligneCurseur) < bas) {
            ligneCurseur
        } else {
            mise.getLineForVertical(haut)
        }
        return mise.getLineEnd(ligne)
    }

    /**
     * Saut du plan : pose le curseur à [position] et amène sa ligne en haut du
     * champ.
     *
     * Rien n'est fait si le champ a changé depuis le rendu dont vient la
     * position ([revisionAttendue]) : elle ne désignerait plus le titre.
     * L'appelant refait alors le plan. Ni texte ni spans ne sont touchés, et le
     * clavier n'est pas demandé : fermé, il le reste.
     *
     * Le suivi du curseur de [ChampEditeur], que la nouvelle sélection
     * autorise, n'amène la ligne que *dans* l'écran ; le défilement explicite
     * qui suit la met en haut, et le suivi du dessin suivant n'a alors plus
     * rien à faire — le curseur est visible. La coloration du code suit le
     * défilement d'elle-même (`setOnScrollChangeListener`).
     */
    @MainThread
    fun sauterVers(revisionAttendue: Long, position: Int): Boolean {
        if (!revisionNativeToujoursCourante(revisionAttendue, revision)) return false
        val vue = champ
        if (vue == null) {
            // Le titre n'est peut-être pas encore dans le champ.
            if (enChargement == null) return false
            sautEnAttente = position
            return true
        }
        val cible = position.coerceIn(0, vue.length())
        vue.setSelection(cible)
        // Pas encore de mise en page : le suivi du curseur l'amènera à l'écran.
        val mise = vue.layout ?: return true
        val haut = mise.getLineTop(mise.getLineForOffset(cible))
        vue.scrollTo(vue.scrollX, haut.coerceIn(0, vue.etatDefilementNatif().maximum))
        return true
    }

    /**
     * Le repère d'où part une recherche : le curseur s'il est à l'écran, sinon
     * le début de la première ligne visible — comme pour le plan, on lit
     * peut-être loin de l'endroit où l'on a tapé.
     */
    @MainThread
    fun positionVisible(): Int? {
        val vue = champ ?: return null
        val curseur = vue.selectionStart.coerceIn(0, vue.length())
        val mise = vue.layout ?: return curseur
        val haut = vue.scrollY
        val bas = haut + vue.etatDefilementNatif().hauteurVisible
        val ligneCurseur = mise.getLineForOffset(curseur)
        if (mise.getLineBottom(ligneCurseur) > haut && mise.getLineTop(ligneCurseur) < bas) return curseur
        return mise.getLineStart(mise.getLineForVertical(haut))
    }

    /**
     * Le `BackgroundColorSpan` unique de la recherche, sous Android 13 et
     * avant (voir [montrerOccurrence]) ; `null` quand rien n'est marqué.
     */
    private var marqueRecherche: android.text.style.BackgroundColorSpan? = null

    /**
     * Met en évidence l'occurrence [plage] et l'amène à l'écran, sans toucher
     * au texte, à la sélection ni au focus — celui-ci est dans le champ de
     * recherche, clavier ouvert.
     *
     * Rien n'est fait si le champ a changé depuis la photo cherchée
     * ([revisionAttendue]) : la plage ne désignerait plus l'occurrence.
     *
     * Une seule occurrence est marquée à la fois : `setSpan` est quadratique,
     * et un span par occurrence de « e » referait la lenteur de la coloration
     * sur la note entière (carnet : `ANDROID-COLORATION`).
     *
     * - Depuis Android 14, `setSearchResultHighlights` : prévu pour la
     *   recherche, dessiné sans le focus et **sans span** — l'`Editable`
     *   n'est pas touché du tout.
     * - Avant, un seul span de fond, déplacé d'occurrence en occurrence. Un
     *   span ne passe pas par le `TextWatcher` : ni révision, ni
     *   enregistrement, ni pile d'annulation. Il est posé sous
     *   `sansSuiviCurseur`, pour que ce changement de spans ne ramène pas le
     *   curseur à l'écran.
     *
     * La sélection, elle, ne convient pas : `TextView` ne dessine le surlignage
     * d'une sélection que si le champ a le focus.
     *
     * Le défilement est explicite, comme le saut du plan : la ligne de
     * l'occurrence est posée au tiers de la hauteur visible quand elle n'est
     * pas déjà entièrement à l'écran. La hauteur visible tient compte du
     * clavier, qui rétrécit le champ (`imePadding`). [defiler] faux (recherche
     * refaite après une frappe) : l'occurrence est marquée, le champ reste où
     * l'on tape.
     */
    @MainThread
    fun montrerOccurrence(
        revisionAttendue: Long,
        plage: IntRange,
        couleur: Int,
        couleurCourante: Int,
        defiler: Boolean = true,
    ): Boolean {
        val vue = champ ?: return false
        if (!revisionNativeToujoursCourante(revisionAttendue, revision)) return false
        val debut = plage.first.coerceIn(0, vue.length())
        val fin = (plage.last + 1).coerceIn(debut, vue.length())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            vue.searchResultHighlightColor = couleur
            vue.focusedSearchResultHighlightColor = couleurCourante
            vue.setSearchResultHighlights(debut, fin)
            vue.focusedSearchResultIndex = 0
        } else {
            // Un span garde sa couleur : au changement de thème, l'ancien est
            // retiré et un nouveau posé à la teinte du thème.
            val ancienne = marqueRecherche
            val marque = ancienne?.takeIf { it.backgroundColor == couleurCourante }
                ?: android.text.style.BackgroundColorSpan(couleurCourante).also { marqueRecherche = it }
            val poser = {
                if (ancienne != null && ancienne !== marque) vue.text.removeSpan(ancienne)
                vue.text.setSpan(marque, debut, fin, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (vue is ChampEditeur) vue.sansSuiviCurseur(poser) else poser()
        }
        if (!defiler) return true
        val mise = vue.layout ?: return true
        val ligne = mise.getLineForOffset(debut)
        val haut = vue.scrollY
        val hauteur = vue.etatDefilementNatif().hauteurVisible
        val dessus = mise.getLineTop(ligne)
        val dessous = mise.getLineBottom(mise.getLineForOffset(fin))
        if (dessus < haut || dessous > haut + hauteur) {
            val cible = dessus - hauteur / 3
            vue.scrollTo(vue.scrollX, cible.coerceIn(0, vue.etatDefilementNatif().maximum))
        }
        return true
    }

    /** Retire la mise en évidence de la recherche, quelle que soit la voie qui l'a posée. */
    @MainThread
    fun effacerOccurrence() {
        val vue = champ ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // L'indice d'abord : `focusedSearchResultIndex` lève une exception
            // s'il n'y a pas de plages, et un indice resté à 0 désignerait une
            // plage qui n'existe plus.
            if (vue.searchResultHighlights != null) {
                vue.focusedSearchResultIndex = android.widget.TextView.FOCUSED_SEARCH_RESULT_INDEX_NONE
            }
            vue.setSearchResultHighlights(*IntArray(0))
        }
        marqueRecherche?.let { marque ->
            val retirer = { vue.text.removeSpan(marque) }
            if (vue is ChampEditeur) vue.sansSuiviCurseur(retirer) else retirer()
        }
        marqueRecherche = null
    }

    /**
     * À la fermeture de la recherche : le curseur va au début de la dernière
     * occurrence visitée, que l'on voit déjà. Rien sur une révision périmée.
     */
    @MainThread
    fun poserCurseur(revisionAttendue: Long, position: Int): Boolean {
        val vue = champ ?: return false
        if (!revisionNativeToujoursCourante(revisionAttendue, revision)) return false
        vue.setSelection(position.coerceIn(0, vue.length()))
        return true
    }

    @MainThread
    internal fun attacher(vue: EditText, revisionInitiale: Long) {
        check(champ == null || champ === vue) {
            "Une session native est déjà attachée." // i18n-ok : invariant interne, jamais affiché.
        }
        champ = vue
        enChargement = null
        revision = revisionInitiale
    }

    @MainThread
    internal fun signalerModification(vue: EditText): Long? {
        if (champ !== vue) return null
        revision += 1
        return revision
    }

    @MainThread
    internal fun detacher(vue: EditText) {
        if (champ !== vue) return
        (vue.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(vue.windowToken, 0)
        vue.clearFocus()
        champ = null
        coloration = null
    }
}

/**
 * Champ Android monolithique partagé par l'écran de production et le harnais
 * debug. [texteInitial] est posé une fois dans `factory` : `update` ne rappelle
 * jamais `setText`.
 *
 * Le texte n'est posé qu'à la frame suivante : le champ vide se dessine
 * aussitôt, l'écran a le temps de peindre son indicateur d'attente, puis
 * [onVisible] est appelé au premier dessin réel du champ pour lever cet overlay,
 * et [onPret] quand la note entière est dans le champ, prête à être modifiée :
 * en même temps, sauf pour une grosse note ([ChargementParMorceaux]).
 */
@Composable
@SuppressLint("WrongConstant") // LineBreaker exige API 29 ; Layout garde la compatibilité API 26.
fun EditeurNatif(
    texteInitial: String,
    session: SessionEditeurNatif,
    modifier: Modifier = Modifier,
    selectionInitiale: SelectionEditeurNatif = SelectionEditeurNatif(0, 0),
    revisionInitiale: Long = 0,
    defilementInitialX: Int = 0,
    defilementInitialY: Int = 0,
    demanderFocus: Boolean = false,
    masque: Boolean = false,
    saisieAutomatique: Boolean = true,
    description: String? = null,
    indication: String? = null,
    descriptionDefilementRapide: String? = null,
    creerChamp: (Context) -> EditText = ::ChampEditeur,
    onInitialise: (EditText, Long) -> Unit = { _, _ -> },
    onMutation: (Long) -> Unit = {},
    onAvantDetachement: (InstantaneEditeurNatif) -> Unit = {},
    /** Premier dessin du texte : au moins le début de la note est lisible. */
    onVisible: () -> Unit = {},
    onPret: () -> Unit = {},
    colorationCode: Boolean = false,
    onColoration: (spans: Int, ms: Double) -> Unit = { _, _ -> },
    /**
     * Police de l'édition visuelle ([HabillageVisuel]), ou `null` pour montrer
     * le Markdown tel quel. Lue à la création du champ. Demande [colorationCode].
     */
    policeVisuelle: PoliceInterface? = null,
    /** Entrée poursuit les listes Markdown (voir [suiteDeListe]). Faux pour un `.txt`. */
    suiteListes: Boolean = false,
    onSelection: (debut: Int, fin: Int) -> Unit = { _, _ -> },
) {
    val couleurTexte = androidx.compose.material3.MaterialTheme.colorScheme.onSurface.toArgb()
    val couleurIndication =
        androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
    val couleurFond = androidx.compose.material3.MaterialTheme.colorScheme.surface.toArgb()
    val couleurCurseur = androidx.compose.material3.MaterialTheme.colorScheme.primary.toArgb()
    val couleurSelection = androidx.compose.material3.MaterialTheme.colorScheme.primary
        .copy(alpha = 0.28f)
        .toArgb()
    // Teinte tertiaire du thème, voisine du turquoise du curseur sans le
    // doubler ; légèrement estompée pour rester en retrait du texte.
    val couleurCode = androidx.compose.material3.MaterialTheme.colorScheme.tertiary
        .copy(alpha = COLORATION_ALPHA)
        .toArgb()
    val themeVisuel = ThemeVisuel(
        balise = couleurCode,
        fondCode = androidx.compose.material3.MaterialTheme.colorScheme.surfaceVariant.toArgb(),
        lien = androidx.compose.material3.MaterialTheme.colorScheme.primary.toArgb(),
        discret = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant.toArgb(),
        filet = androidx.compose.material3.MaterialTheme.colorScheme.outlineVariant.toArgb(),
        fond = couleurFond,
        densite = LocalDensity.current.density,
    )
    val densite = LocalDensity.current
    val paddingHorizontal = with(densite) { 20.dp.roundToPx() }
    val paddingTop = with(densite) { 8.dp.roundToPx() }
    val paddingBottom = with(densite) { 48.dp.roundToPx() }
    val margeRognage = with(densite) { 8.dp.roundToPx() }
    val mutationCourante = rememberUpdatedState(onMutation)
    // Celui de la première composition de la session, jamais un plus récent :
    // quand la note est rechargée, le champ qui part doit s'adresser au
    // chargement dont il vient, pas à celui qui le remplace.
    val detachement = remember(session) { onAvantDetachement }
    val visibleCourant = rememberUpdatedState(onVisible)
    val pretCourant = rememberUpdatedState(onPret)
    val selectionCourante = rememberUpdatedState(onSelection)
    var defilement by remember(session) { mutableStateOf(EtatDefilementNatif()) }

    key(session) {
        Box(modifier = modifier) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    val debutInitialisation = System.nanoTime()
                    creerChamp(context).apply {
                        // Compose impose déjà la taille. Sans ces paramètres, le
                        // champ passe pour « à la taille du texte » et demande
                        // une nouvelle mise en page de l'écran à chaque frappe.
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        contentDescription = description
                        // Visible sur une note vide seulement : sans elle, un
                        // champ vide ne se distingue pas d'un écran inerte.
                        hint = indication
                        gravity = Gravity.TOP or Gravity.START
                        setHorizontallyScrolling(false)
                        isVerticalScrollBarEnabled = false
                        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                        inputType = InputType.TYPE_CLASS_TEXT or
                            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                        // Jamais d'éditeur plein écran, en paysage : il
                        // recopierait toute la note dans sa propre vue
                        // (`ExtractedText`), à chaque modification.
                        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                            EditorInfo.IME_FLAG_NO_FULLSCREEN
                        breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
                        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                        typeface = Typeface.MONOSPACE
                        textSize = 15f
                        // Valeur de la sonde mesurée : la modifier change le coût
                        // du StaticLayout initial sur les 8 853 lignes.
                        setLineSpacing(0f, 1.35f)
                        if (policeVisuelle != null) {
                            typeface = typefaceDePolice(context, policeVisuelle)
                            // Le corps de texte de l'aperçu ; ces polices sont
                            // plus hautes que la chasse fixe.
                            textSize = 16f
                            setLineSpacing(0f, 1.2f)
                            // Un mot seul après une balise cachée ferait compter
                            // la hauteur d'une autre police : la ligne grandirait
                            // de 20 % en cachant sa balise.
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isFallbackLineSpacing = false
                            setEditableFactory(
                                object : Editable.Factory() {
                                    override fun newEditable(source: CharSequence): Editable = TexteVisuel(source)
                                },
                            )
                        }
                        setTextColor(couleurTexte)
                        setHintTextColor(couleurIndication)
                        setBackgroundColor(couleurFond)
                        highlightColor = couleurSelection
                        setPadding(
                            paddingHorizontal,
                            paddingTop,
                            paddingHorizontal,
                            paddingBottom,
                        )
                        (this as? ChampEditeur)?.margeRognagePx = margeRognage
                        setSelectAllOnFocus(false)
                        // Chaque mouvement du curseur remonte à l'écran, qui en
                        // déduit les boutons à surligner dans la barre.
                        (this as? ChampEditeur)?.surSelection = { debut, fin ->
                            selectionCourante.value(debut, fin)
                            session.coloration?.curseurDeplace()
                        }
                        isSaveEnabled = false
                        teinterCurseur(couleurCurseur)

                        // Tout ce qui suit est reporté d'une frame : le champ
                        // vide se dessine d'abord — l'overlay d'attente de
                        // l'écran a le temps de peindre — puis le layout des
                        // milliers de lignes s'exécute. `attacher` est reporté
                        // avec le reste pour qu'une sortie dans cette frame ne
                        // photographie jamais un champ encore vide.
                        post {
                            if (!isAttachedToWindow) return@post

                            val attacher = {
                                session.attacher(this@apply, revisionInitiale)
                                addTextChangedListener(
                                    object : TextWatcher {
                                        /** Position d'un saut de ligne tapé seul, à examiner après coup ; -1 sinon. */
                                        private var sautDeLigne = -1

                                        /** Vrai pendant la suite de liste, qui modifie elle-même le texte. */
                                        private var enSuite = false

                                        override fun beforeTextChanged(
                                            s: CharSequence?,
                                            start: Int,
                                            count: Int,
                                            after: Int,
                                        ) = Unit

                                        override fun onTextChanged(
                                            s: CharSequence?,
                                            start: Int,
                                            before: Int,
                                            count: Int,
                                        ) {
                                            // Un `Editable` ne se modifie pas pendant ce rappel :
                                            // le saut de ligne est seulement noté, et traité
                                            // dans `afterTextChanged`.
                                            sautDeLigne = if (
                                                suiteListes && !enSuite &&
                                                before == 0 && count == 1 && s?.get(start) == '\n'
                                            ) {
                                                start
                                            } else {
                                                -1
                                            }
                                            // Les balises connues restent en face de leur texte.
                                            val suivi = session.coloration ?: return
                                            (s as? Editable)?.let { suivi.apresModification(it, start, before, count) }
                                        }

                                        override fun afterTextChanged(s: Editable?) {
                                            session.signalerModification(this@apply)?.let {
                                                mutationCourante.value(it)
                                            }
                                            val position = sautDeLigne
                                            sautDeLigne = -1
                                            if (position >= 0 && s != null) poursuivreListe(s, position)
                                        }

                                        /**
                                         * Entrée en fin d'élément de liste : un seul `replace`,
                                         * qui garde la pile d'annulation et le clavier.
                                         *
                                         * Rien pendant une composition du clavier — le saut de
                                         * ligne ferait partie d'un mot en cours —, ni quand le
                                         * curseur n'est pas juste après lui : ce n'est alors
                                         * pas une frappe, mais un collage ou un remplacement.
                                         */
                                        private fun poursuivreListe(s: Editable, position: Int) {
                                            if (BaseInputConnection.getComposingSpanStart(s) >= 0) return
                                            if (selectionStart != position + 1 || selectionEnd != position + 1) return
                                            val suite = suiteDeListe(s, position) ?: return
                                            enSuite = true
                                            try {
                                                val r = suite.remplacement
                                                s.replace(r.debut, r.fin, r.texte)
                                                setSelection(suite.curseur)
                                            } finally {
                                                enSuite = false
                                            }
                                        }
                                    },
                                )
                            }

                            // Une note qu'on rouvre à l'endroit où on l'avait
                            // laissée se charge d'un bloc : cet endroit peut
                            // être loin du début.
                            val parMorceaux = texteInitial.length > ChargementParMorceaux.SEUIL &&
                                selectionInitiale.debut == 0 && selectionInitiale.fin == 0 &&
                                defilementInitialY == 0 && !demanderFocus
                            if (parMorceaux) {
                                session.chargerParMorceaux(texteInitial, revisionInitiale)
                                ChargementParMorceaux(
                                    vue = this,
                                    texte = texteInitial,
                                    sansSuivi = { ajout ->
                                        (this as? ChampEditeur)?.sansSuiviCurseur(ajout) ?: ajout()
                                    },
                                    enGeste = { (this as? ChampEditeur)?.enGeste == true },
                                    surAjout = {
                                        session.coloration?.suiteAjoutee()
                                        defilement = etatDefilementNatif()
                                    },
                                    surFin = {
                                        attacher()
                                        onInitialise(this, debutInitialisation)
                                        pretCourant.value()
                                        val touche = (this as? ChampEditeur)?.reprendreToucher() == true
                                        if (!session.reprendreSaut() && touche) {
                                            session.demanderFocusEtClavier()
                                        }
                                    },
                                ).commencer()
                            } else {
                                setText(texteInitial, TextView.BufferType.EDITABLE)
                                setSelection(
                                    selectionInitiale.debut.coerceIn(0, length()),
                                    selectionInitiale.fin.coerceIn(0, length()),
                                )
                            }

                            if (colorationCode) {
                                session.coloration = if (policeVisuelle != null) {
                                    (this@apply as? ChampEditeur)?.surCase = { position ->
                                        session.cocherCase(session.revisionCourante(), position)
                                    }
                                    HabillageVisuel(this@apply, themeVisuel)
                                } else {
                                    ColorationFenetre(this@apply, couleurCode, onColoration)
                                }
                            }

                            if (!parMorceaux) attacher()
                            setOnScrollChangeListener { _, _, _, _, _ ->
                                defilement = etatDefilementNatif()
                                session.coloration?.suivre()
                            }
                            if (!parMorceaux) {
                                onInitialise(this@apply, debutInitialisation)
                                post {
                                    scrollTo(defilementInitialX, defilementInitialY)
                                    defilement = etatDefilementNatif()
                                    if (demanderFocus) session.demanderFocusEtClavier()
                                }
                            }
                            this@apply.viewTreeObserver.addOnPreDrawListener(
                                object : ViewTreeObserver.OnPreDrawListener {
                                    override fun onPreDraw(): Boolean {
                                        this@apply.viewTreeObserver
                                            .removeOnPreDrawListener(this)
                                        // La mise en page existe enfin : on sait ce
                                        // qui est à l'écran.
                                        session.coloration?.suivre(force = true)
                                        visibleCourant.value()
                                        if (!parMorceaux) pretCourant.value()
                                        return true
                                    }
                                },
                            )
                        }
                    }
                },
                update = { champ ->
                    // Styles et visibilité seulement : jamais de setText dans ce bloc.
                    champ.masquer(masque)
                    // Réglage de confidentialité, pas de performance : voir
                    // `PreferencesAffichage.saisieAutomatiqueEdition`.
                    (champ as? ChampEditeur)?.saisieAutomatique = saisieAutomatique
                    champ.setTextColor(couleurTexte)
                    champ.setHintTextColor(couleurIndication)
                    champ.setBackgroundColor(couleurFond)
                    champ.highlightColor = couleurSelection
                    champ.teinterCurseur(couleurCurseur)
                    session.coloration?.changerTheme(themeVisuel)
                },
                onRelease = { champ ->
                    champ.setOnScrollChangeListener(null)
                    session.instantane()?.let { detachement(it) }
                    session.detacher(champ)
                },
            )

            if (!masque) {
                BandeDefilementRapideNatif(
                    etat = defilement,
                    description = descriptionDefilementRapide,
                    onDefiler = session::defilerVers,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
        }
    }
}

private fun EditText.etatDefilementNatif(): EtatDefilementNatif {
    val hauteurVisible = (height - compoundPaddingTop - compoundPaddingBottom)
        .coerceAtLeast(0)
    val hauteurContenu = layout?.height ?: hauteurVisible
    val maximum = (hauteurContenu - hauteurVisible).coerceAtLeast(0)
    return EtatDefilementNatif(
        position = scrollY.coerceIn(0, maximum),
        maximum = maximum,
        hauteurVisible = hauteurVisible,
    )
}

private fun EditText.teinterCurseur(couleur: Int) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        textCursorDrawable?.let { curseur ->
            val enveloppe = DrawableCompat.wrap(curseur.mutate())
            DrawableCompat.setTint(enveloppe, couleur)
            textCursorDrawable = enveloppe
        }
    }
}

/**
 * Retire le champ de la vue sans le détruire : texte, mise en page,
 * défilement et pile d'annulation restent en place.
 *
 * C'est ce que fait l'aperçu. Reconstruire le champ au retour coûtait
 * 1,4 s de mise en page sur 285 ko et vidait l'historique d'annulation
 * (section 7 bis d'`ARCHITECTURE.md`).
 */
private fun EditText.masquer(masque: Boolean) {
    val visibilite = if (masque) View.INVISIBLE else View.VISIBLE
    if (visibility == visibilite) return
    if (masque) {
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }
    visibility = visibilite
}

/**
 * `EditText` dont la saisie automatique se coupe pour de bon.
 *
 * `importantForAutofill` ne suffit pas, ni sur le champ ni sur la vue hôte de
 * Compose : le système envoie quand même une requête au service de saisie
 * automatique dès que le champ prend le focus, un `EditText` étant réputé
 * remplissable d'office. Seul un type d'autofill nul l'en empêche. Constaté sur
 * le banc (Android 15, `dumpsys autofill`) : une session vers le service Google
 * et une vers l'autofill « augmenté » avec les deux exclusions, aucune avec
 * celle-ci.
 *
 * `EditText` et non `AppCompatEditText`, malgré lint : l'application n'est pas
 * une activité AppCompat et n'en dépend pas directement (la bibliothèque n'arrive
 * que par AppAuth). Ses aides — emoji, teinte, réception de contenu — viendraient
 * s'ajouter au champ dont les mesures sur la note de 295 ko ont été faites sans.
 */
@SuppressLint("AppCompatCustomView")
internal open class ChampEditeur(context: Context) : EditText(context) {
    var saisieAutomatique: Boolean = true

    private var suiviCurseurAutorise = true

    /** Prévenu à chaque changement de sélection, curseur seul compris. */
    var surSelection: ((debut: Int, fin: Int) -> Unit)? = null

    /** Toucher d'une case à cocher dessinée ; `position` est celle de son « [ ». */
    var surCase: ((position: Int) -> Unit)? = null

    /**
     * Hauteur, en bas du champ, où le texte est rogné pendant le défilement.
     *
     * `TextView.onDraw` rogne le texte à la marge basse du champ, sauf quand la
     * note est défilée tout en bas. Avec la marge de respiration de fin de note
     * (48 dp), le texte s'arrêtait donc 48 dp au-dessus de la barre de mise en
     * forme, au milieu de la note : une bande vide. Le rognage lit
     * [getExtendedPaddingBottom] pendant [onDraw], et seulement là.
     */
    var margeRognagePx: Int = Int.MAX_VALUE

    override fun getExtendedPaddingBottom(): Int =
        margeBasseLue(super.getExtendedPaddingBottom(), margeRognagePx, enDessin)

    /**
     * Vrai le temps de [onDraw] : la marge rognée ne sert qu'au dessin.
     *
     * Tout le reste lit aussi [getExtendedPaddingBottom] pour borner le
     * défilement — `bringPointIntoView`, le glissé du doigt (`Touch`) — alors
     * que le défilement rapide lit la marge réelle. Rognée partout, elle
     * donnait deux bas de note différents : taper sur la dernière ligne
     * descendait jusqu'à l'aération, et le toucher suivant faisait remonter le
     * texte de 40 dp (constaté sur le Redmi, `scrollY` 4005 → 3895).
     */
    private var enDessin = false

    override fun onDraw(canvas: android.graphics.Canvas) {
        enDessin = true
        try {
            super.onDraw(canvas)
        } finally {
            enDessin = false
        }
    }

    /**
     * `TextView` ramène le curseur à l'écran à chaque dessin qui suit un
     * changement de texte **ou de spans**. Colorer la fenêtre visible pendant
     * un défilement en est un : au relâchement du doigt, la note retombait là
     * où se trouvait le curseur (pile relevée sur appareil le 4 octobre 2026 :
     * `TextView.onPreDraw` → `bringPointIntoView` → `scrollTo`). La sonde, dont
     * le champ n'avait pas le focus, ne le montrait pas.
     *
     * Le suivi n'est donc accordé que si quelque chose qui concerne vraiment le
     * curseur a bougé — sélection, texte, taille du champ (clavier), focus —, et
     * il est consommé par le dessin qui l'exécute.
     */
    private fun autoriserSuiviCurseur() {
        suiviCurseurAutorise = true
    }

    /** Vrai pendant [sansSuiviCurseur] : aucun recadrage, même différé. */
    private var suiviSuspendu = false

    /**
     * Exécute [action] — un changement fait hors de la saisie, comme une case
     * cochée depuis l'aperçu — sans que le champ se recadre sur le curseur.
     *
     * `bringPointIntoView` est refusé pendant l'action, y compris l'appel
     * immédiat de `TextView.updateAfterEdit`, et le droit de suivi que le
     * changement de texte vient d'accorder est retiré à la fin : le dessin
     * suivant ne recadre pas non plus.
     */
    internal fun sansSuiviCurseur(action: () -> Unit) {
        suiviSuspendu = true
        try {
            action()
        } finally {
            suiviSuspendu = false
            suiviCurseurAutorise = false
        }
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        autoriserSuiviCurseur()
        // Une poignée, un toucher : Android sait de nouveau quelle extrémité suivre.
        if (!selectionAuDoigt) extremiteTiree = null
        super.onSelectionChanged(selStart, selEnd)
        if (selStart != selEnd && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Les poignées ne s'affichent qu'après ce rappel, et `Editor` les
            // crée à la première sélection : on les cherche un peu plus tard.
            removeCallbacks(chercherPoignees)
            essaisRecherchePoignees = ESSAIS_RECHERCHE_POIGNEES
            postDelayed(chercherPoignees, DELAI_RECHERCHE_POIGNEES_MS)
        }
        surSelection?.invoke(selStart, selEnd)
    }

    override fun onTextChanged(texte: CharSequence?, start: Int, avant: Int, apres: Int) {
        autoriserSuiviCurseur()
        super.onTextChanged(texte, start, avant, apres)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        autoriserSuiviCurseur()
        super.onSizeChanged(w, h, oldw, oldh)
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        autoriserSuiviCurseur()
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
    }

    override fun bringPointIntoView(offset: Int): Boolean {
        if (suiviSuspendu) return false
        val cible = extremiteTiree?.takeIf { it in 0..length() } ?: offset
        return when (suiviCurseur(suiviCurseurAutorise, isLayoutRequested)) {
            SuiviCurseur.REFUSER -> false
            // Mise en page en attente : `TextView` ne fait que noter la cible
            // et rend faux. Consommer le droit ici refuserait le vrai
            // recadrage, au `onPreDraw` qui suit — c'est ce qui laissait une
            // ligne tapée en bas de l'écran sous le bord du champ.
            SuiviCurseur.DIFFERER -> super.bringPointIntoView(cible)
            SuiviCurseur.SUIVRE -> {
                suiviCurseurAutorise = false
                super.bringPointIntoView(cible)
            }
        }
    }

    // --- Défilement pendant une sélection au doigt ---------------------------
    //
    // Après un appui long ou un double toucher, Android étend la sélection en
    // suivant le doigt, mais la place une hauteur de poignée *au-dessus* de
    // lui : la ligne visée n'atteint jamais le bord du champ, et le texte ne
    // défile pas. Constaté sur
    // le banc (Redmi Note 12) : doigt au bas du champ, rien ne bouge ; doigt sur
    // la barre de format, une ligne par mouvement, rien quand il s'immobilise.
    //
    // Le geste reste celui d'Android : on ne fait que défiler, puis lui
    // rejouer le dernier mouvement du doigt, pour qu'il recalcule la sélection
    // sur le texte qui vient de passer dessous.

    /** Vrai d'un geste qui a ouvert ou changé une sélection, jusqu'au lever du doigt. */
    private var selectionAuDoigt = false

    /** Faux tant que le doigt n'a pas quitté l'endroit de l'appui long. */
    private var selectionArmee = false
    private var yAppui = 0f
    private var dernierMouvement: MotionEvent? = null
    private var vitesseSelection = 0f
    private var resteDefilement = 0f
    private var instantPrecedent = 0L
    private var defilementLance = false
    private val seuilGlisse = ViewConfiguration.get(context).scaledTouchSlop

    private val pasDefilementSelection = object : Runnable {
        override fun run() {
            val mouvement = dernierMouvement
            if (!(selectionAuDoigt || poigneeTenue != null) || vitesseSelection == 0f || mouvement == null) {
                defilementLance = false
                return
            }
            val maintenant = SystemClock.uptimeMillis()
            // Borné : une image sautée ne doit pas faire bondir le texte.
            val secondes = (maintenant - instantPrecedent).coerceIn(0L, 50L) / 1000f
            instantPrecedent = maintenant
            resteDefilement += vitesseSelection * secondes
            val pas = resteDefilement.toInt()
            resteDefilement -= pas

            val hauteurVisible = height - compoundPaddingTop - compoundPaddingBottom
            val maximum = ((layout?.height ?: 0) - hauteurVisible).coerceAtLeast(0)
            val avant = scrollY
            scrollTo(scrollX, (avant + pas).coerceIn(0, maximum))
            if (scrollY != avant) rejouer(mouvement)
            postOnAnimation(this)
        }
    }

    /**
     * Extrémité que le doigt a tirée, à garder en vue jusqu'au prochain
     * changement de sélection.
     *
     * Au lever du doigt, Android ouvre le clavier ; le champ rétrécit et
     * `TextView` ramène à l'écran la *fin* de la sélection. Après une sélection
     * tirée vers le haut, c'est l'extrémité restée en place, parfois des écrans
     * plus bas : le texte sautait loin de ce qu'on venait de sélectionner.
     *
     * Nullable plutôt que -1 : `TextView` appelle déjà ces méthodes depuis son
     * constructeur, avant les initialiseurs de cette classe, et `null` est la
     * valeur par défaut de la JVM.
     */
    private var extremiteTiree: Int? = null
    private var debutAppui = -1

    /** Sélection au moment où le doigt s'est posé : la comparer dit si le geste sélectionne. */
    private var selectionAuPoser = -1L

    // --- Double toucher ou toucher puis défilement ---------------------------
    //
    // Un toucher suivi, en moins de 300 ms, d'un glissé : `Editor` y voit un
    // double toucher glissé, qui sélectionne, alors qu'on voulait souvent
    // défiler. Relevé sur les gestes de l'utilisateur : un double toucher voulu
    // laisse le doigt presque immobile 250 ms (32 px au plus, sur huit gestes) ;
    // le toucher puis défilement l'avait déjà emmené de 465 px au bout de
    // 100 ms.
    //
    // Défaire la sélection après coup ne tient pas (code d'`Editor`, Android 13) :
    // seul un lever clôt son glissé de sélection — il ignore l'annulation —, et
    // ce lever relance une classification différée qui *réapplique* la
    // sélection, puis relâche l'interception au milieu de l'événement, ce que
    // l'interop Compose transforme en annulation du geste entier. Tout cela
    // constaté sur le banc.
    //
    // On décide donc *avant* `Editor` : le poser qui ferait un double toucher
    // est retenu au plus [DELAI_INTENTION_MS]. Si le doigt file entre-temps,
    // `Editor` reçoit un poser daté au-delà du délai de double toucher — un
    // premier toucher, et le champ défile normalement ; sinon il reçoit le
    // poser d'origine, et la sélection se fait comme avant, avec ce retard.

    private var poserRetenu: MotionEvent? = null

    /** Position de la case que le poser retenu touche, ou -1. */
    private var caseRetenue = -1
    private val mouvementsRetenus = ArrayList<MotionEvent>()
    private val delaiDoubleToucher = ViewConfiguration.getDoubleTapTimeout().toLong()
    private val ecartDoubleToucher = ViewConfiguration.get(context).scaledDoubleTapSlop
    // `scaledDoubleTapTouchSlop` est cachée ; Android la fixe égale à celle-ci.
    private val zoneToucher = ViewConfiguration.get(context).scaledTouchSlop

    /** Le geste précédent, tel qu'`Editor` le juge pour reconnaître un double toucher. */
    private var dernierPoser = 0L
    private var dernierLever = Long.MIN_VALUE / 2
    private var xDernierPoser = 0f
    private var yDernierPoser = 0f
    private var resteDansLaZone = false

    /** Où l'on a touché le texte pendant que la note se charge encore, ou -1. */
    private var toucherEnAttente = -1

    /** Case touchée pendant ce même chargement, ou -1. */
    private var caseEnAttente = -1

    /**
     * Rejoue ce qu'on a touché pendant le chargement : coche la case, ou pose
     * le curseur. Vrai si l'on attend le clavier.
     */
    fun reprendreToucher(): Boolean {
        val case = caseEnAttente
        val position = toucherEnAttente
        caseEnAttente = -1
        toucherEnAttente = -1
        if (case >= 0) surCase?.invoke(case)
        if (position !in 0..length()) return false
        setSelection(position)
        // Passé à l'aperçu entre-temps : pas de clavier par-dessus.
        return visibility == View.VISIBLE
    }

    private var dernierGeste = Long.MIN_VALUE / 2

    /** Vrai tant que le doigt est posé ou que le texte défile, et juste après. */
    val enGeste: Boolean get() = SystemClock.uptimeMillis() - dernierGeste < REPOS_APRES_GESTE_MS

    override fun onScrollChanged(horiz: Int, vert: Int, oldHoriz: Int, oldVert: Int) {
        super.onScrollChanged(horiz, vert, oldHoriz, oldVert)
        dernierGeste = SystemClock.uptimeMillis()
    }

    private val deciderSelection = Runnable { libererPoser(defilement = false) }

    @SuppressLint("ClickableViewAccessibility") // Le clic reste celui de TextView.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        dernierGeste = SystemClock.uptimeMillis()
        if (poserRetenu != null) return retenir(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // Retenu comme pour un double toucher : le doigt peut encore
            // défiler, ou s'attarder pour sélectionner.
            caseRetenue = caseSous(event.x, event.y)
            if (caseRetenue >= 0) {
                poserRetenu = MotionEvent.obtain(event)
                postDelayed(deciderSelection, ViewConfiguration.getLongPressTimeout().toLong())
                return true
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN && seraitDoubleToucher(event)) {
            poserRetenu = MotionEvent.obtain(event)
            postDelayed(deciderSelection, DELAI_INTENTION_MS)
            return true
        }
        return traiter(event)
    }

    /**
     * Position du « [ » de la case dessinée sous ce point, ou -1. Toute la
     * marge à sa gauche compte : la case seule est petite pour un doigt.
     */
    private fun caseSous(x: Float, y: Float): Int {
        if (surCase == null) return -1
        val mise = layout ?: return -1
        val hauteur = y - totalPaddingTop + scrollY
        if (hauteur < 0 || hauteur >= mise.height) return -1
        val ligne = mise.getLineForVertical(hauteur.toInt())
        val case = text.getSpans(mise.getLineStart(ligne), mise.getLineEnd(ligne), StyleVisuel::class.java)
            .firstOrNull { it.genre == GenreHabit.CASE } ?: return -1
        val fin = text.getSpanEnd(case)
        // Tâche vide en fin de note : `fin` est encore sur cette ligne.
        if (mise.getLineForOffset(fin) != ligne) return -1
        return if (x - totalPaddingLeft <= mise.getPrimaryHorizontal(fin)) text.getSpanStart(case) else -1
    }

    /**
     * Dans un tableau dessiné, le caractère touché de la cellule touchée :
     * `TextView` ne connaît que les deux bouts de la rangée. Il passe par ici
     * pour poser le curseur comme pour sélectionner.
     */
    override fun getOffsetForPosition(x: Float, y: Float): Int {
        val defaut = super.getOffsetForPosition(x, y)
        val mise = layout ?: return defaut
        val hauteur = y - totalPaddingTop + scrollY
        if (hauteur < 0 || hauteur >= mise.height) return defaut
        val ligne = mise.getLineForVertical(hauteur.toInt())
        val rangee = text.getSpans(mise.getLineStart(ligne), mise.getLineEnd(ligne), StyleRangee::class.java)
            .firstOrNull() ?: return defaut
        val debut = text.getSpanStart(rangee)
        if (mise.getLineForOffset(debut) != ligne) return defaut
        return debut + rangee.positionSous(
            x - totalPaddingLeft - mise.getPrimaryHorizontal(debut),
            hauteur - mise.getLineTop(ligne),
            text.getSpanEnd(rangee) - debut,
        )
    }

    /** Même règle qu'`EditorTouchState`, un peu plus large : retenir à tort ne coûte qu'un délai. */
    private fun seraitDoubleToucher(poser: MotionEvent): Boolean =
        resteDansLaZone &&
            poser.eventTime - dernierLever <= delaiDoubleToucher &&
            dernierLever - dernierPoser <= delaiDoubleToucher &&
            hypot(poser.x - xDernierPoser, poser.y - yDernierPoser) <= ecartDoubleToucher

    private fun retenir(event: MotionEvent): Boolean {
        val poser = poserRetenu ?: return traiter(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                mouvementsRetenus += MotionEvent.obtain(event)
                val file = abs(event.y - poser.y) >
                    SEUIL_DEFILEMENT_DP * resources.displayMetrics.density
                // Sorti de la case, le doigt ne la coche plus.
                val quitte = caseRetenue >= 0 && hypot(event.x - poser.x, event.y - poser.y) > zoneToucher
                if (file || quitte) libererPoser(defilement = true)
                return true
            }
            else -> {
                if (caseRetenue >= 0 && event.actionMasked == MotionEvent.ACTION_UP) {
                    val case = caseRetenue
                    oublierPoser()
                    playSoundEffect(SoundEffectConstants.CLICK)
                    // Pendant le chargement, la bascule attend la note entière.
                    if (isFocusable) {
                        surCase?.invoke(case)
                    } else {
                        // Touchée deux fois, elle revient à son état.
                        caseEnAttente = if (caseEnAttente == case) -1 else case
                    }
                    return true
                }
                libererPoser(defilement = false)
                return traiter(event)
            }
        }
    }

    /** Abandonne le geste retenu : la case l'a pris pour elle. */
    private fun oublierPoser() {
        removeCallbacks(deciderSelection)
        caseRetenue = -1
        poserRetenu?.recycle()
        poserRetenu = null
        mouvementsRetenus.forEach(MotionEvent::recycle)
        mouvementsRetenus.clear()
    }

    /**
     * Transmet enfin le poser retenu, puis les mouvements reçus depuis. Pour un
     * défilement, le poser est redaté : `Editor` compte le délai depuis le
     * dernier lever, et ne voit plus de double toucher.
     */
    private fun libererPoser(defilement: Boolean) {
        val poser = poserRetenu ?: return
        poserRetenu = null
        caseRetenue = -1
        removeCallbacks(deciderSelection)
        val transmis = if (defilement) {
            poser.redate(maxOf(poser.eventTime, dernierLever + delaiDoubleToucher + 1))
        } else {
            poser
        }
        traiter(transmis)
        if (transmis !== poser) transmis.recycle()
        poser.recycle()
        for (mouvement in mouvementsRetenus) {
            traiter(mouvement)
            mouvement.recycle()
        }
        mouvementsRetenus.clear()
    }

    /** Le même poser, au même endroit, daté de [instant] : `MotionEvent` n'a pas d'accesseur pour l'heure. */
    private fun MotionEvent.redate(instant: Long): MotionEvent = MotionEvent.obtain(
        instant,
        instant,
        action,
        pointerCount,
        Array(pointerCount) { i -> MotionEvent.PointerProperties().also { getPointerProperties(i, it) } },
        Array(pointerCount) { i -> MotionEvent.PointerCoords().also { getPointerCoords(i, it) } },
        metaState,
        buttonState,
        xPrecision,
        yPrecision,
        deviceId,
        edgeFlags,
        source,
        flags,
    )

    private fun traiter(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                extremiteTiree = null
                arreterDefilementSelection()
                selectionAuPoser = bornesSelection()
                dernierPoser = event.eventTime
                xDernierPoser = event.x
                yDernierPoser = event.y
                resteDansLaZone = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(event.x - xDernierPoser, event.y - yDernierPoser) > zoneToucher) {
                    resteDansLaZone = false
                }
                suivreDoigtSelection(event)
            }
            MotionEvent.ACTION_UP -> {
                dernierLever = event.eventTime
                toucherEnAttente = if (!isFocusable && resteDansLaZone) getOffsetForPosition(event.x, event.y) else -1
            }
        }
        val traite = super.onTouchEvent(event)
        // Le geste sélectionne dès que, doigt posé, la sélection change et
        // n'est pas vide. Peu importe ce qui l'a ouverte : un appui long, mais
        // aussi — champ déjà actif, clavier ouvert — un double toucher suivi
        // d'un glissé, qui ne passe jamais par `performLongClick`. Constaté
        // sur le banc : armé sur le seul appui long, le défilement ne partait
        // jamais clavier ouvert. Un défilement à la main ne change pas la
        // sélection ; un toucher la vide.
        if (!selectionAuDoigt &&
            (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) &&
            hasSelection() && bornesSelection() != selectionAuPoser
        ) {
            selectionAuDoigt = true
            selectionArmee = false
            yAppui = event.y
            debutAppui = selectionStart
        }
        // Après `super` : Android peut encore retoucher la sélection au lever.
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            val tiree = selectionAuDoigt && hasSelection()
            arreterDefilementSelection()
            if (tiree) extremiteTiree = if (selectionStart < debutAppui) selectionStart else selectionEnd
        }
        return traite
    }

    private fun suivreDoigtSelection(event: MotionEvent) {
        if (!selectionAuDoigt || !hasSelection()) return
        // Un appui long près du bord ne doit pas défiler de lui-même : on
        // attend que le doigt ait vraiment commencé à étendre.
        if (!selectionArmee) {
            if (abs(event.y - yAppui) < seuilGlisse) return
            selectionArmee = true
        }
        relancerDefilementSelection(event, event.y)
    }

    /** Retient [mouvement] pour le rejeu, et règle la vitesse sur [y], hauteur du doigt dans le champ. */
    private fun relancerDefilementSelection(mouvement: MotionEvent, y: Float) {
        dernierMouvement?.recycle()
        dernierMouvement = MotionEvent.obtainNoHistory(mouvement)
        val densite = resources.displayMetrics.density
        vitesseSelection = vitesseDefilementBord(
            y = y,
            haut = 0f,
            bas = height.toFloat(),
            bande = BANDE_DEFILEMENT_SELECTION_DP * densite,
            vitesseMax = VITESSE_DEFILEMENT_SELECTION_DP_S * densite,
        )
        if (vitesseSelection != 0f && !defilementLance) {
            defilementLance = true
            resteDefilement = 0f
            instantPrecedent = SystemClock.uptimeMillis()
            postOnAnimation(pasDefilementSelection)
        }
    }

    /** Rejoue le dernier mouvement à qui tient la sélection, pour qu'il la recalcule. */
    private fun rejouer(mouvement: MotionEvent) {
        val poignee = poigneeTenue
        if (poignee == null) {
            super.onTouchEvent(mouvement)
            return
        }
        rejeuPoignee = true
        try {
            poignee.dispatchTouchEvent(mouvement)
        } finally {
            rejeuPoignee = false
        }
    }

    // --- Les poignées ---------------------------------------------------------
    //
    // Une poignée de sélection est une vue d'`Editor` posée dans une fenêtre à
    // elle (`PopupWindow`) : son toucher n'arrive jamais au champ. Depuis
    // Android 10, `WindowInspector` liste les fenêtres de l'application ; on y
    // retrouve la poignée et on lui pose un écouteur qui observe sans rien
    // consommer. Le reste est le même mécanisme que pour le doigt : défiler,
    // puis rejouer à la poignée son dernier mouvement. Elle calcule la
    // sélection depuis les coordonnées d'écran du doigt (`getRawX`, code
    // d'`Editor`, Android 13) : rejouée après un pas, elle sélectionne le texte
    // qui vient de passer sous le doigt.
    //
    // On la reconnaît au nom de sa classe, `Editor$SelectionHandleView` : rien
    // de public ne la désigne. Si une version d'Android le change, on ne la
    // trouve plus, et la poignée retrouve le comportement natif — rien ne casse.

    private var poigneeTenue: View? = null
    private var rejeuPoignee = false
    private val poigneesEcoutees = java.util.WeakHashMap<View, Unit>()
    private val positionChamp = IntArray(2)

    // N'observe que : renvoie toujours faux, la poignée garde son traitement.
    @SuppressLint("ClickableViewAccessibility")
    private val ecouteurPoignee = View.OnTouchListener { poignee, event ->
        if (!rejeuPoignee) suivrePoignee(poignee, event)
        false
    }

    private var essaisRecherchePoignees = 0

    /**
     * `Editor` montre ses poignées un moment après la sélection, et ce moment
     * varie : on cherche jusqu'à les avoir toutes deux, en quelques essais.
     */
    private val chercherPoignees: Runnable = object : Runnable {
        override fun run() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !hasSelection()) return
            val trouvees = brancherPoignees()
            if (trouvees > 0) TracePoignees.trouvees = true
            if (trouvees >= 2) return
            if (--essaisRecherchePoignees <= 0) {
                TracePoignees.signalerSiJamaisTrouvees()
                return
            }
            postDelayed(this, DELAI_RECHERCHE_POIGNEES_MS)
        }
    }

    /** Pose l'écouteur sur les poignées visibles ; renvoie combien sont écoutées. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun brancherPoignees(): Int {
        var ecoutees = 0
        for (racine in WindowInspector.getGlobalWindowViews()) {
            if (racine === rootView) continue
            pourChaqueVue(racine) { vue ->
                if (vue.javaClass.name.endsWith(CLASSE_POIGNEE)) {
                    if (vue !in poigneesEcoutees) {
                        vue.setOnTouchListener(ecouteurPoignee)
                        poigneesEcoutees[vue] = Unit
                    }
                    ecoutees++
                }
            }
        }
        return ecoutees
    }

    /**
     * Trace de diagnostic quand le mécanisme des poignées ne s'accroche plus.
     *
     * Les poignées sont reconnues au nom d'une classe interne d'Android : si
     * une version ou un constructeur la renomme, on ne les trouve plus et le
     * défilement pendant qu'on tire une poignée cesse sans bruit. Une seule
     * ligne par lancement de l'application, et seulement si aucune poignée n'a
     * été trouvée depuis : une sélection posée sans poignée (au clavier, par
     * exemple) ne doit pas la déclencher quand le mécanisme fonctionne.
     */
    private object TracePoignees {
        @Volatile var trouvees = false
        @Volatile private var signalee = false

        fun signalerSiJamaisTrouvees() {
            if (trouvees || signalee) return
            signalee = true
            Log.w(
                TAG_EDITEUR,
                "poignées de sélection introuvables après $ESSAIS_RECHERCHE_POIGNEES essais " + // i18n-ok : trace de diagnostic
                    "(Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL})", // i18n-ok : trace de diagnostic
            )
        }
    }

    private fun pourChaqueVue(vue: View, action: (View) -> Unit) {
        action(vue)
        if (vue is android.view.ViewGroup) {
            for (i in 0 until vue.childCount) pourChaqueVue(vue.getChildAt(i), action)
        }
    }

    private fun suivrePoignee(poignee: View, event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                arreterDefilementSelection()
                // Le champ peut en avoir d'autres à l'écran : n'agir que pour
                // une poignée tenue pendant que celui-ci a une sélection.
                poigneeTenue = if (hasSelection() && isFocused) poignee else null
            }
            MotionEvent.ACTION_MOVE -> if (poigneeTenue === poignee) {
                getLocationOnScreen(positionChamp)
                relancerDefilementSelection(event, event.rawY - positionChamp[1])
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                poigneeTenue = null
                arreterDefilementSelection()
            }
        }
    }

    private fun bornesSelection(): Long =
        (selectionStart.toLong() shl 32) or (selectionEnd.toLong() and 0xFFFFFFFFL)

    private fun arreterDefilementSelection() {
        selectionAuDoigt = false
        vitesseSelection = 0f
        defilementLance = false
        removeCallbacks(pasDefilementSelection)
        dernierMouvement?.recycle()
        dernierMouvement = null
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(chercherPoignees)
        poigneeTenue = null
        removeCallbacks(deciderSelection)
        poserRetenu?.recycle()
        poserRetenu = null
        mouvementsRetenus.forEach { it.recycle() }
        mouvementsRetenus.clear()
        arreterDefilementSelection()
        super.onDetachedFromWindow()
    }

    override fun getAutofillType(): Int =
        if (saisieAutomatique) super.getAutofillType() else AUTOFILL_TYPE_NONE
}

/** Ce que [ChampEditeur.bringPointIntoView] fait d'une demande de suivi du curseur. */
internal enum class SuiviCurseur {
    /** Aucun droit en cours : un dessin qui ne concerne pas le curseur. */
    REFUSER,

    /** Droit accordé, mise en page en attente : `TextView` note la cible, le droit reste acquis. */
    DIFFERER,

    /** Droit accordé, mise en page à jour : le recadrage a lieu et consomme le droit. */
    SUIVRE,
}

/**
 * Règle du suivi du curseur, isolée pour se tester sans appareil.
 *
 * Après une frappe qui change la hauteur du texte — une nouvelle ligne —,
 * `TextView.updateAfterEdit` demande une mise en page puis appelle
 * `bringPointIntoView` : celui-ci ne peut alors que **différer** (`mDeferScroll`)
 * et rend faux. Le vrai recadrage vient plus tard, du `onPreDraw` ; c'est lui qui
 * doit consommer le droit, jamais l'appel différé. Lu dans les sources d'Android
 * 15 (`TextView.bringPointIntoView`, `checkForResize`, `onLayout`).
 */
internal fun suiviCurseur(autorise: Boolean, miseEnPageEnAttente: Boolean): SuiviCurseur = when {
    !autorise -> SuiviCurseur.REFUSER
    miseEnPageEnAttente -> SuiviCurseur.DIFFERER
    else -> SuiviCurseur.SUIVRE
}

/**
 * Marge basse que `TextView` lit, pour dessiner comme pour défiler.
 *
 * Rognée à [rognage] pendant le dessin ([dessin]), pour que le texte descende
 * jusqu'à la barre de mise en forme pendant le défilement (2f71447). Entière
 * partout ailleurs : recadrage sur le curseur, glissé du doigt et défilement
 * rapide s'arrêtent tous au même bas de note, sous l'aération voulue de 48 dp.
 */
internal fun margeBasseLue(reelle: Int, rognage: Int, dessin: Boolean): Int =
    if (dessin) minOf(reelle, rognage) else reelle

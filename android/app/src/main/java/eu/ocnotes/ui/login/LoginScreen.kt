package eu.ocnotes.ui.login

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import eu.ocnotes.R
import eu.ocnotes.appContainer
import eu.ocnotes.data.MAX_NOM_LOCAL
import eu.ocnotes.data.nomLocalParDefaut
import eu.ocnotes.ui.common.Texte
import eu.ocnotes.ui.common.resoudre
import androidx.compose.ui.platform.LocalContext

/**
 * Écran de connexion : URL du serveur, nom d'utilisateur, App Token.
 *
 * Le texte d'aide sur les App Tokens n'est pas décoratif : personne ne devine
 * qu'il faut créer un jeton dédié plutôt que de saisir son mot de passe, et
 * c'est le premier point de blocage d'une application auto-hébergée.
 */
@Composable
fun LoginScreen(
    onConnecte: (SuiteConnexion) -> Unit,
    onOuvrirComptes: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Message posé par le démarrage : token refusé, ou serveur injoignable au
     * lancement. Il s'efface dès que l'utilisateur tente une connexion.
     */
    messageInitial: Texte? = null,
    viewModel: LoginViewModel = viewModel(
        factory = LoginViewModel.factory(LocalContext.current.appContainer),
    ),
) {
    val etat by viewModel.uiState.collectAsStateWithLifecycle()
    var nommageLocalOuvert by remember { mutableStateOf(false) }

    if (nommageLocalOuvert) {
        NommageLocalDialog(
            onValider = { nom ->
                nommageLocalOuvert = false
                viewModel.continuerEnLocal(nom)
            },
            onAnnuler = { nommageLocalOuvert = false },
        )
    }
    val oidcLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result -> viewModel.terminerConnexionOidc(result.data) }

    LaunchedEffect(viewModel) {
        viewModel.ouvrirNavigateurOidc.collect { intent -> oidcLauncher.launch(intent) }
    }

    LaunchedEffect(etat.suite) {
        etat.suite?.let {
            viewModel.suiteConsommee()
            onConnecte(it)
        }
    }

    etat.confirmationIdp?.let { confirmation ->
        ConfirmationIdpDialog(
            confirmation = confirmation,
            onContinuer = viewModel::confirmerIdp,
            onAnnuler = viewModel::annulerIdp,
        )
    }

    var tokenVisible by remember { mutableStateOf(false) }
    val serverFocusRequester = remember { FocusRequester() }

    LaunchedEffect(etat.erreurAdresse) {
        if (etat.erreurAdresse) serverFocusRequester.requestFocus()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(24.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
            )
            IconButton(onClick = onOuvrirComptes) {
                Icon(
                    Icons.Default.Menu,
                    contentDescription = stringResource(R.string.menu_ouvrir_comptes),
                )
            }
        }
        Text(
            text = stringResource(R.string.login_accroche),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = etat.serverUrl,
            onValueChange = viewModel::onServerUrlChange,
            label = { Text(stringResource(R.string.login_serveur_label)) },
            placeholder = { Text(stringResource(R.string.login_serveur_exemple)) },
            singleLine = true,
            enabled = !etat.enCours,
            isError = etat.erreurAdresse,
            supportingText = {
                if (etat.erreurAdresse) {
                    Text(stringResource(R.string.err_url_serveur_manquante))
                }
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(serverFocusRequester),
        )

        // Juste sous l'adresse : c'est la seule donnée dont la connexion par
        // navigateur a besoin. Grisé tant que l'adresse est vide.
        if (etat.configurationChargee) {
            OutlinedButton(
                onClick = viewModel::connecterAvecNavigateur,
                enabled = etat.peutOuvrirNavigateur,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.login_oidc_connecter))
            }
            Text(
                text = stringResource(R.string.login_oidc_aide),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        OutlinedTextField(
            value = etat.username,
            onValueChange = viewModel::onUsernameChange,
            label = { Text(stringResource(R.string.login_utilisateur_label)) },
            singleLine = true,
            enabled = !etat.enCours,
            // Une erreur d'authentification vise les identifiants : on marque
            // les deux champs concernés plutôt que d'afficher un message seul.
            isError = etat.erreurEstAuth,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Next,
            ),
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = etat.appToken,
            onValueChange = viewModel::onAppTokenChange,
            label = { Text(stringResource(R.string.login_token_label)) },
            singleLine = true,
            enabled = !etat.enCours,
            isError = etat.erreurEstAuth,
            visualTransformation = if (tokenVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            trailingIcon = {
                IconButton(onClick = { tokenVisible = !tokenVisible }) {
                    Icon(
                        imageVector = if (tokenVisible) {
                            Icons.Default.VisibilityOff
                        } else {
                            Icons.Default.Visibility
                        },
                        contentDescription = stringResource(
                            if (tokenVisible) {
                                R.string.login_token_masquer
                            } else {
                                R.string.login_token_afficher
                            },
                        ),
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )

        AideAppToken()

        (etat.erreur ?: messageInitial.takeIf { !etat.enCours })?.resoudre()?.let { message ->
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        Button(
            onClick = viewModel::connecter,
            enabled = etat.peutValider,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (etat.enCours) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    modifier = Modifier.height(18.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                // Un échec réseau ne demande aucune correction : le libellé
                // invite à réessayer, pas à recommencer la saisie.
                Text(
                    stringResource(
                        if (etat.erreur != null && !etat.erreurEstAuth) {
                            R.string.login_reessayer
                        } else {
                            R.string.login_connecter
                        },
                    ),
                )
            }
        }

        if (etat.configurationChargee && !etat.serveurEnregistre) {
            OutlinedButton(
                // Création d'un profil local : on demande d'abord son nom.
                // « Rester en mode local » ne crée rien, il repart tout de suite.
                onClick = {
                    if (etat.depuisModeLocal) viewModel.continuerEnLocal() else nommageLocalOuvert = true
                },
                enabled = !etat.enCours,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(
                        if (etat.depuisModeLocal) {
                            R.string.login_rester_local
                        } else {
                            R.string.login_continuer_local
                        },
                    ),
                )
            }

            Text(
                text = stringResource(
                    if (etat.depuisModeLocal) {
                        R.string.login_rester_local_aide
                    } else {
                        R.string.login_continuer_local_aide
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Le serveur envoie s'identifier sur un autre hôte.
 *
 * Cas légitime avec un Keycloak ou un Authentik séparé, mais c'est aussi la
 * forme d'un détournement : un serveur malveillant qui renvoie vers le vrai
 * IdP de l'organisation reçoit ensuite l'access token. Les hôtes sont affichés
 * tels quels, un par ligne, pour qu'on puisse les reconnaître.
 */
/**
 * Nom du profil local qu'on s'apprête à créer.
 *
 * Le champ est facultatif : vide, le profil reçoit le nom proposé en
 * indication, « Notes locales » ou le premier « Notes locales N » libre. Sans
 * cela, tous les profils locaux s'appelaient pareil dans le tiroir et dans
 * « Copier vers un autre compte ».
 */
@Composable
private fun NommageLocalDialog(
    onValider: (String) -> Unit,
    onAnnuler: () -> Unit,
) {
    val container = LocalContext.current.appContainer
    val comptes by container.accountRegistry.state.collectAsStateWithLifecycle()
    val base = stringResource(R.string.compte_local)
    // Les autres profils locaux uniquement : le profil actif est encore vierge.
    val propose = nomLocalParDefaut(
        base,
        comptes.accounts
            .filter { it.kind == "local" && it.id != comptes.active.id }
            .map { it.displayName },
    )
    var nom by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onAnnuler,
        title = { Text(stringResource(R.string.login_local_nom_titre)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.login_local_nom_aide),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = nom,
                    onValueChange = { nom = it.take(MAX_NOM_LOCAL) },
                    label = { Text(stringResource(R.string.compte_nom_label)) },
                    placeholder = { Text(propose) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onValider(nom.trim().ifEmpty { propose }) }) {
                Text(stringResource(R.string.action_creer))
            }
        },
        dismissButton = {
            TextButton(onClick = onAnnuler) { Text(stringResource(R.string.action_annuler)) }
        },
    )
}

@Composable
private fun ConfirmationIdpDialog(
    confirmation: ConfirmationIdp,
    onContinuer: () -> Unit,
    onAnnuler: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onAnnuler,
        title = { Text(stringResource(R.string.login_idp_titre)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.login_idp_intro, confirmation.hoteServeur))
                confirmation.hotesIdp.forEach { hote ->
                    Text(
                        text = hote,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = stringResource(R.string.login_idp_avertissement, confirmation.hoteServeur),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onContinuer) { Text(stringResource(R.string.login_idp_continuer)) }
        },
        dismissButton = {
            TextButton(onClick = onAnnuler) { Text(stringResource(R.string.action_annuler)) }
        },
    )
}

/**
 * Où trouver un App Token.
 *
 * Formulé comme un chemin de menu exact, pas comme un principe : c'est ce dont
 * on a besoin quand on a l'écran d'OpenCloud sous les yeux.
 */
@Composable
private fun AideAppToken(modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.login_aide_titre),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = stringResource(R.string.login_aide_chemin),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.login_aide_revocation),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

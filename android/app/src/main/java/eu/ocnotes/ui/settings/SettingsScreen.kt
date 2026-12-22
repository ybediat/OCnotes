package eu.ocnotes.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.pluralStringResource
import eu.ocnotes.data.ConflictDto
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import eu.ocnotes.R
import eu.ocnotes.appContainer
import eu.ocnotes.data.AppStateDto
import eu.ocnotes.data.AuthMode
import eu.ocnotes.data.PoliceInterface
import eu.ocnotes.ui.common.Bandeau
import eu.ocnotes.ui.common.BoutonDangereux
import eu.ocnotes.ui.common.resoudre
import eu.ocnotes.ui.theme.familleDePolice
import android.text.format.Formatter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private object QuotaCache {
    const val MO_50 = 50L * 1024 * 1024
    const val MO_250 = 250L * 1024 * 1024
    const val GO_1 = 1024L * 1024 * 1024
    const val GO_5 = 5L * 1024 * 1024 * 1024
    val choix = listOf(MO_50, MO_250, GO_1, GO_5, 0L)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onRetour: () -> Unit,
    onDeconnecte: () -> Unit,
    onConnecterServeur: () -> Unit,
    onAjouterCompteServeur: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = viewModel(
        factory = SettingsViewModel.factory(LocalContext.current.appContainer),
    ),
) {
    val etat by viewModel.uiState.collectAsStateWithLifecycle()
    var confirmation by remember { mutableStateOf(false) }
    var choixQuota by remember { mutableStateOf(false) }
    var choixConnexion by remember { mutableStateOf(false) }
    var choixPolice by remember { mutableStateOf(false) }
    val context = LocalContext.current

    // Aucune permission de stockage : le sélecteur de documents donne l'accès à
    // l'emplacement choisi, et à lui seul. Un retour nul est une annulation.
    val choisirArchive = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> uri?.let(viewModel::exporterArchive) }

    LaunchedEffect(etat.deconnecte) {
        if (etat.deconnecte) onDeconnecte()
    }

    if (choixConnexion) {
        AlertDialog(
            onDismissRequest = { choixConnexion = false },
            title = { Text(stringResource(R.string.reglages_local_connecter_titre)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.reglages_local_connecter_cote_explication))
                    Text(stringResource(R.string.reglages_local_connecter_convertir_explication))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    choixConnexion = false
                    onAjouterCompteServeur()
                }) {
                    Text(stringResource(R.string.reglages_local_connecter_cote))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    choixConnexion = false
                    onConnecterServeur()
                }) {
                    Text(stringResource(R.string.reglages_local_connecter_convertir))
                }
            },
        )
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.menu_reglages)) },
                navigationIcon = {
                    IconButton(onClick = onRetour) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_retour),
                        )
                    }
                },
            )
        },
    ) { paddings ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddings)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Une valeur absente s'affiche en tiret plutôt qu'en vide :
            // la ligne garde sa place, et l'absence se voit.
            val absent = stringResource(R.string.commun_valeur_vide)
            // Le registre garde le dernier nom connu du compte actif, même
            // quand le cœur ne l'a pas encore relu sur le serveur.
            val compteActif by LocalContext.current.appContainer.accountRegistry.state
                .collectAsStateWithLifecycle()

            if (etat.modeLocal) {
                Text(
                    text = stringResource(R.string.reglages_local_titre),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.reglages_local_explication),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = { choixConnexion = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.reglages_local_connecter))
                }
            } else {
                Text(
                    text = stringResource(R.string.reglages_compte),
                    style = MaterialTheme.typography.titleSmall,
                )
                Ligne(
                    libelle = stringResource(R.string.reglages_serveur),
                    valeur = etat.etat.serverUrl.ifBlank { absent },
                )
                Ligne(
                    libelle = stringResource(R.string.reglages_utilisateur),
                    // Le nom lisible, comme le tiroir, et non `username` : en
                    // OIDC c'est le subject, l'identifiant opaque du serveur.
                    valeur = nomUtilisateurAffiche(
                        etat.etat,
                        compteActif.active.displayName,
                    ).ifBlank { absent },
                )

                if (!etat.tokenValide) {
                    Text(
                        text = stringResource(R.string.reglages_token_non_confirme),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                HorizontalDivider(Modifier.padding(vertical = 8.dp))

                Text(
                    text = stringResource(R.string.reglages_espace_titre),
                    style = MaterialTheme.typography.titleSmall,
                )
                Ligne(
                    libelle = stringResource(R.string.reglages_espace),
                    valeur = etat.etat.driveName.ifBlank { absent },
                )
                Ligne(
                    libelle = stringResource(R.string.reglages_dossier),
                    valeur = etat.etat.root.ifBlank {
                        stringResource(R.string.reglages_racine_espace)
                    },
                )
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.reglages_apparence_titre),
                style = MaterialTheme.typography.titleSmall,
            )
            OptionChoix(
                titre = stringResource(R.string.reglages_police_titre),
                valeur = libellePolice(etat.policeInterface),
                onClick = { choixPolice = true },
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(R.string.reglages_edition_titre),
                style = MaterialTheme.typography.titleSmall,
            )
            OptionBascule(
                titre = stringResource(R.string.reglages_edition_visuelle_titre),
                detail = stringResource(R.string.reglages_edition_visuelle_explication),
                actif = etat.editionVisuelle,
                onChangement = viewModel::definirEditionVisuelle,
            )
            OptionBascule(
                titre = stringResource(R.string.reglages_garder_ecran_lecture_titre),
                detail = stringResource(R.string.reglages_garder_ecran_lecture_explication),
                actif = etat.garderEcranAllumeLecture,
                onChangement = viewModel::definirGarderEcranAllumeLecture,
            )
            OptionBascule(
                titre = stringResource(R.string.reglages_garder_ecran_edition_titre),
                detail = stringResource(R.string.reglages_garder_ecran_edition_explication),
                actif = etat.garderEcranAllumeEdition,
                onChangement = viewModel::definirGarderEcranAllumeEdition,
            )
            OptionBascule(
                titre = stringResource(R.string.reglages_saisie_automatique_titre),
                detail = stringResource(R.string.reglages_saisie_automatique_explication),
                actif = etat.saisieAutomatiqueEdition,
                onChangement = viewModel::definirSaisieAutomatiqueEdition,
            )

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            if (!etat.modeLocal) {
                Text(
                    text = stringResource(R.string.reglages_sync_titre),
                    style = MaterialTheme.typography.titleSmall,
                )
                Ligne(
                    libelle = stringResource(R.string.reglages_en_attente),
                    valeur = if (etat.enAttente == 0) {
                        stringResource(R.string.reglages_aucune)
                    } else {
                        etat.enAttente.toString()
                    },
                )
                Text(
                    text = stringResource(R.string.reglages_sync_explication),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Button(
                    onClick = viewModel::synchroniser,
                    enabled = !etat.syncEnCours,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (etat.syncEnCours) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.padding(end = 8.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Text(stringResource(R.string.reglages_sync_en_cours))
                    } else {
                        Icon(Icons.Default.Sync, null, Modifier.padding(end = 8.dp))
                        Text(stringResource(R.string.reglages_sync_maintenant))
                    }
                }

                if (etat.conflits.isNotEmpty()) {
                    OutlinedButton(
                        onClick = viewModel::ouvrirConflits,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.reglages_conflits_ouvrir, etat.conflits.size))
                    }
                }
            }

            etat.resume?.let { texte ->
                Bandeau(
                    texte = texte.resoudre(),
                    couleurFond = if (etat.resumePartiel) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    couleurTexte = if (etat.resumePartiel) {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                )
            }

            etat.erreur?.let { message ->
                Text(message.resoudre(), color = MaterialTheme.colorScheme.error)
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            Text(
                text = stringResource(
                    if (etat.modeLocal) {
                        R.string.reglages_stockage_local_titre
                    } else {
                        R.string.reglages_cache_titre
                    },
                ),
                style = MaterialTheme.typography.titleSmall,
            )
            Ligne(
                libelle = stringResource(R.string.reglages_cache_quota),
                valeur = libelleQuota(etat.cache.quota),
            )
            Ligne(
                libelle = stringResource(R.string.reglages_cache_utilisation),
                valeur = stringResource(
                    if (etat.modeLocal) {
                        R.string.reglages_stockage_local_usage
                    } else {
                        R.string.reglages_cache_usage
                    },
                    Formatter.formatShortFileSize(context, etat.cache.usage),
                    libelleQuota(etat.cache.quota),
                ),
            )
            Text(
                text = stringResource(
                    if (etat.modeLocal) {
                        R.string.reglages_cache_explication_locale
                    } else {
                        R.string.reglages_cache_explication
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = { choixQuota = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.reglages_cache_modifier_quota))
            }
            if (etat.modeLocal) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(
                    text = stringResource(R.string.reglages_export_titre),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(R.string.reglages_export_explication),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    // Date ISO : aucun texte à traduire dans le nom proposé.
                    onClick = { choisirArchive.launch("OCnotes-${LocalDate.now()}.zip") }, // i18n-ok
                    enabled = !etat.exportEnCours,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (etat.exportEnCours) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                    }
                    Text(stringResource(R.string.reglages_export_bouton))
                }
            }
            // Visible aussi depuis un profil serveur dès qu'un profil local existe :
            // un refus ou un dépassement de quota les concerne tous.
            etat.sauvegarde?.takeIf { etat.modeLocal || it.profilsLocaux > 0 }?.let { sauvegarde ->
                if (!etat.modeLocal) HorizontalDivider(Modifier.padding(vertical = 8.dp))
                // Sauvegarde Android des profils locaux : taille face au
                // quota du transport, date du dernier envoi, et
                // avertissement quand elle est refusée ou près de l'être.
                Text(
                    text = stringResource(
                        R.string.reglages_sauvegarde_android,
                        Formatter.formatShortFileSize(context, sauvegarde.octets),
                        Formatter.formatShortFileSize(context, sauvegarde.quota),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Sans cette ligne, une sauvegarde coupée dans le téléphone
                // et une sauvegarde qui tourne ont le même aspect.
                val envoiLe = sauvegarde.dernierEnvoiLe
                Text(
                    text = if (envoiLe != null) {
                        stringResource(R.string.reglages_sauvegarde_dernier_envoi, dateCourte(envoiLe))
                    } else {
                        stringResource(R.string.reglages_sauvegarde_aucun_envoi)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (sauvegarde.avertir) {
                    val nonChiffreeLe = sauvegarde.nonChiffreeLe
                    val depasseLe = sauvegarde.quotaDepasseLe
                    Text(
                        text = when {
                            nonChiffreeLe != null -> stringResource(
                                R.string.reglages_sauvegarde_non_chiffree,
                                dateCourte(nonChiffreeLe),
                            )
                            depasseLe != null -> stringResource(
                                R.string.reglages_sauvegarde_quota_depasse,
                                dateCourte(depasseLe),
                            )
                            else -> stringResource(R.string.reglages_sauvegarde_proche_quota)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (!etat.modeLocal) {
                OutlinedButton(
                    onClick = viewModel::libererEspace,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.reglages_cache_liberer))
                }
                etat.liberes?.let { octets ->
                    Text(
                        text = if (octets > 0) {
                            stringResource(
                                R.string.reglages_cache_libere,
                                Formatter.formatShortFileSize(context, octets),
                            )
                        } else {
                            stringResource(R.string.reglages_cache_rien_a_liberer)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            if (!etat.modeLocal) {
                OutlinedButton(
                    onClick = viewModel::preparerModeLocal,
                    enabled = !etat.preparationModeLocal && !etat.rapatriementEnCours,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (etat.preparationModeLocal) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                    }
                    Text(stringResource(R.string.reglages_local_utiliser))
                }
                Text(
                    text = stringResource(R.string.reglages_local_utiliser_explication),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            BoutonDangereux(
                texte = stringResource(
                    if (etat.modeLocal) {
                        R.string.reglages_local_effacer
                    } else {
                        R.string.reglages_deconnexion
                    },
                ),
                onClick = { confirmation = true },
                modifier = Modifier.fillMaxWidth(),
            )

            Text(
                text = stringResource(
                    if (etat.modeLocal) {
                        R.string.reglages_local_effacer_explication
                    } else {
                        R.string.reglages_deconnexion_explication
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (choixPolice) {
        DialogueChoixRadio(
            titre = stringResource(R.string.reglages_police_choix_titre),
            options = PoliceInterface.entries,
            selectionne = { it == etat.policeInterface },
            libelle = { libellePolice(it) },
            style = { MaterialTheme.typography.bodyLarge.copy(fontFamily = familleDePolice(it)) },
            onChoisi = {
                choixPolice = false
                viewModel.definirPoliceInterface(it)
            },
            onFermer = { choixPolice = false },
        )
    }

    if (choixQuota) {
        DialogueChoixRadio(
            titre = stringResource(R.string.reglages_cache_choix_titre),
            options = QuotaCache.choix,
            selectionne = { it == etat.cache.quota },
            libelle = { libelleQuota(it) },
            onChoisi = {
                choixQuota = false
                viewModel.definirQuotaCache(it)
            },
            onFermer = { choixQuota = false },
        )
    }

    if (confirmation) {
        // Des modifications jamais envoyées : la déconnexion est ici le seul
        // geste qui détruise du travail. Elle exige un acquiescement explicite,
        // et la sortie sûre — synchroniser — est offerte dans le même dialogue.
        val perte = !etat.modeLocal && etat.enAttente > 0
        // En mode local, toute la bibliothèque est l'enjeu : ces notes n'ont de
        // copie nulle part. Même verrou, même case.
        val verrou = perte || etat.modeLocal
        var compris by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { confirmation = false },
            title = {
                Text(
                    stringResource(
                        if (etat.modeLocal) {
                            R.string.reglages_local_effacer_titre
                        } else if (perte) {
                            R.string.reglages_deconnexion_perte_titre
                        } else {
                            R.string.reglages_deconnexion_titre
                        },
                    ),
                )
            },
            text = {
                if (verrou) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (perte) {
                            Text(
                                pluralStringResource(
                                    R.plurals.reglages_deconnexion_attente,
                                    etat.enAttente,
                                    etat.enAttente,
                                ),
                            )
                            OutlinedButton(
                                onClick = {
                                    confirmation = false
                                    viewModel.synchroniser()
                                },
                                enabled = !etat.syncEnCours,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.reglages_sync_maintenant))
                            }
                        } else {
                            Text(stringResource(R.string.reglages_local_effacer_confirmation))
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.toggleable(
                                value = compris,
                                role = Role.Checkbox,
                                onValueChange = { compris = it },
                            ),
                        ) {
                            Checkbox(checked = compris, onCheckedChange = null)
                            Text(
                                text = stringResource(
                                    if (perte) {
                                        R.string.reglages_deconnexion_perte_case
                                    } else {
                                        R.string.reglages_local_effacer_case
                                    },
                                ),
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                } else {
                    Text(
                        if (etat.modeLocal) {
                            stringResource(R.string.reglages_local_effacer_confirmation)
                        } else {
                            stringResource(R.string.reglages_deconnexion_confirmation)
                        },
                    )
                }
            },
            confirmButton = {
                BoutonDangereux(
                    texte = stringResource(
                        if (etat.modeLocal) {
                            R.string.reglages_local_effacer
                        } else if (perte) {
                            R.string.reglages_deconnexion_perte_confirmer
                        } else {
                            R.string.reglages_deconnexion
                        },
                    ),
                    onClick = {
                        confirmation = false
                        viewModel.deconnecter()
                    },
                    enabled = !verrou || compris,
                )
            },
            dismissButton = {
                TextButton(onClick = { confirmation = false }) {
                    Text(stringResource(R.string.action_annuler))
                }
            },
        )
    }

    etat.planModeLocal?.let { plan ->
        AlertDialog(
            onDismissRequest = viewModel::fermerPlanModeLocal,
            title = { Text(stringResource(R.string.reglages_local_plan_titre)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(
                            R.string.reglages_local_plan,
                            plan.total,
                            plan.missing,
                            Formatter.formatShortFileSize(context, plan.bytes),
                        ),
                    )
                    if (plan.pending > 0) {
                        Text(
                            pluralStringResource(
                                R.plurals.reglages_local_plan_attente,
                                plan.pending,
                                plan.pending,
                            ),
                        )
                    }
                    if (plan.overQuota) {
                        Text(
                            text = stringResource(
                                R.string.reglages_local_plan_quota,
                                Formatter.formatShortFileSize(context, plan.required),
                                Formatter.formatShortFileSize(context, plan.quota),
                            ),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = viewModel::activerModeLocal,
                    enabled = !plan.overQuota,
                ) {
                    Text(stringResource(R.string.reglages_local_rapatrier))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::fermerPlanModeLocal) {
                    Text(stringResource(R.string.action_annuler))
                }
            },
        )
    }

    if (etat.rapatriementEnCours) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.reglages_local_rapatriement_titre)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator()
                    Text(
                        stringResource(
                            R.string.reglages_local_rapatriement_progression,
                            etat.rapatriementTotal - etat.rapatriementRestant,
                            etat.rapatriementTotal,
                        ),
                    )
                }
            },
            confirmButton = {},
        )
    }

    if (etat.confirmationAbandon > 0) {
        AlertDialog(
            onDismissRequest = viewModel::annulerAbandon,
            title = { Text(stringResource(R.string.reglages_local_indisponibles_titre)) },
            text = {
                Text(
                    pluralStringResource(
                        R.plurals.reglages_local_indisponibles,
                        etat.confirmationAbandon,
                        etat.confirmationAbandon,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::confirmerAbandon) {
                    Text(stringResource(R.string.reglages_local_continuer))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::annulerAbandon) {
                    Text(stringResource(R.string.action_annuler))
                }
            },
        )
    }

    // Un conflit est le seul événement de synchronisation qui mérite qu'on
    // interrompe l'utilisateur : sa version a été mise de côté, il doit savoir
    // où la retrouver.
    if (etat.dialogueConflits && etat.conflits.isNotEmpty()) {
        val conflit = etat.conflits.first()
        val resolutionEnCours = etat.conflitEnResolution == conflit.id
        AlertDialog(
            onDismissRequest = viewModel::fermerConflits,
            title = { Text(stringResource(R.string.reglages_conflits_titre)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.reglages_conflits_explication))
                    Text(
                        text = ligneConflit(conflit),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (etat.conflits.size > 1) {
                        Text(
                            text = stringResource(R.string.reglages_conflits_reste, etat.conflits.size - 1),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.resoudreConflit(conflit, "server") },
                    enabled = !resolutionEnCours,
                ) {
                    Text(stringResource(R.string.reglages_conflits_garder_serveur))
                }
            },
            dismissButton = {
                Column {
                    if (conflit.copyPath.isNotBlank()) {
                        TextButton(
                            onClick = { viewModel.resoudreConflit(conflit, "local") },
                            enabled = !resolutionEnCours,
                        ) {
                            Text(stringResource(R.string.reglages_conflits_garder_local))
                        }
                    }
                    TextButton(
                        onClick = { viewModel.resoudreConflit(conflit, "both") },
                        enabled = !resolutionEnCours,
                    ) {
                        Text(stringResource(R.string.reglages_conflits_garder_deux))
                    }
                    TextButton(onClick = viewModel::fermerConflits, enabled = !resolutionEnCours) {
                        Text(stringResource(R.string.action_annuler))
                    }
                }
            },
        )
    }
}

@Composable
private fun libelleQuota(quota: Long): String = when (quota) {
    QuotaCache.MO_50 -> stringResource(R.string.reglages_cache_50_mo)
    QuotaCache.MO_250 -> stringResource(R.string.reglages_cache_250_mo)
    QuotaCache.GO_1 -> stringResource(R.string.reglages_cache_1_go)
    QuotaCache.GO_5 -> stringResource(R.string.reglages_cache_5_go)
    else -> stringResource(R.string.reglages_cache_illimite)
}

@Composable
private fun libellePolice(police: PoliceInterface): String = when (police) {
    PoliceInterface.LEXEND -> stringResource(R.string.reglages_police_lexend)
    PoliceInterface.OPENDYSLEXIC -> stringResource(R.string.reglages_police_opendyslexic)
    PoliceInterface.SYSTEME -> stringResource(R.string.reglages_police_systeme)
}

@Composable
private fun ligneConflit(conflit: ConflictDto): String = when (conflit.operation) {
    "delete" -> stringResource(R.string.reglages_conflits_suppression, conflit.path.substringAfterLast('/'))
    "move" -> stringResource(R.string.reglages_conflits_deplacement, conflit.copyPath.substringAfterLast('/'))
    else -> stringResource(R.string.reglages_conflits_ligne, conflit.copyPath.substringAfterLast('/'))
}

@Composable
private fun Ligne(libelle: String, valeur: String) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column {
            Text(
                text = libelle,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(text = valeur, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/** Dialogue à choix unique, partagé par la police et le quota de cache. */
@Composable
private fun <T> DialogueChoixRadio(
    titre: String,
    options: List<T>,
    selectionne: (T) -> Boolean,
    libelle: @Composable (T) -> String,
    style: @Composable (T) -> TextStyle = { MaterialTheme.typography.bodyLarge },
    onChoisi: (T) -> Unit,
    onFermer: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onFermer,
        title = { Text(titre) },
        text = {
            Column {
                options.forEach { option ->
                    TextButton(
                        onClick = { onChoisi(option) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        RadioButton(selected = selectionne(option), onClick = null)
                        Text(
                            text = libelle(option),
                            modifier = Modifier.padding(start = 8.dp),
                            style = style(option),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onFermer) {
                Text(stringResource(R.string.action_annuler))
            }
        },
    )
}

@Composable
private fun OptionChoix(
    titre: String,
    valeur: String,
    onClick: () -> Unit,
) {
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(vertical = 8.dp)) {
            Text(titre, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = valeur,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun OptionBascule(
    titre: String,
    detail: String,
    actif: Boolean,
    onChangement: (Boolean) -> Unit,
) {
    Surface(
        onClick = { onChangement(!actif) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(titre, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = actif,
                onCheckedChange = null,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

/**
 * Date courte dans le format de la langue affichée. La locale vient de la
 * composition et non de `Locale.getDefault()` : un changement de langue doit
 * redessiner l'écran.
 */
@Composable
private fun dateCourte(millis: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()
        .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale))
}

/**
 * Nom de l'utilisateur montré dans les réglages, dans cet ordre :
 * le nom lu par le cœur (LibreGraph), puis celui gardé par le registre
 * ([nomRegistre]), puis l'identifiant de connexion, sauf en OIDC où
 * `username` est le subject, un code opaque. Vide si rien ne convient.
 * Chaque valeur est normalisée (NFC, espaces insécables, blancs en trop).
 */
internal fun nomUtilisateurAffiche(etat: AppStateDto, nomRegistre: String): String {
    val nomCoeur = nettoyerNom(etat.displayName)
    if (nomCoeur.isNotEmpty()) return nomCoeur
    val nomGarde = nettoyerNom(nomRegistre)
    if (nomGarde.isNotEmpty()) return nomGarde
    // Comparaison normalisée : casse et blancs ne changent pas le mode.
    if (etat.authMode.trim().lowercase() == AuthMode.OIDC) return ""
    return nettoyerNom(etat.username)
}

/** NFC, espaces insécables remplacés, blancs regroupés ; la casse est gardée. */
private fun nettoyerNom(nom: String): String =
    java.text.Normalizer.normalize(nom, java.text.Normalizer.Form.NFC)
        .replace('\u00A0', ' ')
        .replace('\u202F', ' ')
        .trim()
        .replace(Regex("\\s+"), " ")

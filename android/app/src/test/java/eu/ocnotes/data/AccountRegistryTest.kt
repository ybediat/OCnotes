package eu.ocnotes.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlinx.coroutines.runBlocking

class AccountRegistryTest {

    @Test
    fun `seul un profil serveur configure autorise la synchronisation`() {
        assertFalse(AccountProfile("local", "local").syncEnabled)
        assertFalse(AccountProfile("vierge", "server").syncEnabled)
        assertFalse(AccountProfile("inconnu", "inconnu", "https://cloud.test").syncEnabled)
        assertTrue(
            AccountProfile(
                id = "serveur",
                kind = "server",
                serverUrl = "https://cloud.test",
            ).syncEnabled,
        )
    }

    @Test
    fun `seul un profil que rien n a rempli est vierge`() {
        assertTrue(AccountProfile("neuf", "server").vierge)
        // Un profil local porte la seule copie de ses notes.
        assertFalse(AccountProfile("local", "local").vierge)
        assertFalse(AccountProfile("serveur", "server", "https://cloud.test").vierge)
        assertFalse(AccountProfile("identifie", "server", identityKey = "v2:abc").vierge)
    }

    @Test
    fun `une installation serveur conserve son cache et son compte`() {
        val root = Files.createTempDirectory("ocnotes-accounts").toFile()
        try {
            root.resolve("config.json").writeText(
                """{"version":2,"mode":"server","serverUrl":"https://cloud.test","username":"alice"}""",
            )
            root.resolve("cache").mkdirs()
            root.resolve("cache/index.json").writeText("file-persistante")

            val registry = AccountRegistry(root)
            val profile = registry.active

            assertEquals("https://cloud.test", profile.serverUrl)
            assertEquals("alice", profile.username)
            assertFalse(root.resolve("config.json").exists())
            assertFalse(root.resolve("cache").exists())
            assertTrue(registry.profileDir().resolve("config.json").isFile)
            assertEquals("file-persistante", registry.profileDir().resolve("cache/index.json").readText())

            val reopened = AccountRegistry(root)
            assertEquals(profile.id, reopened.active.id)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `un profil local est déplacé sans demander de reconnexion`() {
        val root = Files.createTempDirectory("ocnotes-local").toFile()
        try {
            root.resolve("config.json").writeText("""{"version":2,"mode":"local"}""")
            root.resolve("cache").mkdirs()

            val registry = AccountRegistry(root)

            assertEquals("local", registry.active.kind)
            assertTrue(registry.profileDir().resolve("cache").isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `une installation vierge reçoit directement un profil isolé`() {
        val root = Files.createTempDirectory("ocnotes-fresh").toFile()
        try {
            val registry = AccountRegistry(root)

            assertTrue(root.resolve("accounts.json").isFile)
            assertTrue(registry.profileDir().isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `une authentification achevée met à jour le registre persistant`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-identity").toFile()
        try {
            val registry = AccountRegistry(root)
            registry.recordAuthenticated(
                registry.active.id, "https://cloud.test", "subject-1", "oidc", "identity-key",
            )

            val reopened = AccountRegistry(root)
            assertEquals(registry.active.id, reopened.active.id)
            assertEquals("https://cloud.test", reopened.active.serverUrl)
            assertEquals("subject-1", reopened.active.username)
            assertEquals("oidc", reopened.active.authMode)
            assertEquals("identity-key", reopened.active.identityKey)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `un second profil sur la meme identite est reconnu comme doublon`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-doublon").toFile()
        try {
            val registry = AccountRegistry(root)
            val premier = registry.active
            registry.recordAuthenticated(premier.id, "https://cloud.test", "alice", "oidc", "identite-alice")
            val second = registry.createAndActivate()

            // Le profil vierge n'a pas d'identité : rien à comparer.
            assertEquals(null, registry.profilDeMemeIdentite("", sauf = second.id))
            // Même identité vue depuis le nouveau profil : c'est le premier.
            assertEquals(premier.id, registry.profilDeMemeIdentite("identite-alice", sauf = second.id)?.id)
            // Un profil ne se reconnaît pas lui-même, et une autre identité passe.
            assertEquals(null, registry.profilDeMemeIdentite("identite-alice", sauf = premier.id))
            assertEquals(null, registry.profilDeMemeIdentite("identite-bob", sauf = second.id))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `plusieurs profils sont conservés et peuvent etre actives`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-multi").toFile()
        try {
            val registry = AccountRegistry(root)
            val first = registry.active
            registry.recordAuthenticated(
                first.id,
                "https://premier.test",
                "alice",
                "app_token",
                "identity-alice",
            )

            val second = registry.createAndActivate()
            registry.recordAuthenticated(
                second.id,
                "https://second.test",
                "bob",
                "oidc",
                "identity-bob",
            )
            registry.recordAuthenticated(
                first.id,
                "https://premier.test",
                "alice-modifiee",
                "app_token",
                "identity-alice",
            )

            assertEquals(2, registry.accounts.size)
            assertEquals(second.id, registry.active.id)
            assertEquals("alice-modifiee", registry.accounts.first { it.id == first.id }.username)
            assertTrue(registry.profileDir(first.id).isDirectory)
            assertTrue(registry.profileDir(second.id).isDirectory)

            registry.activate(first.id)
            assertEquals("alice-modifiee", registry.active.username)
            assertEquals("bob", registry.accounts.first { it.id == second.id }.username)

            val reopened = AccountRegistry(root)
            assertEquals(first.id, reopened.active.id)
            assertEquals(2, reopened.accounts.size)
            assertEquals(
                setOf("identity-alice", "identity-bob"),
                reopened.accounts.map { it.identityKey }.toSet(),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `un profil inconnu ne peut pas devenir actif`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-inconnu").toFile()
        try {
            AccountRegistry(root).activate("0f8fad5b-d9cb-469f-a165-70867728950e")
            Unit
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `la reconstruction retrouve tous les dossiers de profils`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-rebuild-multi").toFile()
        try {
            val registry = AccountRegistry(root)
            val first = registry.active
            val second = registry.createAndActivate()
            registry.profileDir(first.id).resolve("config.json").writeText(
                """{"version":2,"mode":"server","serverUrl":"https://one.test","username":"alice"}""",
            )
            registry.profileDir(second.id).resolve("config.json").writeText(
                """{"version":2,"mode":"server","serverUrl":"https://two.test","username":"bob"}""",
            )
            root.resolve("accounts.json").writeText("{illisible")

            val rebuilt = AccountRegistry(root)

            assertEquals(setOf(first.id, second.id), rebuilt.accounts.map { it.id }.toSet())
            assertEquals(setOf("alice", "bob"), rebuilt.accounts.map { it.username }.toSet())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `supprimer le profil actif conserve les autres comptes`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-remove").toFile()
        try {
            val registry = AccountRegistry(root)
            val first = registry.active
            val second = registry.createAndActivate()

            val next = registry.remove(second.id)

            assertEquals(first.id, next.id)
            assertEquals(first.id, registry.active.id)
            assertEquals(listOf(first.id), registry.accounts.map { it.id })
            assertEquals(first.id, AccountRegistry(root).active.id)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `supprimer le dernier profil cree un profil vierge de remplacement`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-remove-last").toFile()
        try {
            val registry = AccountRegistry(root)
            val removed = registry.active

            val replacement = registry.remove(removed.id)

            assertTrue(replacement.id != removed.id)
            assertEquals("", replacement.serverUrl)
            assertEquals(listOf(replacement.id), registry.accounts.map { it.id })
            assertTrue(registry.profileDir(replacement.id).isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `supprimer un profil inactif ne change pas le compte courant`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-remove-inactive").toFile()
        try {
            val registry = AccountRegistry(root)
            val first = registry.active
            val second = registry.createAndActivate()
            registry.activate(first.id)

            val current = registry.remove(second.id)

            assertEquals(first.id, current.id)
            assertEquals(first.id, registry.active.id)
            assertEquals(listOf(first.id), registry.accounts.map { it.id })
        } finally {
            root.deleteRecursively()
        }
    }

    // Le subject OIDC est un identifiant opaque : le tiroir montre le nom
    // affiché, qui ne doit ni se perdre quand le serveur ne le fournit pas, ni
    // survivre au compte.
    @Test
    fun `le nom affiché se conserve puis disparaît avec le compte`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-nom").toFile()
        try {
            val registry = AccountRegistry(root)
            val id = registry.active.id
            registry.recordAuthenticated(id, "https://cloud.test", "a1b2", "oidc", "cle", displayName = "Élodie")
            registry.recordAuthenticated(id, "https://cloud.test", "a1b2", "oidc", "cle")

            assertEquals("Élodie", AccountRegistry(root).active.displayName)

            registry.recordDisconnected(id)
            assertEquals("", AccountRegistry(root).active.displayName)
        } finally {
            root.deleteRecursively()
        }
    }

    // Le registre est lu dans Application.onCreate : une exception y ferait une
    // boucle de plantage dont on ne sort qu'en effaçant les données — file
    // d'attente hors ligne comprise.
    @Test
    fun `un registre illisible est reconstruit depuis le dossier du profil`() {
        for (contenu in listOf("{", """{"version":99,"activeAccountId":"x","accounts":[]}""")) {
            val root = Files.createTempDirectory("ocnotes-illisible").toFile()
            try {
                val origine = AccountRegistry(root)
                origine.profileDir().resolve("config.json").writeText(
                    """{"version":2,"mode":"server","serverUrl":"https://cloud.test","username":"alice"}""",
                )
                origine.profileDir().resolve("cache").mkdirs()
                root.resolve("accounts.json").writeText(contenu)

                val reprise = AccountRegistry(root)

                assertEquals(contenu, origine.active.id, reprise.active.id)
                assertEquals("https://cloud.test", reprise.active.serverUrl)
                assertEquals("alice", reprise.active.username)
                assertTrue(reprise.profileDir().resolve("cache").isDirectory)
                assertEquals(contenu, root.resolve("accounts.json.illisible").readText())
                assertEquals(reprise.active.id, AccountRegistry(root).active.id)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    // Le nettoyage des travaux WorkManager sans UUID n'a lieu qu'une fois.
    @Test
    fun `seul le lancement qui crée le registre signale une migration`() {
        val root = Files.createTempDirectory("ocnotes-une-fois").toFile()
        try {
            assertTrue(AccountRegistry(root).vientDeMigrer)
            assertFalse(AccountRegistry(root).vientDeMigrer)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `un registre illisible sans profil donne un profil neuf`() {
        val root = Files.createTempDirectory("ocnotes-illisible-vide").toFile()
        try {
            root.resolve("accounts.json").writeText("pas du json")

            val registry = AccountRegistry(root)

            assertTrue(registry.profileDir().isDirectory)
            assertEquals(registry.active.id, AccountRegistry(root).active.id)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `une migration interrompue au marqueur illisible reprend quand même`() {
        val root = Files.createTempDirectory("ocnotes-marqueur").toFile()
        try {
            root.resolve("config.json").writeText(
                """{"version":2,"mode":"server","serverUrl":"https://cloud.test","username":"alice"}""",
            )
            val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
            root.resolve("accounts/$id").mkdirs()
            root.resolve("accounts/$id/migration.pending").writeText("{tronqu")

            val registry = AccountRegistry(root)

            assertEquals(id, registry.active.id)
            assertEquals("alice", registry.active.username)
            assertTrue(registry.profileDir().resolve("config.json").isFile)
            assertFalse(root.resolve("config.json").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `une suppression interrompue apres le registre est terminee au lancement suivant`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-suppression").toFile()
        try {
            val registry = AccountRegistry(root)
            val premier = registry.active.id
            val second = registry.createAndActivate()
            registry.profileDir(second.id).resolve("cache/notes").mkdirs()
            registry.profileDir(second.id).resolve("cache/notes/local-1.md").writeText("secret")

            // Appli tuée après le retrait du registre, avant l'effacement.
            registry.marquerSuppression(second.id)
            registry.remove(second.id)

            val relu = AccountRegistry(root)
            assertEquals(listOf(second.id), relu.suppressionsInachevees())
            assertTrue(relu.effacerDossierSupprime(second.id))
            assertFalse(root.resolve("accounts/${second.id}").exists())
            assertTrue(relu.suppressionsInachevees().isEmpty())
            assertEquals(premier, relu.active.id)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `un registre reconstruit ne fait pas revenir un profil supprime`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-resurrection").toFile()
        try {
            val registry = AccountRegistry(root)
            val premier = registry.active.id
            val second = registry.createAndActivate()
            registry.marquerSuppression(second.id)
            registry.remove(second.id)
            root.resolve("accounts.json").writeText("{illisible")

            val relu = AccountRegistry(root)
            assertEquals(listOf(premier), relu.accounts.map { it.id })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `un dossier absent du registre sans marqueur n est jamais efface`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-restauration").toFile()
        try {
            val registry = AccountRegistry(root)
            // Restauration de sauvegarde pas encore inscrite au registre.
            val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
            root.resolve("accounts/$id/cache").mkdirs()

            assertTrue(registry.suppressionsInachevees().isEmpty())
            assertFalse(registry.effacerDossierSupprime(registry.active.id))
            assertTrue(registry.profileDir().isDirectory)
            assertTrue(root.resolve("accounts/$id/cache").isDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    // ST-8 : config.json ne connaît pas le nom d'un profil local. Il est gardé
    // dans le dossier du profil pour survivre à une reconstruction du registre.
    @Test
    fun `un registre reconstruit garde le nom d un profil local`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-nom-local").toFile()
        try {
            val registry = AccountRegistry(root)
            val id = registry.active.id
            registry.profileDir(id).resolve("config.json").writeText("""{"version":2,"mode":"local"}""")
            registry.recordLocal(id)
            registry.renommerLocal(id, "  Carnets\u00A0perso  ")
            root.resolve("accounts.json").writeText("{illisible")

            val reprise = AccountRegistry(root)

            assertEquals("local", reprise.active.kind)
            assertEquals("Carnets perso", reprise.active.displayName)
        } finally {
            root.deleteRecursively()
        }
    }

    // Un profil nommé avant ce correctif n'a pas encore le fichier : il est
    // recopié à l'ouverture du registre.
    @Test
    fun `le nom d un profil local deja nomme est recopie a l ouverture`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-nom-ancien").toFile()
        try {
            val registry = AccountRegistry(root)
            val id = registry.active.id
            registry.profileDir(id).resolve("config.json").writeText("""{"version":2,"mode":"local"}""")
            registry.recordLocal(id)
            registry.renommerLocal(id, "Journal")
            val fichier = registry.profileDir(id).resolve(AccountRegistry.NAME_FILE)
            assertTrue(fichier.delete())

            AccountRegistry(root)
            assertEquals("Journal", fichier.readText())

            root.resolve("accounts.json").writeText("{illisible")
            assertEquals("Journal", AccountRegistry(root).active.displayName)
        } finally {
            root.deleteRecursively()
        }
    }

    // Un profil qui cesse d'être local perd son nom : le fichier part avec lui.
    @Test
    fun `le nom retenu disparait quand le profil n est plus local`() = runBlocking {
        val root = Files.createTempDirectory("ocnotes-nom-debranche").toFile()
        try {
            val registry = AccountRegistry(root)
            val id = registry.active.id
            registry.recordLocal(id)
            registry.renommerLocal(id, "Journal")
            val fichier = registry.profileDir(id).resolve(AccountRegistry.NAME_FILE)
            assertTrue(fichier.isFile)

            registry.recordDisconnected(id)
            assertFalse(fichier.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}

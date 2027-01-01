package org.logh7.app

import kotlinx.coroutines.*
import kotlinx.coroutines.future.await
import org.logh7.engine.WorldEngine
import org.logh7.engine.SessionRules
import org.logh7.engine.MemorySessionGenerationStore
import org.logh7.persistence.FileSessionGenerationStore
import org.logh7.persistence.FileSessionStore
import org.logh7.gateway.Gateway
import org.logh7.gateway.captureDirectoryFrom
import org.logh7.gateway.EngineGameAdmission
import org.logh7.gateway.WorldBootstrap
import org.logh7.engine.Galaxy
import org.logh7.ops.startOpsApi
import org.logh7.ops.OpsAudit
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch

fun main() {
    val environment=RuntimeEnvironment.load()
    val sessions=SessionRuntimeConfiguration.load(environment)
    val directory=environment["LOGH7_SESSIONS_FILE"]?.takeIf {it.isNotBlank()}?.let {org.logh7.gateway.GameSessionDirectory()}
    val registrationPort = environment["LOGH7_REGISTRATION_PORT"]?.let { configured ->
        val port = configured.toIntOrNull()
        require(port != null && port in 1..65535) { "LOGH7_REGISTRATION_PORT must be in 1..65535" }
        port
    }
    val accountPath = environment["LOGH7_ACCOUNTS_FILE"]?.let(Path::of)
    if (registrationPort != null) {
        requireNotNull(accountPath) { "LOGH7_REGISTRATION_PORT requires LOGH7_ACCOUNTS_FILE" }
        for (key in listOf("LOGH7_OPS_USERS_FILE", "LOGH7_OPS_TOKEN_FILE")) {
            environment[key]?.let {
                val opsPath = Path.of(it)
                require(!Files.exists(opsPath) || !Files.isSameFile(accountPath, opsPath)) {
                    "Registration must use an account file separate from $key"
                }
            }
        }
    }
    val accounts = accountPath?.let {
        org.logh7.gateway.FileAccounts(it, reserveRemovedNames = registrationPort != null).also { file -> file.names() }
    }
    val inquiries = accountPath?.let { PlayerInquiries.beside(it) }
    val launcherFailures = registrationPort?.let { LauncherFailures() }
    val runtimes=ArrayDeque<AutoCloseable>()
    fun closeAll()=synchronized(runtimes) {
        var failure:Throwable?=null
        while(runtimes.isNotEmpty())try {runtimes.removeFirst().close()}catch(caught:Throwable) {
            if(failure==null)failure=caught else failure.addSuppressed(caught)
        }
        failure?.let {throw it}
    }
    try {
        val jev=JevNpcTargeting.from(environment)?.also { runtimes.addFirst(it) }
        val dialogue=CompatibleNpcDialogue.from(environment)?.also {runtimes.addFirst(it)}
        val fame=if(directory==null)null else org.logh7.gateway.FameLedger.openShared(
            Path.of(checkNotNull(sessions.first().environment["LOGH7_ACCOUNT_FAME_FILE"])),
            forceDirectory=environment["LOGH7_SESSION_DIRECTORY_SYNC"]!="files-only",
            requireExisting=sessions.any {java.nio.file.Files.exists(Path.of(checkNotNull(it.environment["LOGH7_SESSION_STORE_DIR"])).resolve("world.identity"),java.nio.file.LinkOption.NOFOLLOW_LINKS)})
            .also {runtimes.addFirst(it)}
        val worldIdentities=mutableSetOf<String>()
        sessions.forEach {
            it.stateDirectory?.let(java.nio.file.Files::createDirectories)
            runtimes.addFirst(startGameRuntime(it.environment,directory,it.id,it.name,accounts,fame,worldIdentities,jev,dialogue,inquiries,
                // Players report to the server, not a session: one session exports the counts, so one alert fires.
                launcherFailures.takeIf { _ -> it === sessions.first() }))
        }
        if (registrationPort != null) {
            runtimes.addFirst(startPlayerRegistration(registrationPort, checkNotNull(accounts), inquiries = inquiries, launcherFailures = launcherFailures))
            println("LOGH7 player registration API: 127.0.0.1:$registrationPort")
        }
        Runtime.getRuntime().addShutdownHook(Thread {closeAll()})
        CountDownLatch(1).await()
    } finally {closeAll()}
}

internal fun startGameRuntime(environment:RuntimeEnvironment,lobby:org.logh7.gateway.GameSessionDirectory?=null,
    sessionId:Int=1,sessionName:String=org.logh7.protocol.LobbyMessages.LOCAL_SESSION_NAME,
    sharedAccounts:org.logh7.gateway.FileAccounts?=null,accountFame:org.logh7.gateway.FameLedger?=null,
    worldIdentities:MutableSet<String> = mutableSetOf(),jev:JevNpcTargeting?=null,
    npcDialogue:org.logh7.gateway.NpcCombatDialogue?=null,inquiries:PlayerInquiries?=null,
    launcherFailures:LauncherFailures?=null):AutoCloseable {
    fun port(name:String,default:Int):Int {
        val value=environment[name]?.let {it.toIntOrNull() ?: error("$name must be an integer port")} ?: default
        require(value in 1..65535) {"$name must be in 1..65535"}
        return value
    }
    val gamePort=port("LOGH7_GAME_PORT",47900)
    val updatePort=port("LOGH7_UPDATE_PORT",47902)
    val sessionPort=port("LOGH7_SESSION_PORT",47903)
    val opsPort=port("LOGH7_OPS_PORT",47901)
    require(setOf(gamePort,updatePort,sessionPort,opsPort).size==4) {"Game, update, session and ops ports must be distinct"}
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val resources = ArrayDeque<AutoCloseable>()
    resources.addFirst(AutoCloseable { scope.cancel() })
    fun closeResources(): Unit = synchronized(resources) {
        var failure: Throwable? = null
        while (resources.isNotEmpty()) {
            try { resources.removeFirst().close() }
            catch (caught: Throwable) {
                if (failure == null) failure = caught else failure.addSuppressed(caught)
            }
        }
        failure?.let { throw it }
    }
    try {
        val definitionsConnect:(()->java.sql.Connection)?=environment["LOGH7_DEFINITIONS_JDBC_URL"]?.takeIf {it.isNotBlank()}?.let {url ->
                require(url.startsWith("jdbc:postgresql:")) {"LOGH7_DEFINITIONS_JDBC_URL must select PostgreSQL"}
                val properties=java.util.Properties().apply {
                    environment["LOGH7_DEFINITIONS_DB_USER"]?.let {setProperty("user",it)}
                    environment["LOGH7_DEFINITIONS_DB_PASSWORD"]?.let {setProperty("password",it)}
                    setProperty("connectTimeout","2");setProperty("socketTimeout","5")
                }
                val connect={java.sql.DriverManager.getConnection(url,properties)}
                connect
            }
        val countryDefinitions=definitionsConnect?.let {connect->
            val delegate=org.logh7.persistence.PostgresCountryDefinitions(connect)
            object:org.logh7.engine.CountryDefinitionStore {
                override fun load()=delegate.load().also {org.logh7.engine.CountryCatalogLoader.publish(it)}
                override fun save(expectedRevision:Long,edit:org.logh7.engine.CountryDefinitionEdit)=delegate.save(expectedRevision,edit).also {
                    if(it==org.logh7.engine.CountryDefinitionOutcome.CHANGED || it==org.logh7.engine.CountryDefinitionOutcome.UNCHANGED)
                        try {load()} catch(_:java.sql.SQLException) {System.err.println("Country definitions saved; game refresh deferred")}
                }
            }
        }
        // Load the chosen source before deployment, character creation or recovery can write.
        if(countryDefinitions!=null)try {countryDefinitions.load()} catch(_:Exception) {
            error("Country definitions DB must be available and valid before starting this runtime")
        }
        // Facility names/purposes (V4). The game reads facilities.current(); without a DB, or when the DB lacks V4
        // or is down, it keeps the built-in or last published definitions. Unlike countries this never blocks start.
        val facilityStore=definitionsConnect?.let {org.logh7.persistence.PostgresFacilityDefinitions(it)}
        val facilities=org.logh7.engine.PublishedFacilityDefinitions()
        if(facilityStore!=null)try {facilities.publish(facilityStore.load())} catch(_:Exception) {
            System.err.println("Facility definitions unavailable; using the built-in facility definitions")
        }
        val publishedImages=org.logh7.engine.PublishedCountryImages()
        val imageStore=definitionsConnect?.let {connect->
            val delegate=org.logh7.persistence.PostgresCountryImages(connect)
            object:org.logh7.engine.CountryImageStore by delegate {
                override fun snapshot()=delegate.snapshot().also(publishedImages::publish)
                private fun refresh(result:org.logh7.engine.CountryImageOutcome):org.logh7.engine.CountryImageOutcome {
                    if(result==org.logh7.engine.CountryImageOutcome.CHANGED || result==org.logh7.engine.CountryImageOutcome.UNCHANGED)
                        try {snapshot();countryDefinitions?.load()}catch(_:Exception){System.err.println("Images saved; game refresh deferred")}
                    return result
                }
                override fun save(key:String,kind:org.logh7.engine.CountryImageKind,expectedRevision:Long,title:String,description:String,upload:org.logh7.engine.CountryImageUpload?)=
                    refresh(delegate.save(key,kind,expectedRevision,title,description,upload))
                override fun restore(key:String,expectedRevision:Long,sourceRevision:Long)=refresh(delegate.restore(key,expectedRevision,sourceRevision))
                override fun bind(country:Int,expectedDefinitionsRevision:Long,slot:org.logh7.engine.CountryImageKind,key:String?)=
                    refresh(delegate.bind(country,expectedDefinitionsRevision,slot,key))
            }
        }
        if(imageStore!=null)try {imageStore.snapshot()}catch(_:Exception) {
            publishedImages.publish(org.logh7.engine.CountryImageSnapshot(org.logh7.engine.CountryCatalogLoader.snapshot()?.revision ?: 0,emptyMap()))
            System.err.println("Image definitions unavailable; using native country images")
        }
        val rules = environment["LOGH7_SESSION_RULES"]?.let { path -> java.nio.file.Files.newInputStream(Path.of(path)).use { SessionRules.load(it) } } ?: SessionRules.load()
        val world = environment["LOGH7_WORLD_FILE"]?.let { WorldBootstrap(Galaxy.load(Path.of(it)),facilityDefinitions=facilities::current,countryImages=publishedImages::current) }
        val characterFile = worldCharacterFile(environment, world != null)
        val inferredCharacterFile = characterFile?.takeIf { environment["LOGH7_CHARACTERS_FILE"] == null }
        val generationFile = environment["LOGH7_SESSION_GENERATION_FILE"]?.let { Path.of(it) }
            ?: characterFile?.resolveSibling("${characterFile.fileName}.session-generation")
        val generations = generationFile?.let(::FileSessionGenerationStore) ?: MemorySessionGenerationStore()
        val sessionDirectory = environment["LOGH7_SESSION_STORE_DIR"]?.let { Path.of(it) }
        val directorySync = when (environment["LOGH7_SESSION_DIRECTORY_SYNC"]) {
            null, "required" -> org.logh7.persistence.DirectorySync.REQUIRED
            "files-only" -> org.logh7.persistence.DirectorySync.FILE_CONTENTS_ONLY
            else -> error("LOGH7_SESSION_DIRECTORY_SYNC must be required or files-only")
        }
        val store = sessionDirectory?.let { FileSessionStore(it, rules, initialGeneration = generations.current(), directorySync = directorySync) }
        store?.opening?.forEach(::println)
        if (store?.directorySync == org.logh7.persistence.DirectorySync.FILE_CONTENTS_ONLY)
            println("Session persistence: forced file contents; directory power-loss durability is OS-managed")
        val (navigationPath, stockPath) = try { Pair(
            if (world == null) null else environment["LOGH7_NAVIGATION_FILE"]?.let { Path.of(it) }
                ?: requireNotNull(characterFile) { "World navigation requires LOGH7_CHARACTERS_FILE or LOGH7_NAVIGATION_FILE" }
                    .resolveSibling("${characterFile.fileName}.navigation"),
            if (world == null) null else environment["LOGH7_PLANET_STOCK_FILE"]?.let { Path.of(it) }
                ?: requireNotNull(characterFile) { "World production requires LOGH7_CHARACTERS_FILE or LOGH7_PLANET_STOCK_FILE" }
                    .resolveSibling("${characterFile.fileName}.planet-stocks"))
        } catch (failure: Throwable) {
            try { store?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
        val worldState = try { environment["LOGH7_WORLD_STATE_DIR"]?.let {
            require(world != null && it.isNotBlank()) { "World state storage requires a world and a nonempty directory" }
            org.logh7.persistence.FileWorldStateStore(Path.of(it), navigationPath, stockPath)
        } } catch (failure: Throwable) {
            try { store?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
        if (worldState != null) resources.addFirst(worldState)
        val navigationStore = try { worldState?.navigationStore ?: navigationPath?.let { org.logh7.persistence.FileNavigationStore(it) } }
        catch (failure: Throwable) {
            try { store?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
        val stockStore = try { worldState?.stockStore ?: stockPath?.let { org.logh7.persistence.FilePlanetStockStore(it) } }
        catch (failure: Throwable) {
            try { navigationStore?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            try { store?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
        // World actor queue/tick timings for the lag alerts (ops /metrics).
        val actorTimings = org.logh7.ops.ActorTimingHistograms()
        val npcProfiles=org.logh7.engine.PublishedNpcFleetDialogue()
        val worldIdentity=if(sessionDirectory!=null && (accountFame!=null || definitionsConnect!=null)) {
            val identity=org.logh7.persistence.FileWorldIdentity.loadOrCreate(sessionDirectory,directorySync)
            synchronized(worldIdentities) {check(worldIdentities.add(identity)) {"Two sessions have the same persistent world identity"}}
            resources.addFirst(AutoCloseable {synchronized(worldIdentities){worldIdentities.remove(identity)}})
            identity
        } else null
        val engine = try {
            if (inferredCharacterFile != null) {
                val restored = store?.load()?.session
                requireWorldCharacterHistory(inferredCharacterFile, restored?.generation ?: generations.current(),
                    navigationStore, stockStore, restored?.participants.orEmpty().keys)
                println("World character storage: $inferredCharacterFile")
            }
            WorldEngine(scope, rules, generationStore = generations, durability = store, timings = actorTimings,
                galaxy = world?.galaxy, navigationStore = navigationStore, stockStore = stockStore, worldStateCommitter = worldState,
                npcPolicy = org.logh7.engine.NpcTacticalPolicy(strategic = true,
                    chooseFireTarget = jev?.let { advisor -> { decision -> advisor.choose(sessionId,decision) } },
                    behavior = { generation,outfit -> npcProfiles.current(generation,outfit)?.behavior ?: org.logh7.engine.NpcCombatBehavior.STANDARD }),
                awaitIdentities = world != null,
                founding = if (worldIdentity!=null && countryDefinitions!=null && world?.galaxy?.unaffiliatedStart!=null)
                    org.logh7.engine.CountryFoundingRegistry(java.util.UUID.fromString(worldIdentity),countryDefinitions) else null)
        } catch (failure: Throwable) {
            try { stockStore?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            try { navigationStore?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            try { store?.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
        resources.addFirst(AutoCloseable { runBlocking { engine.drainAndClose() } })
        val fame=accountFame?.forWorld(checkNotNull(worldIdentity))
            ?.also {it.importLegacy(characterFile?.resolveSibling("${characterFile.fileName}.fame"))}
        val npcProfileStore=if(worldIdentity!=null && definitionsConnect!=null)org.logh7.persistence.PostgresNpcFleetDialogue(
            definitionsConnect,java.util.UUID.fromString(worldIdentity)) else null
        if(npcProfileStore!=null)engine.snapshot().session?.generation?.let { generation ->
            try {npcProfiles.publish(generation,npcProfileStore.load(generation))} catch(_:Exception) {
                System.err.println("NPC fleet dialogue unavailable; using built-in lines")
            }
        }
        val originalCandidates=org.logh7.engine.PublishedOriginalCandidates(
            org.logh7.gateway.CharacterCreation.originalDefinitions(),canGrantPeerage=worldState!=null)
        val originalCandidateStore=if(worldIdentity!=null && definitionsConnect!=null)
            org.logh7.persistence.PostgresOriginalCandidates(definitionsConnect,java.util.UUID.fromString(worldIdentity)) else null
        if(originalCandidateStore!=null)try {
            originalCandidates.publish(originalCandidateStore.load())
            originalCandidates.publishPortraits(originalCandidateStore.loadPortraits())
        } catch(_:java.sql.SQLException) {
            System.err.println("Original candidate editor unavailable; using built-in candidates")
        }
        val captureDirectory = captureDirectoryFrom(environment["LOGH7_CAPTURE_DIR"])
        // A live view of the account file: the operator page edits it and new logins read the change.
        val accountFile = sharedAccounts ?: environment["LOGH7_ACCOUNTS_FILE"]?.let { org.logh7.gateway.FileAccounts(Path.of(it)).also { a -> a.names() } }
        val gateway = Gateway(captureDirectory,
            accountFile ?: emptyMap(),
            characterFile,
            gameSeconds = { checkNotNull(engine.snapshot().session).gameSeconds }, admission = EngineGameAdmission(engine, scope), world = world,
            navigation = if (world == null) null else org.logh7.gateway.EngineGameNavigation(engine, scope),
            stock = if (world == null) null else org.logh7.gateway.EngineGameStock(engine, scope),
            administration = if (world == null) null else org.logh7.gateway.EngineGameAdministration(engine, scope, world.galaxy),
            sessionDirectory=lobby,sessionId=sessionId,sessionName=sessionName,accountFame=fame,npcDialogue=npcDialogue,npcProfiles=npcProfiles,
            originalCandidates=originalCandidates,
            maintenanceStateFile=maintenanceStateFile(sessionDirectory,
                environment["LOGH7_WORLD_STATE_DIR"]?.let { Path.of(it) },characterFile))
        resources.addFirst(gateway)
        inquiries?.watchConnections { gateway.playerConnections().values }
        val audit = environment["LOGH7_OPS_AUDIT_FILE"]?.let { OpsAudit.open(Path.of(it)) }
        if (audit != null) resources.addFirst(audit)
        // LOGH7_OPS_TOKEN_FILE suits container secrets; a trailing newline in the file is not part of the token.
        val opsToken = environment["LOGH7_OPS_TOKEN"]?.takeIf { it.isNotEmpty() }
            ?: environment["LOGH7_OPS_TOKEN_FILE"]?.let { java.nio.file.Files.readString(Path.of(it)).trim() }?.takeIf { it.isNotEmpty() }
        val opsUsersFile = environment["LOGH7_OPS_USERS_FILE"]
        if (environment["LOGH7_REGISTRATION_PORT"] != null) {
            require(opsToken != null || !opsUsersFile.isNullOrBlank()) {
                "Player registration requires authenticated ops access"
            }
            require(audit != null) { "Player registration requires LOGH7_OPS_AUDIT_FILE for account management" }
        }
        // LOGH7_BACKUP_DIR enables live backups (operator button); LOGH7_BACKUP_INTERVAL_MINUTES schedules them.
        val backups = environment["LOGH7_BACKUP_DIR"]?.let { dir ->
            ScheduledBackups(engine, org.logh7.persistence.LiveStateBackup(
                requireNotNull(characterFile) { "Live backups need LOGH7_CHARACTERS_FILE" },
                Path.of(requireNotNull(environment["LOGH7_WORLD_STATE_DIR"]) { "Live backups need LOGH7_WORLD_STATE_DIR" }),
                requireNotNull(sessionDirectory) { "Live backups need LOGH7_SESSION_STORE_DIR" }, Path.of(dir),
                keep = environment["LOGH7_BACKUP_KEEP"]?.toInt() ?: 48,
                accounts = environment["LOGH7_ACCOUNTS_FILE"]?.let { Path.of(it) }, definitions = definitionsConnect),
                environment["LOGH7_BACKUP_EXPORT_DIR"]?.let { Path.of(it) })
        }
        backups?.schedule(scope, environment["LOGH7_BACKUP_INTERVAL_MINUTES"]?.toLong() ?: 0)
        // Packet captures hold the key exchange; keep them bounded (default 72 h, 512 MiB).
        val captureRetention = captureDirectory?.let { dir ->
            CaptureRetention(dir, (environment["LOGH7_CAPTURE_RETENTION_HOURS"]?.toLong() ?: 72) * 3600,
                (environment["LOGH7_CAPTURE_MAX_MB"]?.toLong() ?: 512) * 1024 * 1024).also { it.schedule(scope) }
        }
        val auditPath = environment["LOGH7_OPS_AUDIT_FILE"]?.let { Path.of(it) }
        if(countryDefinitions!=null)scope.launch(Dispatchers.IO) {
            var failed=false
            while(isActive) {
                try {countryDefinitions.load();failed=false}
                catch(_:java.sql.SQLException) {if(!failed)System.err.println("Country definitions DB unavailable; retaining the last valid definitions");failed=true}
                catch(_:IllegalArgumentException) {if(!failed)System.err.println("Country definitions invalid; retaining the last valid definitions");failed=true}
                delay(5000)
            }
        }
        if(facilityStore!=null)scope.launch(Dispatchers.IO) {
            var failed=false
            while(isActive) {
                delay(5000)
                try {facilities.publish(facilityStore.load());failed=false}
                catch(_:java.sql.SQLException) {if(!failed)System.err.println("Facility definitions DB unavailable; retaining the last facility definitions");failed=true}
                catch(_:IllegalArgumentException) {if(!failed)System.err.println("Facility definitions invalid; retaining the last facility definitions");failed=true}
            }
        }
        if(imageStore!=null)scope.launch(Dispatchers.IO) {
            var failed=false
            while(isActive) {
                delay(5000)
                try {
                    imageStore.snapshot()
                    originalCandidateStore?.let {originalCandidates.publishPortraits(it.loadPortraits())}
                    failed=false
                }
                catch(_:Exception) {if(!failed)System.err.println("Image definitions unavailable; retaining the last image snapshot");failed=true}
            }
        }
        val countryColors=definitionsConnect?.let {connect->
                val delegate=org.logh7.persistence.PostgresCountryColors(connect)
                object:org.logh7.engine.CountryColorStore {
                    override fun list()=delegate.list().also {world?.publishCountryAppearances(it)}
                    override fun save(countryId:Int,expectedRevision:Long,colors:org.logh7.engine.CountryColors)=
                        delegate.save(countryId,expectedRevision,colors).also {
                            if(it==org.logh7.engine.CountryColorOutcome.CHANGED)try {list()} catch(_:java.sql.SQLException) {
                                // The commit succeeded; a display refresh failure must not report a failed save.
                                System.err.println("Country colors saved; display refresh deferred")
                            }
                        }
                }
            }
        if(countryColors!=null)scope.launch(Dispatchers.IO) {
            var failed=false
            while(isActive) {
                try {countryColors.list();failed=false} catch(_:java.sql.SQLException) {
                    if(!failed)System.err.println("Country definitions DB unavailable; retaining the last display snapshot")
                    failed=true
                }
                delay(5000)
            }
        }
        val ops = startOpsApi(engine, engine, port = opsPort, audit = audit, token = opsToken,
            host = environment["LOGH7_OPS_BIND"] ?: "127.0.0.1",
            users = opsUsersFile?.let { org.logh7.ops.OpsUsers(Path.of(it)) }, backups = backups,
            countryColors=countryColors,
            countryDefinitions=countryDefinitions,countryImages=imageStore,
            facilityDefinitions=facilityStore,publishedFacilities=facilities,
            npcDialogueStore=npcProfileStore,publishedNpcDialogue=npcProfiles,
            originalCandidateStore=originalCandidateStore,originalCandidates=originalCandidates,
            facilityCommands=world?.facilityCommands ?: org.logh7.engine.FacilityCommandCatalog.UNCONNECTED,
            stateDisk=(environment["LOGH7_WORLD_STATE_DIR"] ?: environment["LOGH7_SESSION_STORE_DIR"])?.let {Path.of(it)},
            gatewayCounters={ gateway.counters.snapshot() + launcherFailures?.snapshot().orEmpty() },
            playerConnections = object : org.logh7.ops.PlayerConnectionAdmin {
                override val sessionLabel = "$sessionName ($sessionId)"
                override fun current() = gateway.playerConnections()
                override suspend fun disconnect(id: String) = gateway.disconnectPlayer(id).await()
            },
            actorTimings=actorTimings,
            maintenance=object : org.logh7.ops.MaintenanceControl {
                override fun closed() = gateway.maintenance.closed()
                override fun setClosed(closed: Boolean) = gateway.maintenance.setClosed(closed)
                override fun notice(text: String) = gateway.operatorNotice(text)
                override fun refusedLogins() = gateway.maintenance.refused.get()
            },
            storage={ captureRetention?.metrics().orEmpty() + gateway.counters.gauges() + listOfNotNull(auditPath?.takeIf { java.nio.file.Files.isRegularFile(it) }
                ?.let { "audit_file_bytes" to java.nio.file.Files.size(it) }) +
                org.logh7.persistence.StorageSizes.metrics(sessionDirectory, environment["LOGH7_WORLD_STATE_DIR"]?.let { Path.of(it) }, navigationPath, stockPath) },
            checklist=environment["LOGH7_CHECKLIST_FILE"]?.let {Path.of(it)} ?: listOf(Path.of("docs/IMPLEMENTATION-CHECKLIST.md"),Path.of("../docs/IMPLEMENTATION-CHECKLIST.md")).firstOrNull(java.nio.file.Files::isRegularFile),
            galaxy=world?.galaxy,accounts = accountFile?.let { file -> object : org.logh7.ops.AccountAdmin {
                override fun names() = file.names()
                override fun set(account: String, password: String) =
                    org.logh7.gateway.FileAccounts.validName(account) && org.logh7.gateway.FileAccounts.validPassword(password) && run { file.set(account, password); true }
                override fun remove(account: String) = file.remove(account)
            } },accountSanctions = accountFile?.let(::accountSanctionAdmin),playerInquiries = inquiries)
        resources.addFirst(ops)
        val bindAddress = environment["LOGH7_BIND_ADDRESS"] ?: "127.0.0.1"
        gateway.start(gamePort = gamePort, updatePort = updatePort, bindAddress = bindAddress, sessionPort = sessionPort, sessionAddress = environment["LOGH7_SESSION_ADDRESS"] ?: bindAddress,
            additionalBindAddresses = listOfNotNull(environment["LOGH7_HOST_ONLY_ADDRESS"]))
        println("LOGH7 session $sessionId ($sessionName): $bindAddress:$gamePort / $updatePort / $sessionPort; ops: 127.0.0.1:$opsPort; capture: ${captureDirectory?.toAbsolutePath() ?: "off"}")
        return AutoCloseable {closeResources()}
    } catch (failure: Throwable) {
        try { closeResources() } catch (closing: Throwable) { failure.addSuppressed(closing) }
        throw failure
    }
}

/** Operator sanctions over the shared account file: one suspension or chat ban holds in every session. */
internal fun accountSanctionAdmin(file: org.logh7.gateway.FileAccounts) = object : org.logh7.ops.AccountSanctionAdmin {
    private fun stored(kind: org.logh7.ops.AccountSanctionAdmin.Kind) = when (kind) {
        org.logh7.ops.AccountSanctionAdmin.Kind.SUSPEND -> org.logh7.gateway.AccountSanctions.Kind.SUSPENSION
        org.logh7.ops.AccountSanctionAdmin.Kind.MUTE -> org.logh7.gateway.AccountSanctions.Kind.MUTE
    }
    override fun active() = org.logh7.ops.AccountSanctionAdmin.Kind.entries.flatMap { kind ->
        file.sanctions.active(stored(kind)).map { (account, end) -> org.logh7.ops.AccountSanctionAdmin.Active(account, kind, end / 1000) }
    }
    override fun start(account: String, kind: org.logh7.ops.AccountSanctionAdmin.Kind, minutes: Long) = when (kind) {
        org.logh7.ops.AccountSanctionAdmin.Kind.SUSPEND -> file.suspendLogin(account, minutes)
        org.logh7.ops.AccountSanctionAdmin.Kind.MUTE -> file.mute(account, minutes)
    }
    override fun lift(account: String, kind: org.logh7.ops.AccountSanctionAdmin.Kind) = file.lift(stored(kind), account)
}

/** Keep the operator gate beside release data, outside the game save directories restored from backup. */
internal fun maintenanceStateFile(sessionDirectory: Path?, worldDirectory: Path?, characterFile: Path?): Path? {
    val anchor = (sessionDirectory ?: worldDirectory ?: characterFile)?.toAbsolutePath()?.normalize() ?: return null
    val suffix = if (sessionDirectory == null && worldDirectory == null) "-maintenance" else ".maintenance"
    return anchor.fileName?.let { anchor.resolveSibling("$it$suffix") } ?: anchor.resolve("maintenance.state")
}

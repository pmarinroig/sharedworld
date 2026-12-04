package link.sharedworld.host;

import link.sharedworld.SharedWorldDevSessionBridge;
import link.sharedworld.SharedWorldText;
import link.sharedworld.api.SharedWorldApiClient;
import link.sharedworld.api.SharedWorldModels;
import link.sharedworld.api.SharedWorldModels.HostAssignmentDto;
import link.sharedworld.api.SharedWorldModels.HostHeartbeatResponseDto;
import link.sharedworld.api.SharedWorldModels.StartupProgressDto;
import link.sharedworld.api.SharedWorldModels.SnapshotManifestDto;
import link.sharedworld.api.SharedWorldModels.WorldRuntimeStatusDto;
import link.sharedworld.api.SharedWorldModels.WorldSummaryDto;
import link.sharedworld.integration.E4mcDomainTracker;
import link.sharedworld.integration.SafraTransport;
import link.sharedworld.progress.SharedWorldProgressState;
import link.sharedworld.sync.ManagedWorldStore;
import link.sharedworld.sync.PlayerDataIdentityMigration;
import link.sharedworld.sync.WorldSyncProgress;
import link.sharedworld.sync.WorldSyncCoordinator;
import link.sharedworld.sync.WorldSyncProgressListener;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.HttpUtil;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class SharedWorldHostingManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld-hosting");
    private static final long HEARTBEAT_INTERVAL_MS = 30_000L;
    private static final long HEARTBEAT_RETRY_INTERVAL_MS = 1_000L;
    private static final int HEARTBEAT_FAILURES_BEFORE_WARNING = 3;
    private static final long HOST_CONFIRM_TIMEOUT_MS = 90_000L;
    // The literal default lives in its own constant so the backend parity
    // test can read it; the dev property (same pattern as
    // sharedworld.dev.superpackShardMaxBytes) lets failure-UX e2e scenarios
    // shrink the cadence locally; ServerPacing can never speed a loop up.
    private static final long DEFAULT_AUTOSAVE_INTERVAL_MS = 5 * 60_000L;
    private static final long AUTOSAVE_INTERVAL_MS =
            Long.getLong("sharedworld.dev.autosaveIntervalMs", DEFAULT_AUTOSAVE_INTERVAL_MS);
    private static final long JOIN_TARGET_TIMEOUT_MS = 60_000L;
    // Server-throttle caps: heartbeats must stay well under the backend's 90s
    // lease timeout; autosaves may stretch to an hour at most.
    private static final long MAX_SUGGESTED_HEARTBEAT_INTERVAL_MS = 60_000L;
    private static final long MAX_SUGGESTED_AUTOSAVE_INTERVAL_MS = 60 * 60_000L;
    /** Transient blips stay quiet; a save loop this many failures deep is announced in chat. */
    /** A failed autosave gets its next try after this long, never on the next tick. */
    static final long AUTOSAVE_FAILURE_RETRY_MS = 60_000L;
    private static final int GENERIC_AUTOSAVE_ANNOUNCE_THRESHOLD = 3;
    /** While a failure episode lasts, remind the host in chat this often so one scrolled-away line can't cost hours of play. */
    private static final long AUTOSAVE_REANNOUNCE_INTERVAL_MS = 30 * 60_000L;
    // Socket-native (0.4.1): while the realtime channel is connected the
    // coordinator renews the lease from socket keepalives (one probe per 90s,
    // no HTTP needed) and settings/membership/deletion changes trigger
    // immediate heartbeats via pushes, so the periodic live heartbeat is a
    // pure safety net at five minutes. The 0.3.3 half-open caveat that pinned
    // this at 60s is retired: the channel now enforces an ack-deadline, so
    // "connected" implies inbound traffic within the last 45s and a half-open
    // socket demotes itself to the 30s disconnected cadence within a minute.
    private static final long PUSH_CONNECTED_HEARTBEAT_INTERVAL_MS = 300_000L;
    // Local gamerule reads are free; only diffs go over HTTP. Decoupled from
    // the heartbeat so stretched heartbeats never delay gamerule persistence.
    private static final long GAMERULES_LOCAL_POLL_INTERVAL_MS = 5_000L;

    private final SharedWorldApiClient apiClient;
    private final HostStartupProgressRelayController startupProgressRelay;
    private final ManagedWorldStore worldStore;
    private final SyncAccess syncAccess;
    private final HostRecoveryPersistence hostRecoveryStore;
    private final HostingEvents events;
    private final HostGameRulesSync gameRulesSync;
    private final WorldSnapshotCaptureCoordinator snapshotCaptureCoordinator;
    /** Set while a world open this manager started is inside vanilla's open flow; see MinecraftClientWorldGate. */
    private final java.util.concurrent.atomic.AtomicBoolean worldOpenInFlight = new java.util.concurrent.atomic.AtomicBoolean();
    private final WorldOpenController worldOpenController;
    private final HostWorldBootstrap worldBootstrap;
    private final Executor backgroundExecutor;
    private final Executor mainThreadExecutor;
    private final ClientWorldGate clientWorldGate;
    private final AtomicBoolean startupStarted = new AtomicBoolean();
    // In-flight guards hold the hostSessionGeneration of the operation that
    // claimed them (0 = idle). A completion can only release its own claim, so
    // a stale completion can never wedge or free a newer attempt's slot.
    private final AtomicLong saveInFlight = new AtomicLong();
    private final AtomicBoolean cancelDisconnectIssued = new AtomicBoolean();
    private final AtomicLong heartbeatInFlight = new AtomicLong();
    private volatile Phase phase = Phase.IDLE;
    /** The integrated server this manager published, used for world-relative repairs. */
    private volatile IntegratedServer publishedServer;
    /** One playerdata identity repair per host session; it is monotonic and idempotent. */
    private boolean playerDataIdentityMigrated;
    private volatile String errorMessage;
    private volatile WorldSummaryDto world;
    private volatile String hostPlayerUuid;
    private volatile boolean startupCancelRequested;
    private volatile boolean cancelLeaseReleaseSettled;
    private volatile String publishedJoinTarget;
    private volatile CoordinatedRelease coordinatedRelease = CoordinatedRelease.NONE;
    private volatile long phaseStartedAt;
    private volatile long lastHeartbeatAt;
    private volatile long lastHeartbeatAttemptAt;
    private volatile int consecutiveHeartbeatFailures;
    private volatile long lastAutosaveAt;
    /** Earliest time the next autosave may start after a failure; 0 while saves succeed. */
    private volatile long autosaveNotBefore;
    /** C2 sticky autosave error: non-null while saves are failing; cleared by the next SUCCESSFUL save. */
    private volatile String autosaveErrorMessage;
    private int consecutiveAutosaveFailures;
    /** 0 while nothing has been announced this episode; also gates the recovery announcement. */
    private long lastAutosaveFailureAnnouncedAt;
    private AutosaveFailureKind announcedAutosaveFailureKind;
    private volatile long heartbeatIntervalMs = HEARTBEAT_INTERVAL_MS;
    private volatile long autosaveIntervalMs = AUTOSAVE_INTERVAL_MS;
    private volatile long startupAttemptId;
    private volatile long hostSessionGeneration;
    private volatile SharedWorldProgressState progressState;
    private volatile boolean startupProgressRelayActive;
    private volatile long runtimeEpoch;
    private volatile String hostToken;
    /** 0.3.0 realtime: connection state supplier + push-triggered heartbeats. */
    private volatile java.util.function.BooleanSupplier realtimeConnected = () -> false;
    /** 0.5.0 custom join address: per-computer override that skips the e4mc tunnel (null = use e4mc). */
    private volatile java.util.function.Supplier<String> customJoinAddressResolver =
            () -> link.sharedworld.SharedWorldClientConfigStore.shared().customJoinAddress();
    private volatile java.util.function.BooleanSupplier e4mcAvailable =
            () -> link.sharedworld.SharedWorldClient.isE4mcInstalled();
    /** 0.6.0 transport selection: Safra when it is installed, unless the player pinned e4mc. */
    private volatile java.util.function.Supplier<JoinTransportPolicy.Preference> transportPreference =
            () -> link.sharedworld.SharedWorldClientConfigStore.shared().joinTransportPreference();
    /** Test seam over the Safra mod-presence probe. */
    private volatile java.util.function.BooleanSupplier safraAvailable = SafraTransport::available;
    private volatile boolean immediateHeartbeatRequested;
    private volatile long lastGameRulesLocalPollAt;
    private volatile StartupMode startupMode = StartupMode.NORMAL;
    private volatile boolean startupPublishingLocalChanges;
    private volatile LocalChangesPrompt pendingLocalChangesPrompt;
    private volatile boolean startupRecoveringLocalCrash;

    public SharedWorldHostingManager(
            SharedWorldApiClient apiClient,
            HostingEvents events,
            Executor backgroundExecutor,
            Executor mainThreadExecutor
    ) {
        this(
                apiClient,
                new ManagedWorldStore(),
                null,
                null,
                new HostStartupProgressRelayController(
                        apiClient::setHostStartupProgress,
                        backgroundExecutor,
                        System::currentTimeMillis
                ),
                new SharedWorldHostRecoveryStore(),
                events,
                backgroundExecutor,
                mainThreadExecutor
        );
    }

    SharedWorldHostingManager(
            SharedWorldApiClient apiClient,
            ManagedWorldStore worldStore,
            SyncAccess syncAccess,
            WorldOpenController worldOpenController,
            HostStartupProgressRelayController startupProgressRelay,
            HostRecoveryPersistence hostRecoveryStore,
            HostingEvents events,
            Executor backgroundExecutor,
            Executor mainThreadExecutor
    ) {
        this(apiClient, worldStore, syncAccess, worldOpenController, startupProgressRelay, hostRecoveryStore, events, backgroundExecutor, mainThreadExecutor, null);
    }

    SharedWorldHostingManager(
            SharedWorldApiClient apiClient,
            ManagedWorldStore worldStore,
            SyncAccess syncAccess,
            WorldOpenController worldOpenController,
            HostStartupProgressRelayController startupProgressRelay,
            HostRecoveryPersistence hostRecoveryStore,
            HostingEvents events,
            Executor backgroundExecutor,
            Executor mainThreadExecutor,
            ClientWorldGate clientWorldGate
    ) {
        this.apiClient = Objects.requireNonNull(apiClient, "apiClient");
        this.startupProgressRelay = Objects.requireNonNull(startupProgressRelay, "startupProgressRelay");
        this.worldStore = Objects.requireNonNull(worldStore, "worldStore");
        this.hostRecoveryStore = Objects.requireNonNull(hostRecoveryStore, "hostRecoveryStore");
        this.events = Objects.requireNonNull(events, "events");
        this.backgroundExecutor = Objects.requireNonNull(backgroundExecutor, "backgroundExecutor");
        this.mainThreadExecutor = Objects.requireNonNull(mainThreadExecutor, "mainThreadExecutor");
        this.syncAccess = syncAccess != null
                ? syncAccess
                : new WorldSyncAdapter(new WorldSyncCoordinator(apiClient, this.worldStore));
        this.snapshotCaptureCoordinator = new WorldSnapshotCaptureCoordinator(this.worldStore);
        this.worldOpenController = worldOpenController != null
                ? worldOpenController
                : new MinecraftWorldOpenController(this.worldOpenInFlight, this::onVanillaWorldOpenCancelled);
        this.clientWorldGate = clientWorldGate != null
                ? clientWorldGate
                : new MinecraftClientWorldGate(this.worldOpenInFlight);
        this.worldBootstrap = new HostWorldBootstrap(this.syncAccess, this.worldStore, this.worldOpenController);
        this.gameRulesSync = new HostGameRulesSync(this.apiClient, this.events, this.backgroundExecutor, this.mainThreadExecutor);
    }

    /**
     * Seam over the client's "is any world or connection open" state and the
     * forced-disconnect side effect, so cancellation logic stays unit-testable.
     */
    interface ClientWorldGate {
        boolean isWorldOpen();

        /**
         * Disconnecting while the integrated server is still starting (spawn
         * preparation, level not yet attached) can deadlock the client; the
         * cancel tick waits for this before issuing the forced disconnect.
         */
        boolean isSafeToDisconnect();

        void requestDisconnect();

        /**
         * Whether a singleplayer server is open that is NOT the given managed working copy.
         * Guards publish against attaching to a foreign world (e.g. a vanilla singleplayer world
         * the player opened while a stuck attempt was still in OPENING_WORLD). False when no
         * server is open at all; a world that is still opening is not foreign.
         */
        default boolean isForeignServerOpen(Path expectedWorkingCopy) {
            return false;
        }

        /**
         * Whether vanilla gave up on the world this attempt asked it to open: no
         * server ever started and the player is back on a menu (an error screen
         * they backed out of, e.g. a world too new for this Minecraft). 1.20.x has
         * no failure callback, so this is the only signal; without it the attempt
         * stayed in OPENING_WORLD and its startup heartbeat held the world forever.
         */
        default boolean hasAbandonedWorldOpen() {
            return false;
        }
    }

    private static final class MinecraftClientWorldGate implements ClientWorldGate {
        /** Menus vanilla lands on after abandoning an open; held this long so the hand-off frame never counts. */
        private static final long ABANDONED_OPEN_MENU_MS = 3_000L;

        private final java.util.concurrent.atomic.AtomicBoolean worldOpenInFlight;
        private long onMenuSinceMs;

        private MinecraftClientWorldGate(java.util.concurrent.atomic.AtomicBoolean worldOpenInFlight) {
            this.worldOpenInFlight = worldOpenInFlight;
        }

        /**
         * An open SharedWorld started counts from the moment vanilla takes the save:
         * on 26.x vanilla may hold it behind its own prompt (back up, migrate files) before
         * any server exists, and a cancel that saw "nothing open" then left the save locked
         * for the next attempt.
         */
        @Override
        public boolean isWorldOpen() {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft.hasSingleplayerServer() || minecraft.level != null || minecraft.getConnection() != null) {
                this.worldOpenInFlight.set(false);
                return true;
            }
            return this.worldOpenInFlight.get();
        }

        @Override
        public boolean hasAbandonedWorldOpen() {
            Minecraft minecraft = Minecraft.getInstance();
            boolean nothingOpen = !minecraft.hasSingleplayerServer() && minecraft.level == null && minecraft.getConnection() == null;
            if (!this.worldOpenInFlight.get() || !nothingOpen || !isMenu(link.sharedworld.versioned.ClientCompat.currentScreen(minecraft))) {
                this.onMenuSinceMs = 0L;
                return false;
            }
            long now = System.currentTimeMillis();
            if (this.onMenuSinceMs == 0L) {
                this.onMenuSinceMs = now;
            }
            if (now - this.onMenuSinceMs < ABANDONED_OPEN_MENU_MS) {
                return false;
            }
            this.worldOpenInFlight.set(false);
            this.onMenuSinceMs = 0L;
            return true;
        }

        private static boolean isMenu(Screen screen) {
            return screen instanceof net.minecraft.client.gui.screens.TitleScreen
                    || screen instanceof net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen
                    || (screen != null && screen.getClass().getName().startsWith("link.sharedworld."));
        }

        @Override
        public boolean isSafeToDisconnect() {
            return Minecraft.getInstance().level != null;
        }

        @Override
        public void requestDisconnect() {
            Minecraft minecraft = Minecraft.getInstance();
            minecraft.execute(() -> link.sharedworld.versioned.ClientCompat.disconnectFromWorld(minecraft));
        }

        @Override
        public boolean isForeignServerOpen(Path expectedWorkingCopy) {
            var server = Minecraft.getInstance().getSingleplayerServer();
            return server != null && !SharedWorldServerIdentity.isServerForWorkingCopy(server, expectedWorkingCopy);
        }
    }


    /**
     * Start a single local host attempt for the backend-assigned runtime epoch/token.
     * Preconditions: The backend already elected this player as host and supplied the current
     * runtime epoch/token.
     * Postconditions: The manager owns one startup attempt that either becomes RUNNING, is
     * canceled, or fails.
     * Stale-work rule: Async work from older host attempts must be ignored once startupAttemptId or
     * hostSessionGeneration changes.
     * Authority source: Backend host assignment for the current runtime epoch/token.
     */
    public void beginHosting(Screen launchingScreen, WorldSummaryDto world, HostAssignmentDto assignment) {
        beginHosting(launchingScreen, world, assignment, StartupMode.NORMAL);
    }

    public void beginHosting(Screen launchingScreen, WorldSummaryDto world, HostAssignmentDto assignment, StartupMode startupMode) {
        // A failed attempt (Phase.ERROR) is not a running attempt: its lease is
        // already released and nothing will ever advance it, so a retry for the
        // same world must start fresh instead of being swallowed as a re-entry
        // (which would release the new assignment and re-surface the stale
        // error, e.g. right after the player fixed their custom join address).
        if (this.startupStarted.get() && this.world != null && this.world.id().equals(world.id()) && this.phase != Phase.ERROR) {
            // Re-entry into an attempt that is already running. If the backend
            // just issued a fresh assignment (a new epoch), release it instead
            // of leaking a lease no local attempt will ever heartbeat.
            if (assignment != null
                    && (assignment.runtimeEpoch() != this.runtimeEpoch || !Objects.equals(assignment.hostToken(), this.hostToken))) {
                releaseHostAsync(world.id(), assignment.runtimeEpoch(), assignment.hostToken(), "SharedWorld failed to release a duplicate host assignment");
            }
            return;
        }
        if (assignment == null) {
            throw new IllegalStateException("SharedWorld host startup requires a backend host assignment.");
        }
        // "Does this world have a snapshot" comes from the world summary, not
        // the manifest body: 0.3.2+ backends omit the manifest from session
        // enter (it costs thousands of file entries on large worlds and the
        // client never read past this check).
        if (world.lastSnapshotId() == null) {
            throw new IllegalStateException("SharedWorld host startup requires a finalized snapshot. Fresh-world startup is no longer supported.");
        }

        this.world = world;
        this.runtimeEpoch = assignment.runtimeEpoch();
        this.hostToken = assignment.hostToken();
        this.hostPlayerUuid = this.apiClient.canonicalAssignedPlayerUuidWithHyphens(assignment.playerUuid());
        this.startupMode = startupMode == null ? StartupMode.NORMAL : startupMode;
        this.startupRecoveringLocalCrash = false;
        this.hostSessionGeneration += 1L;
        resetAttemptRuntimeState();
        this.startupStarted.set(true);
        long startupAttemptId = this.startupAttemptId + 1L;
        this.startupAttemptId = startupAttemptId;
        this.events.onHostStartupBegan(world.id());
        E4mcDomainTracker.clear();
        setPhase(Phase.PREPARING);

        // Without e4mc or a valid custom join address this attempt can never
        // publish; fail while the launching screen is still up rather than
        // after the snapshot has been downloaded and the world has loaded.
        // publishIfNeeded re-checks at publish time as the safety net.
        switch (JoinTransportPolicy.choose(
                this.customJoinAddressResolver.get(),
                this.transportPreference.get(),
                this.e4mcAvailable.getAsBoolean(),
                this.safraAvailable.getAsBoolean())) {
            case FAIL_INVALID_ADDRESS -> {
                fail(SharedWorldText.string("screen.sharedworld.hosting_invalid_custom_address"), null);
                return;
            }
            case FAIL_NEEDS_E4MC_OR_SAFRA -> {
                fail(SharedWorldText.string("screen.sharedworld.hosting_needs_e4mc_or_custom_address"), null);
                return;
            }
            case FAIL_SAFRA_UNAVAILABLE -> {
                fail(SharedWorldText.string("screen.sharedworld.hosting_safra_unavailable"), null);
                return;
            }
            default -> {
            }
        }

        launchPrepareAndOpen(startupAttemptId, null);
    }

    private void launchPrepareAndOpen(long startupAttemptId, LocalChangesDecision decision) {
        CompletableFuture.runAsync(() -> prepareAndOpen(startupAttemptId, decision), this.backgroundExecutor)
                .whenComplete((unused, error) -> {
                    if (!isActiveStartupAttempt(startupAttemptId)) {
                        return;
                    }
                    if (error != null) {
                        Throwable cause = error.getCause() == null ? error : error.getCause();
                        fail(SharedWorldText.string("screen.sharedworld.hosting_prepare_failed"), cause);
                    }
                });
    }

    /**
     * Answers the local-changes prompt (main thread). Ignored unless the
     * prompt belongs to the live startup attempt; the attempt then resumes on
     * the background executor with the decision applied.
     */
    public void resolveLocalChanges(LocalChangesDecision decision) {
        LocalChangesPrompt prompt = this.pendingLocalChangesPrompt;
        if (prompt == null || decision == null || !isActiveStartupAttempt(prompt.startupAttemptId())) {
            return;
        }
        this.pendingLocalChangesPrompt = null;
        setPhase(Phase.PREPARING);
        launchPrepareAndOpen(prompt.startupAttemptId(), decision);
    }

    /**
     * Drive the authoritative host lifecycle loop for the active local host attempt.
     * Preconditions: If startupStarted is true, this manager is the sole owner of the local host
     * execution state.
     * Postconditions: Exactly one phase-specific driver runs per tick, and stale async work cannot
     * re-enter the loop.
     * Stale-work rule: Async callbacks are validated against HostAttemptContext before they mutate
     * state.
     * Authority source: Backend runtime authority plus local host execution state.
     */
    public void tick(Minecraft minecraft) {
        this.startupProgressRelay.tick();
        if (!this.startupStarted.get() || this.world == null || this.phase == Phase.IDLE || this.phase == Phase.ERROR) {
            return;
        }

        if (driveStartupCancellationIfRequested(minecraft)) {
            return;
        }

        long now = System.currentTimeMillis();
        driveStartupHeartbeat(now);
        if (driveLocalWorldPublish(minecraft)) {
            return;
        }
        if (driveJoinTargetAcquisition()) {
            return;
        }
        if (driveHostConfirmation(now)) {
            return;
        }
        driveLiveLease(now);
        driveRunningLoop(now);
    }

    private boolean driveStartupCancellationIfRequested(Minecraft minecraft) {
        if (!this.startupCancelRequested) {
            return false;
        }
        if (this.clientWorldGate.isWorldOpen()) {
            // Disconnecting mid-world-open deadlocks the client; wait for the
            // level to attach before forcing the disconnect.
            if (this.clientWorldGate.isSafeToDisconnect() && this.cancelDisconnectIssued.compareAndSet(false, true)) {
                this.clientWorldGate.requestDisconnect();
            }
            return true;
        }
        if (this.cancelLeaseReleaseSettled) {
            // No world remains and the lease release settled: cancellation is
            // complete. Waiting for the release also stops an immediate re-host
            // from reusing a lease whose release is still in flight.
            resetState();
        }
        return true;
    }

    private void driveStartupHeartbeat(long now) {
        // host-starting must stay alive even before we have a join target, so startup heartbeats
        // are driven independently from the publish/confirm sub-phases.
        if (shouldSendStartupHeartbeat() && shouldAttemptHeartbeat(now)) {
            heartbeat(null);
        }
    }

    private boolean driveLocalWorldPublish(Minecraft minecraft) {
        if (this.phase != Phase.OPENING_WORLD) {
            return false;
        }
        if (this.clientWorldGate.isForeignServerOpen(this.worldStore.workingCopy(this.world.id()))) {
            // The open integrated server is not this attempt's managed working copy; the player's
            // own world must never be published or otherwise touched; fail the attempt instead.
            fail(SharedWorldText.string("screen.sharedworld.hosting_foreign_world_open"), null);
            return true;
        }
        if (this.clientWorldGate.hasAbandonedWorldOpen()) {
            // No server ever ran on the working copy, so the local-changes marker
            // (which guards a running server's edits) would only misreport it.
            clearLocalChangesMarker(this.world.id());
            fail(SharedWorldText.string("screen.sharedworld.hosting_world_open_abandoned"), null);
            return true;
        }
        if (!minecraft.hasSingleplayerServer()) {
            return false;
        }
        if (!isClientReadyForPublish(minecraft)) {
            return true;
        }
        publishIfNeeded(minecraft.getSingleplayerServer());
        return true;
    }

    private boolean driveJoinTargetAcquisition() {
        if (this.phase != Phase.WAITING_FOR_E4MC) {
            return false;
        }
        String joinTarget = E4mcDomainTracker.currentJoinTarget();
        if (joinTarget != null && !joinTarget.isBlank()) {
            this.publishedJoinTarget = joinTarget;
            this.lastHeartbeatAt = 0L;
            this.lastHeartbeatAttemptAt = 0L;
            setPhase(Phase.CONFIRMING_HOST);
            confirmHostSession(joinTarget);
            return true;
        }
        if (System.currentTimeMillis() - this.phaseStartedAt > JOIN_TARGET_TIMEOUT_MS) {
            fail(SharedWorldText.string("screen.sharedworld.hosting_join_target_timeout"), null);
        }
        return true;
    }

    private boolean driveHostConfirmation(long now) {
        if (this.phase != Phase.CONFIRMING_HOST) {
            return false;
        }
        String joinTarget = this.publishedJoinTarget;
        if (joinTarget == null || joinTarget.isBlank()) {
            fail(SharedWorldText.string("screen.sharedworld.hosting_lost_join_target"), null);
            return true;
        }
        if (now - this.phaseStartedAt > HOST_CONFIRM_TIMEOUT_MS) {
            fail(SharedWorldText.string("screen.sharedworld.hosting_confirm_timeout"), null);
            return true;
        }
        if (shouldAttemptHeartbeat(now)) {
            confirmHostSession(joinTarget);
        }
        return true;
    }

    private void driveLiveLease(long now) {
        if (!HostLifecyclePolicy.shouldMaintainLiveLease(this.phase)) {
            return;
        }
        if (this.coordinatedRelease != CoordinatedRelease.NONE) {
            // While the backend owns finalization, host heartbeats must stop refreshing the lease.
            if (this.coordinatedRelease == CoordinatedRelease.ACTIVE && shouldAttemptHeartbeat(now)) {
                heartbeat(this.publishedJoinTarget, this.phase == Phase.SAVING);
            }
            return;
        }
        if (shouldAttemptLiveHeartbeat(now)) {
            heartbeat(this.publishedJoinTarget, this.phase == Phase.SAVING);
        }
    }

    /**
     * The live heartbeat keeps its base cadence while the realtime channel is
     * down (it is the lease), but stretches to a safety net while connected;
     * the coordinator extends the lease from socket keepalives, and pushed
     * settings/membership changes request an immediate heartbeat instead.
     */
    private boolean shouldAttemptLiveHeartbeat(long now) {
        // A pushed settings/membership change bypasses the base cadence;
        // only retry pacing applies, so kicks and settings edits reach the
        // running server within about a second, not a heartbeat interval.
        if (this.immediateHeartbeatRequested) {
            return HostLifecyclePolicy.shouldAttemptHeartbeat(now, 0L, this.lastHeartbeatAttemptAt, 0L, HEARTBEAT_RETRY_INTERVAL_MS);
        }
        if (!shouldAttemptHeartbeat(now)) {
            return false;
        }
        if (!this.realtimeConnected.getAsBoolean()) {
            return true;
        }
        return now - this.lastHeartbeatAt >= PUSH_CONNECTED_HEARTBEAT_INTERVAL_MS;
    }

    /** Wired by the client so heartbeat pacing can see the channel state. */
    public void setRealtimeConnectedSupplier(java.util.function.BooleanSupplier supplier) {
        this.realtimeConnected = Objects.requireNonNull(supplier, "supplier");
    }

    /** Test seam over the client config store's custom join address. */
    void setCustomJoinAddressResolver(java.util.function.Supplier<String> resolver) {
        this.customJoinAddressResolver = Objects.requireNonNull(resolver, "resolver");
    }

    /** Test seam over the e4mc mod-presence probe. */
    void setE4mcAvailableSupplier(java.util.function.BooleanSupplier supplier) {
        this.e4mcAvailable = Objects.requireNonNull(supplier, "supplier");
    }

    /** Test seam over the configured transport preference. */
    void setTransportPreferenceResolver(java.util.function.Supplier<JoinTransportPolicy.Preference> resolver) {
        this.transportPreference = Objects.requireNonNull(resolver, "resolver");
    }

    /** Test seam over the Safra mod-presence probe. */
    void setSafraAvailableSupplier(java.util.function.BooleanSupplier supplier) {
        this.safraAvailable = Objects.requireNonNull(supplier, "supplier");
    }

    /** A pushed settings/membership change wants its heartbeat fetch now. */
    public void requestImmediateHeartbeat() {
        if (this.phase == Phase.RUNNING || this.phase == Phase.SAVING) {
            this.immediateHeartbeatRequested = true;
        }
    }

    private void driveRunningLoop(long now) {
        if (this.phase != Phase.RUNNING || this.coordinatedRelease != CoordinatedRelease.NONE) {
            return;
        }
        if (now >= this.autosaveNotBefore
                && now - this.lastAutosaveAt >= this.autosaveIntervalMs
                && this.saveInFlight.compareAndSet(0L, this.hostSessionGeneration)) {
            uploadSnapshot();
        }
        // Gamerule detection runs on its own local cadence (0.3.0): reading
        // the integrated server is free, and only diffs are reported, so a
        // stretched heartbeat never delays /gamerule persistence.
        if (now - this.lastGameRulesLocalPollAt >= GAMERULES_LOCAL_POLL_INTERVAL_MS) {
            this.lastGameRulesLocalPollAt = now;
            HostAttemptContext context = currentAttemptContext();
            if (context != null) {
                this.gameRulesSync.maybeRequestSnapshot(gameRulesAuthority(context));
            }
        }
    }

    public boolean isStartupCancelable() {
        return this.startupStarted.get()
                && !this.startupCancelRequested
                && this.phase != Phase.IDLE
                && this.phase != Phase.ERROR
                && this.phase != Phase.RUNNING
                && this.phase != Phase.SAVING
                && this.phase != Phase.RELEASING;
    }

    /**
     * Expose the current startup state to passive UI code without giving the UI ownership.
     * Preconditions: None.
     * Postconditions: The returned view mirrors current startup progress, cancelability, and error
     * state only.
     * Stale-work rule: Consumers must treat the view as read-only and use manager intents for any
     * mutation.
     * Authority source: Local host execution state owned by this manager.
     */
    public StartupView startupView() {
        return new StartupView(
                this.phase == Phase.ERROR,
                this.phase == Phase.IDLE,
                isStartupCancelable(),
                this.progressState,
                this.errorMessage,
                this.pendingLocalChangesPrompt
        );
    }

    public ActiveHostSession activeHostSession() {
        if (!this.startupStarted.get() || this.world == null || this.phase == Phase.IDLE || this.phase == Phase.ERROR) {
            return null;
        }
        // A cancelled startup is no longer an active host session: the lease is
        // already being released, so the cancellation's forced disconnect must
        // not be classified as a graceful host release against it.
        if (this.startupCancelRequested || this.phase == Phase.CANCELLING) {
            return null;
        }
        return new ActiveHostSession(
                this.world.id(),
                this.world.name(),
                this.runtimeEpoch,
                this.hostToken,
                this.publishedJoinTarget
        );
    }

    public boolean isBackgroundSaveInFlight() {
        return this.saveInFlight.get() != 0L;
    }

    /** Canonical UUID of the local host player while a host attempt is active; null otherwise. */
    public String activeHostPlayerUuid() {
        return activeHostSession() == null ? null : this.hostPlayerUuid;
    }

    /**
     * Owner-hosting shortcut: when the owner toggles a member's command permission
     * while hosting that world themselves, apply it to the live server immediately
     * instead of waiting for the next heartbeat to echo it back.
     */
    public void applyLocalMemberPermissionChange(String worldId, String playerUuid, String playerName, boolean canUseCommands) {
        ActiveHostSession session = activeHostSession();
        if (session == null
                || worldId == null
                || !worldId.equals(session.worldId())
                || !SharedWorldDevSessionBridge.isHostingSharedWorld()
                || playerUuid == null
                || playerUuid.isBlank()) {
            return;
        }
        Map<String, MemberCommandGrant> grants = new LinkedHashMap<>(SharedWorldDevSessionBridge.hostedMemberGrants());
        grants.put(
                SharedWorldHostPermissionPolicy.commandGrantKey(playerUuid),
                new MemberCommandGrant(playerUuid, playerName, canUseCommands)
        );
        SharedWorldDevSessionBridge.setHostedMemberGrants(grants);
        this.events.onHostedMemberPermissionsChanged();
    }

    /**
     * Owner-hosting shortcut: when the owner saves world settings while hosting
     * that world themselves, apply them to the live server immediately. The
     * next heartbeat may re-apply the same values, which is harmless.
     */
    public void applyLocalWorldSettingsChange(String worldId, SharedWorldModels.WorldSettingsDto settings) {
        ActiveHostSession session = activeHostSession();
        if (session == null
                || worldId == null
                || !worldId.equals(session.worldId())
                || !SharedWorldDevSessionBridge.isHostingSharedWorld()
                || settings == null) {
            return;
        }
        // Same staleness rule as applyHeartbeatSettings: the local apply
        // rewrites gamerules, so the next snapshot must re-baseline.
        this.gameRulesSync.invalidateBaseline();
        this.events.onWorldSettingsChanged(settings);
    }

    public void beginCoordinatedRelease() {
        flushGameRulesBeforeRelease();
        this.coordinatedRelease = CoordinatedRelease.ACTIVE;
    }

    /**
     * One last change check before the server goes down, so a /gamerule typed
     * moments before quitting still persists (the backend accepts the report
     * during host-finalizing). Best-effort: a failure is only a debug log and
     * at most one heartbeat interval of changes is lost on a hard crash.
     */
    private void flushGameRulesBeforeRelease() {
        HostAttemptContext context = currentAttemptContext();
        if (context == null || this.phase != Phase.RUNNING) {
            return;
        }
        this.gameRulesSync.flushBeforeRelease(gameRulesAuthority(context));
    }

    public void markCoordinatedBackendFinalizationStarted() {
        this.coordinatedRelease = CoordinatedRelease.BACKEND_FINALIZING;
        if (this.phase != Phase.IDLE && this.phase != Phase.ERROR) {
            setPhase(Phase.RELEASING);
            return;
        }
        relayStartupProgressIfNeeded();
    }

    public Path finalReleaseWorldDirectory(String worldId) {
        return this.worldStore.workingCopy(worldId);
    }

    public SnapshotManifestDto uploadFinalReleaseSnapshot(
            String worldId,
            Path worldDirectory,
            String hostPlayerUuid,
            long runtimeEpoch,
            String hostToken,
            WorldSyncProgressListener progressListener
    ) throws IOException, InterruptedException {
        SnapshotManifestDto manifest = this.syncAccess.uploadSnapshot(
                worldId,
                worldDirectory,
                hostPlayerUuid,
                runtimeEpoch,
                hostToken,
                progressListener
        );
        // The server is stopped and the working copy now matches a published
        // snapshot (a null manifest means the latest one already did): nothing
        // left on this computer that a backup does not have.
        clearLocalChangesMarker(worldId);
        return manifest;
    }

    public void clearHostedSessionAfterCoordinatedRelease() {
        this.hostRecoveryStore.clear();
        if (this.world != null) {
            clearLocalChangesMarker(this.world.id());
        }
        resetState();
    }

    private void clearLocalChangesMarker(String worldId) {
        try {
            this.worldStore.clearLocalChanges(worldId);
        } catch (IOException exception) {
            LOGGER.warn("SharedWorld could not clear the local-changes marker for {}", worldId, exception);
        }
    }

    /**
     * Tear down local host execution after the terminal-flow owner has decided this host session
     * must end.
     * Preconditions: The release coordinator already owns disconnect/UI sequencing for this
     * terminal exit.
     * Postconditions: Local hosting state is cleared without performing another disconnect side
     * effect.
     * Stale-work rule: This method only clears current local state; it must not revive or mutate an
     * older host attempt.
     * Authority source: SharedWorldReleaseCoordinator terminal flow.
     */
    public void clearHostedSessionAfterTerminalExit() {
        resetState();
    }

    public boolean hasRecoverableLocalCrashState(String worldId, String hostPlayerUuid, long previousRuntimeEpoch) {
        return evaluateRecoveryEligibility(worldId, hostPlayerUuid, previousRuntimeEpoch).outcome() == RecoveryEligibilityOutcome.RECOVER_LOCAL;
    }

    public String activeWorldName() {
        return this.world == null ? "" : this.world.name();
    }

    /**
     * Vanilla's own pre-load prompt (back up a world from another version, migrate its
     * files) was cancelled: vanilla already closed the save, so the attempt ends like a
     * player cancel and the player lands back in the SharedWorld menu instead of on a
     * dead prompt.
     */
    private void onVanillaWorldOpenCancelled() {
        cancelStartup();
        link.sharedworld.SharedWorldClient.openMainScreen(null);
    }

    public void cancelStartup() {
        if (!isStartupCancelable()) {
            return;
        }
        HostAttemptContext context = currentAttemptContext();
        this.startupCancelRequested = true;
        this.cancelDisconnectIssued.set(false);
        this.pendingLocalChangesPrompt = null;
        this.startupAttemptId += 1L;
        invalidateAsyncOperations();
        setPhase(Phase.CANCELLING);

        // Exactly one lease release. The tick loop finishes the cancellation:
        // it forces the disconnect once that is safe and resets to IDLE only
        // after the world is gone and the release settled.
        this.cancelLeaseReleaseSettled = false;
        releaseHostLeaseAfterStartupCancel(context);
    }

    public Phase phase() {
        return this.phase;
    }

    /** The hosted world id while a live session runs, else null (roster reporting). */
    public String runningWorldId() {
        return this.phase == Phase.RUNNING && this.world != null ? this.world.id() : null;
    }

    /** The current host authorization epoch; only meaningful while hosting. */
    public long currentRuntimeEpoch() {
        return this.runtimeEpoch;
    }

    private void prepareAndOpen(long startupAttemptId) {
        prepareAndOpen(startupAttemptId, null);
    }

    private void prepareAndOpen(long startupAttemptId, LocalChangesDecision decision) {
        try {
            HostRecoveryRecord recoveryRecord = startupRecoveryRecord();
            this.startupRecoveringLocalCrash = recoveryRecord != null;
            boolean publishLocalChangesFirst = false;
            if (recoveryRecord == null && !resolveLocalChangesLane(startupAttemptId, decision)) {
                // Prompt raised; the attempt resumes from resolveLocalChanges.
                return;
            }
            if (recoveryRecord == null) {
                publishLocalChangesFirst = this.startupPublishingLocalChanges;
            }
            this.worldBootstrap.prepareAndOpen(
                    startupAttemptId,
                    this.world,
                    this::requireHostPlayerUuid,
                    this.runtimeEpoch,
                    this.hostToken,
                    recoveryRecord != null,
                    publishLocalChangesFirst,
                    this::isActiveStartupAttempt,
                    progress -> applyStartupSyncProgress(startupAttemptId, progress),
                    () -> setPhase(Phase.OPENING_WORLD)
            );
        } catch (Exception exception) {
            throw new RuntimeException(exception);
        }
    }

    /**
     * The no-silent-rollback guard. A working copy that was hosted and never
     * released cleanly (marker present) may hold progress no backup has, so
     * the download sync must not overwrite it unexamined:
     * <ul>
     *   <li>shared copy unchanged since this copy last synced → publish it
     *       first (a no-change publish is one cheap plan request);</li>
     *   <li>shared copy moved on AND local packs really differ → ask
     *       (upload mine / discard mine), returning false;</li>
     *   <li>shared copy moved on but nothing differs → stale marker, clear it
     *       and sync normally.</li>
     * </ul>
     * Returns true when startup may proceed; sets
     * {@link #startupPublishingLocalChanges} for the bootstrap.
     */
    private boolean resolveLocalChangesLane(long startupAttemptId, LocalChangesDecision decision) throws IOException, InterruptedException {
        this.startupPublishingLocalChanges = false;
        String worldId = this.world.id();
        ManagedWorldStore.LocalChangesMarker marker = this.worldStore.localChanges(worldId);
        // A pre-0.5.3 copy the startup pass has not renamed yet still holds the changes.
        this.worldStore.adoptLegacyWorkingCopy(worldId);
        Path workingCopy = this.worldStore.workingCopy(worldId);
        if (marker == null || !Files.exists(workingCopy)) {
            return true;
        }
        if (decision == LocalChangesDecision.DISCARD_LOCAL) {
            LOGGER.info("SharedWorld discarding unpublished local changes for {} at the player's request", worldId);
            this.worldStore.clearLocalChanges(worldId);
            return true;
        }
        if (decision == LocalChangesDecision.UPLOAD_LOCAL) {
            this.startupPublishingLocalChanges = true;
            return true;
        }
        String localSnapshotId = this.worldStore.baselineSnapshotId(worldId);
        String remoteSnapshotId = this.world.lastSnapshotId();
        if (remoteSnapshotId == null || remoteSnapshotId.equals(localSnapshotId)) {
            LOGGER.info("SharedWorld publishing unpublished local changes for {} before hosting (shared copy still at {})", worldId, remoteSnapshotId);
            this.startupPublishingLocalChanges = true;
            return true;
        }
        if (!this.syncAccess.hasLocalChangesSinceBaseline(worldId, workingCopy, requireHostPlayerUuid())) {
            LOGGER.info("SharedWorld local-changes marker for {} was stale (no differences since {}); syncing normally", worldId, localSnapshotId);
            this.worldStore.clearLocalChanges(worldId);
            return true;
        }
        if (!isActiveStartupAttempt(startupAttemptId)) {
            return false;
        }
        LOGGER.info("SharedWorld unpublished local changes for {} conflict with the shared copy ({} → {}); asking the player", worldId, localSnapshotId, remoteSnapshotId);
        this.pendingLocalChangesPrompt = new LocalChangesPrompt(startupAttemptId, this.world.name(), marker.since(), localSnapshotId, remoteSnapshotId);
        setPhase(Phase.PREPARING);
        return false;
    }

    private void publishIfNeeded(IntegratedServer server) {
        if (server == null) {
            return;
        }
        String customJoinAddress = CustomJoinAddressPolicy.normalize(this.customJoinAddressResolver.get());
        JoinTransportPolicy.Transport transport = JoinTransportPolicy.choose(
                customJoinAddress,
                this.transportPreference.get(),
                this.e4mcAvailable.getAsBoolean(),
                this.safraAvailable.getAsBoolean());
        switch (transport) {
            case FAIL_INVALID_ADDRESS -> {
                fail(SharedWorldText.string("screen.sharedworld.hosting_invalid_custom_address"), null);
                return;
            }
            case FAIL_NEEDS_E4MC_OR_SAFRA -> {
                fail(SharedWorldText.string("screen.sharedworld.hosting_needs_e4mc_or_custom_address"), null);
                return;
            }
            case FAIL_SAFRA_UNAVAILABLE -> {
                fail(SharedWorldText.string("screen.sharedworld.hosting_safra_unavailable"), null);
                return;
            }
            case E4MC, SAFRA -> customJoinAddress = null;
            case CUSTOM_ADDRESS -> {
            }
        }
        if (transport == JoinTransportPolicy.Transport.SAFRA) {
            // Safra's share code replaces e4mc's domain, and it arrives a moment after the world is
            // published. Pin the tracker first so an e4mc tunnel that opens in the meantime cannot
            // win the race and get reported to the backend as the join target.
            E4mcDomainTracker.pinPending();
        }
        if (!server.isPublished()) {
            setPhase(Phase.PUBLISHING);
            // A custom join address publishes on its port so guests can dial it
            // directly (VPN-style setups); otherwise any free port works, since
            // guests will go through the e4mc or Safra tunnel.
            int port = customJoinAddress != null
                    ? CustomJoinAddressPolicy.port(customJoinAddress)
                    : HttpUtil.getAvailablePort();
            // Shared World synchronizes playerdata, so late joiners must keep their stored
            // gamemode instead of inheriting a forced LAN publish mode.
            if (!link.sharedworld.versioned.ServerPublishCompat.publish(server, SharedWorldPublishedJoinModePolicy.publishGameMode(), port)) {
                fail(SharedWorldText.string("screen.sharedworld.hosting_publish_failed"), null);
                return;
            }
        }
        this.publishedServer = server;
        if (transport == JoinTransportPolicy.Transport.SAFRA) {
            // Same contract as the custom-address path: pin before entering the wait phase, so
            // driveJoinTargetAcquisition picks the share code up on the next tick.
            SafraTransport.startHosting(
                    server.getPort(),
                    this.world.name(),
                    code -> E4mcDomainTracker.pinJoinTarget(code),
                    error -> dispatchToMainThread(() -> fail(
                            SharedWorldText.string("screen.sharedworld.hosting_safra_failed")
                                    + (error.getMessage() == null ? "" : " " + error.getMessage()),
                            null)));
            setPhase(Phase.WAITING_FOR_E4MC);
        } else if (customJoinAddress != null) {
            // Pin before entering the wait phase: driveJoinTargetAcquisition
            // picks it up on the next tick and e4mc can never overwrite it.
            E4mcDomainTracker.pinJoinTarget(customJoinAddress);
            setPhase(Phase.WAITING_FOR_E4MC);
        } else {
            setPhase(Phase.WAITING_FOR_E4MC);
        }
    }

    private boolean isClientReadyForPublish(Minecraft minecraft) {
        return minecraft.player != null && minecraft.level != null && minecraft.getConnection() != null;
    }

    /**
     * Send the next authoritative heartbeat for the current host attempt.
     * Preconditions: The current HostAttemptContext still matches the active host epoch/token.
     * Postconditions: Success refreshes local liveness bookkeeping; failure is classified by
     * authority/error type.
     * Stale-work rule: Completion is ignored unless the callback still matches the current
     * HostAttemptContext.
     * Authority source: Backend runtime authority for the current host epoch/token.
     */
    private void heartbeat(String joinTarget) {
        heartbeat(joinTarget, false);
    }

    private void heartbeat(String joinTarget, boolean duringSnapshotUpload) {
        HostAttemptContext context = currentAttemptContext();
        if (context == null || !this.heartbeatInFlight.compareAndSet(0L, context.generation())) {
            return;
        }
        this.lastHeartbeatAttemptAt = System.currentTimeMillis();
        this.immediateHeartbeatRequested = false;
        String heartbeatJoinTarget = joinTarget == null || joinTarget.isBlank() ? null : joinTarget;
        CompletableFuture.runAsync(() -> {
            try {
                HostHeartbeatResponseDto response = this.apiClient.heartbeatHost(
                        context.worldId(),
                        context.runtimeEpoch(),
                        context.hostToken(),
                        heartbeatJoinTarget
                );
                dispatchToMainThread(() -> onHeartbeatSucceeded(context, response, heartbeatJoinTarget, duringSnapshotUpload));
            } catch (Exception exception) {
                dispatchToMainThread(() -> handleHeartbeatFailure(context, exception, duringSnapshotUpload));
            }
        }, this.backgroundExecutor).whenComplete((unused, error) -> dispatchToMainThread(() -> clearHeartbeatInFlight(context)));
    }

    private void confirmHostSession(String joinTarget) {
        heartbeat(joinTarget);
    }

    private boolean shouldAttemptHeartbeat(long now) {
        return HostLifecyclePolicy.shouldAttemptHeartbeat(
                now,
                this.lastHeartbeatAt,
                this.lastHeartbeatAttemptAt,
                this.heartbeatIntervalMs,
                HEARTBEAT_RETRY_INTERVAL_MS
        );
    }

    private boolean shouldSendStartupHeartbeat() {
        return this.world != null
                && HostLifecyclePolicy.shouldSendStartupHeartbeat(this.phase);
    }

    private void onHeartbeatSucceeded(
            HostAttemptContext context,
            HostHeartbeatResponseDto runtime,
            String joinTarget,
            boolean duringSnapshotUpload
    ) {
        if (!isCurrentAttempt(context)) {
            return;
        }
        if (runtime == null || runtime.runtimeEpoch() != context.runtimeEpoch()) {
            LOGGER.warn(
                    "SharedWorld heartbeat returned unexpected runtime for {} (phase={}, epoch={}, releaseActive={})",
                    context.worldId(),
                    runtime == null ? null : runtime.phase(),
                    runtime == null ? null : runtime.runtimeEpoch(),
                    this.coordinatedRelease != CoordinatedRelease.NONE
            );
            handleHostAuthorityLost(heartbeatAuthorityLossMessage(null, duringSnapshotUpload));
            return;
        }
        if ("host-finalizing".equals(runtime.phase())) {
            if (this.coordinatedRelease != CoordinatedRelease.NONE) {
                return;
            }
            LOGGER.warn(
                    "SharedWorld heartbeat unexpectedly reported host-finalizing without coordinated release for {}",
                    context.worldId()
            );
            handleHostAuthorityLost(heartbeatAuthorityLossMessage(null, duringSnapshotUpload));
            return;
        }
        if (!"host-starting".equals(runtime.phase()) && !"host-live".equals(runtime.phase())) {
            LOGGER.warn(
                    "SharedWorld heartbeat returned unexpected phase {} for {}",
                    runtime.phase(),
                    context.worldId()
            );
            handleHostAuthorityLost(heartbeatAuthorityLossMessage(null, duringSnapshotUpload));
            return;
        }
        this.lastHeartbeatAt = System.currentTimeMillis();
        this.heartbeatIntervalMs = link.sharedworld.util.ServerPacing.clampSuggestedInterval(
                runtime.suggestedHeartbeatIntervalMs(), HEARTBEAT_INTERVAL_MS, MAX_SUGGESTED_HEARTBEAT_INTERVAL_MS);
        this.autosaveIntervalMs = link.sharedworld.util.ServerPacing.clampSuggestedInterval(
                runtime.suggestedAutosaveIntervalMs(), AUTOSAVE_INTERVAL_MS, MAX_SUGGESTED_AUTOSAVE_INTERVAL_MS);
        if (this.consecutiveHeartbeatFailures > HEARTBEAT_FAILURES_BEFORE_WARNING && this.phase == Phase.RUNNING) {
        }
        this.consecutiveHeartbeatFailures = 0;
        String confirmedJoinTarget = runtime.joinTarget() == null || runtime.joinTarget().isBlank()
                ? joinTarget
                : runtime.joinTarget();
        if (this.phase == Phase.CONFIRMING_HOST
                && this.world != null
                && "host-live".equals(runtime.phase())
                && confirmedJoinTarget != null
                && confirmedJoinTarget.equals(this.publishedJoinTarget)) {
            this.lastAutosaveAt = this.lastHeartbeatAt;
            this.autosaveNotBefore = 0L;
            saveHostRecoveryMarker();
            this.gameRulesSync.rebaselineForNewLiveSession();
            SharedWorldDevSessionBridge.setHostingSharedWorld(true, this.world.ownerUuid());
            // A new live session may host a world the player has not hosted since the identity
            // repair landed, so allow it to run again for this session.
            this.playerDataIdentityMigrated = false;
            migratePlayerDataIdentitiesOnce();
            this.events.onHostSessionLive(this.world.id(), this.world.name());
            setPhase(Phase.RUNNING);
        }
        applyHeartbeatMemberships(runtime.memberships());
        this.gameRulesSync.applyHeartbeatSettings(runtime.settings(), runtime.settingsRevision());
        this.gameRulesSync.maybeRequestSnapshot(gameRulesAuthority(context));
    }

    /**
     * Keep the bridge's member command grants in sync with the heartbeat's
     * membership list, so owner-side permission toggles reach a live host within
     * one heartbeat interval. Guests can only connect after the first live
     * heartbeat published the join target, so seeding here is early enough.
     */
    private void applyHeartbeatMemberships(SharedWorldModels.HostHeartbeatMembershipDto[] memberships) {
        if (memberships == null || !SharedWorldDevSessionBridge.isHostingSharedWorld()) {
            return;
        }
        Map<String, MemberCommandGrant> grants = new LinkedHashMap<>();
        for (SharedWorldModels.HostHeartbeatMembershipDto membership : memberships) {
            if (membership == null || membership.playerUuid() == null || membership.playerUuid().isBlank()) {
                continue;
            }
            grants.put(
                    SharedWorldHostPermissionPolicy.commandGrantKey(membership.playerUuid()),
                    new MemberCommandGrant(membership.playerUuid(), membership.playerName(), membership.canUseCommands())
            );
        }
        if (!grants.equals(SharedWorldDevSessionBridge.hostedMemberGrants())) {
            SharedWorldDevSessionBridge.setHostedMemberGrants(grants);
            this.events.onHostedMemberPermissionsChanged();
        }
        SharedWorldMemberIdentities.update(memberships);
        migratePlayerDataIdentitiesOnce();
    }

    /**
     * Guests used to join unauthenticated, so their progress in a shared world lived under an
     * offline UUID while their own machine stored the same player under the account UUID. Now
     * that the hosted server authenticates logins, fold the offline files onto the canonical ones
     * once per host session — otherwise the fix itself would look like "new player, empty
     * inventory" to anyone who had already played.
     */
    private void migratePlayerDataIdentitiesOnce() {
        if (this.playerDataIdentityMigrated) {
            return;
        }
        IntegratedServer server = this.publishedServer;
        if (server == null) {
            return;
        }
        this.playerDataIdentityMigrated = true;
        try {
            Path worldDirectory = server.getWorldPath(LevelResource.ROOT);
            for (PlayerDataIdentityMigration.Migrated migrated : PlayerDataIdentityMigration.migrateInWorld(
                    worldDirectory, SharedWorldMemberIdentities.identities())) {
                LOGGER.info(
                        "SharedWorld repaired playerdata identity for {} ({} -> {}): {}",
                        migrated.playerName(), migrated.fromUuid(), migrated.toUuid(), migrated.files());
            }
        } catch (IOException exception) {
            LOGGER.warn("SharedWorld could not repair offline playerdata identities", exception);
        }
    }

    private void handleHeartbeatFailure(HostAttemptContext context, Exception exception, boolean duringSnapshotUpload) {
        if (!isCurrentAttempt(context)) {
            return;
        }
        if (SharedWorldApiClient.isDeletedWorldError(exception)) {
            this.events.onWorldDeleted();
            return;
        }
        if (SharedWorldApiClient.isMembershipRevokedError(exception)) {
            this.events.onMembershipRevoked();
            return;
        }
        if (SharedWorldApiClient.isHostNotActiveError(exception)) {
            handleHostAuthorityLost(heartbeatAuthorityLossMessage(exception, duringSnapshotUpload));
            return;
        }
        this.consecutiveHeartbeatFailures += 1;
        LOGGER.warn(duringSnapshotUpload ? "SharedWorld snapshot upload heartbeat failed" : "SharedWorld heartbeat failed", exception);
    }

    private String heartbeatAuthorityLossMessage(Exception exception, boolean duringSnapshotUpload) {
        // "Someone else took over" was a lie for a solo host whose own lease
        // lapsed; the backend now says which one happened.
        if (SharedWorldApiClient.isHostLeaseExpiredError(exception)) {
            return SharedWorldText.string(duringSnapshotUpload
                    ? "screen.sharedworld.hosting_lease_expired_upload"
                    : "screen.sharedworld.hosting_lease_expired");
        }
        if (duringSnapshotUpload) {
            return SharedWorldText.string("screen.sharedworld.hosting_lost_authority_upload");
        }
        return this.phase == Phase.CONFIRMING_HOST
                ? SharedWorldText.string("screen.sharedworld.hosting_lost_authority_confirm")
                : SharedWorldText.string("screen.sharedworld.hosting_lost_authority_live");
    }

    private void handleHostAuthorityLost(String message) {
        ActiveHostSession session = activeHostSession();
        SharedWorldReleaseCoordinator.HostAuthorityLossStage stage = HostLifecyclePolicy.authorityLossStage(this.phase);
        this.errorMessage = message;
        invalidateAsyncOperations();
        setPhase(Phase.ERROR);
        this.events.onHostAuthorityLost(session, stage, message);
    }

    /**
     * Capture and publish an autosave or initial snapshot for the current host attempt.
     * Preconditions: The current HostAttemptContext still owns the active hosted world.
     * Postconditions: The snapshot is uploaded or the failure is classified without letting stale
     * work mutate state.
     * Stale-work rule: Upload completions, progress, and cleanup only apply if the
     * HostAttemptContext is still current.
     * Authority source: Current HostAttemptContext plus backend upload authorization.
     */
    private void uploadSnapshot() {
        HostAttemptContext context = currentAttemptContext();
        if (context == null) {
            this.saveInFlight.set(0L);
            return;
        }
        setPhase(Phase.SAVING);
        CompletableFuture.runAsync(() -> {
            Path stagingDirectory = null;
            try {
                Minecraft minecraft = Minecraft.getInstance();
                IntegratedServer server = minecraft.getSingleplayerServer();
                stagingDirectory = this.snapshotCaptureCoordinator.capture(context.worldId(), server);
                this.syncAccess.uploadSnapshot(
                        context.worldId(),
                        stagingDirectory,
                        requireHostPlayerUuid(),
                        context.runtimeEpoch(),
                        context.hostToken(),
                        progress -> applySaveSyncProgress(context, progress)
                );
                dispatchToMainThread(() -> {
                    if (!isCurrentAttempt(context)) {
                        return;
                    }
                    this.lastAutosaveAt = System.currentTimeMillis();
                    clearAutosaveError();
                    // A release that began while this save was in flight owns the
                    // phase now; stomping RELEASING back to RUNNING would tear
                    // down the finalization progress guests are watching.
                    if (this.coordinatedRelease == CoordinatedRelease.NONE) {
                        setPhase(Phase.RUNNING);
                    }
                });
            } catch (Exception exception) {
                if (!isCurrentAttempt(context)) {
                    return;
                }
                if (SharedWorldApiClient.isDeletedWorldError(exception)) {
                    dispatchToMainThread(() -> {
                        if (isCurrentAttempt(context)) {
                            this.events.onWorldDeleted();
                        }
                    });
                    return;
                }
                if (SharedWorldApiClient.isMembershipRevokedError(exception)) {
                    dispatchToMainThread(() -> {
                        if (isCurrentAttempt(context)) {
                            this.events.onMembershipRevoked();
                        }
                    });
                    return;
                }
                if (SharedWorldApiClient.isHostNotActiveError(exception)) {
                    dispatchToMainThread(() -> {
                        if (isCurrentAttempt(context)) {
                            handleHostAuthorityLost(heartbeatAuthorityLossMessage(exception, true));
                        }
                    });
                    return;
                }
                LOGGER.warn("SharedWorld autosave failed", exception);
                // Sticky error state (C2): pre-0.4.2 a failing autosave loop
                // was one log line and a phase snap back to RUNNING; players
                // lost hours before learning nothing was saving. The state
                // survives until a save SUCCEEDS; recordAutosaveError decides
                // which failures reach chat and when.
                AutosaveFailureKind failureKind = classifyAutosaveFailure(exception);
                String stickyMessage = switch (failureKind) {
                    case DRIVE_FULL -> SharedWorldText.string("sharedworld.autosave_failed_storage_full");
                    case DRIVE_REAUTH -> SharedWorldText.string("sharedworld.autosave_failed_reauth");
                    case S3_UNAUTHORIZED -> SharedWorldText.string("sharedworld.autosave_failed_s3_unauthorized");
                    case GENERIC -> SharedWorldText.string("sharedworld.autosave_failed_generic", SharedWorldApiClient.friendlyErrorMessage(exception));
                };
                dispatchToMainThread(() -> {
                    if (!isCurrentAttempt(context)) {
                        return;
                    }
                    recordAutosaveError(stickyMessage, failureKind);
                    this.autosaveNotBefore = System.currentTimeMillis() + autosaveRetryDelayMs(failureKind, this.autosaveIntervalMs);
                    if (this.coordinatedRelease == CoordinatedRelease.NONE) {
                        setPhase(Phase.RUNNING);
                    }
                });
            } finally {
                if (stagingDirectory != null) {
                    try {
                        this.worldStore.deleteSnapshotStagingCopy(stagingDirectory);
                    } catch (Exception cleanupException) {
                        LOGGER.warn("SharedWorld failed to clean up snapshot staging copy", cleanupException);
                    }
                }
                dispatchToMainThread(() -> clearSaveInFlight(context));
            }
        }, this.backgroundExecutor);
    }

    /**
     * A full Drive, a dead Drive authorization and a bucket rejecting its
     * credentials never heal on their own; they stay broken until the host
     * acts, so they are announced immediately and with their own
     * instructions. Everything else may be a transient blip.
     */
    enum AutosaveFailureKind {
        GENERIC,
        DRIVE_FULL,
        DRIVE_REAUTH,
        S3_UNAUTHORIZED
    }

    static AutosaveFailureKind classifyAutosaveFailure(Throwable exception) {
        if (SharedWorldApiClient.isDriveStorageFullError(exception)) {
            return AutosaveFailureKind.DRIVE_FULL;
        }
        if (SharedWorldApiClient.isDriveReauthRequiredError(exception)) {
            return AutosaveFailureKind.DRIVE_REAUTH;
        }
        if (SharedWorldApiClient.isS3UnauthorizedError(exception)) {
            return AutosaveFailureKind.S3_UNAUTHORIZED;
        }
        return AutosaveFailureKind.GENERIC;
    }

    /**
     * How long a failed autosave waits before the next try. Before 0.5.3 the
     * retry came on the very next tick (lastAutosaveAt only moved on success):
     * one bucket rejecting its credentials drew about seventy upload-prepare
     * calls a minute for as long as the world stayed open. A transient failure
     * gets its next try after a minute; one only the host can fix waits out a
     * full autosave interval.
     */
    static long autosaveRetryDelayMs(AutosaveFailureKind kind, long autosaveIntervalMs) {
        if (kind == AutosaveFailureKind.GENERIC) {
            return Math.min(AUTOSAVE_FAILURE_RETRY_MS, autosaveIntervalMs);
        }
        return autosaveIntervalMs;
    }

    /**
     * Main thread. Chat policy for a failing autosave loop: Drive-full and
     * reauth failures are announced on first detection, generic ones only once
     * {@link #GENERIC_AUTOSAVE_ANNOUNCE_THRESHOLD} consecutive saves have
     * failed. While the episode lasts the warning repeats every
     * {@link #AUTOSAVE_REANNOUNCE_INTERVAL_MS}, and a change of failure kind
     * re-announces immediately so "backups failing" can escalate to "Drive is
     * full" without waiting out the reminder interval.
     */
    private void recordAutosaveError(String message, AutosaveFailureKind kind) {
        this.autosaveErrorMessage = message;
        this.consecutiveAutosaveFailures++;
        long now = System.currentTimeMillis();
        if (!shouldAnnounceAutosaveFailure(kind, this.consecutiveAutosaveFailures,
                this.lastAutosaveFailureAnnouncedAt, this.announcedAutosaveFailureKind, now)) {
            return;
        }
        this.lastAutosaveFailureAnnouncedAt = now;
        this.announcedAutosaveFailureKind = kind;
        announceInChat(message);
    }

    /** The pure announcement policy behind {@link #recordAutosaveError}. */
    static boolean shouldAnnounceAutosaveFailure(
            AutosaveFailureKind kind,
            int consecutiveFailures,
            long lastAnnouncedAt,
            AutosaveFailureKind announcedKind,
            long now
    ) {
        boolean announceWorthy = kind != AutosaveFailureKind.GENERIC
                || consecutiveFailures >= GENERIC_AUTOSAVE_ANNOUNCE_THRESHOLD;
        if (!announceWorthy) {
            return false;
        }
        return lastAnnouncedAt == 0L
                || kind != announcedKind
                || now - lastAnnouncedAt >= AUTOSAVE_REANNOUNCE_INTERVAL_MS;
    }

    /** Main thread. Clears the sticky state; announces recovery only if the failure had been announced. */
    private void clearAutosaveError() {
        boolean wasAnnounced = this.lastAutosaveFailureAnnouncedAt != 0L;
        boolean hadError = this.autosaveErrorMessage != null;
        resetAutosaveFailureTracking();
        if (hadError && wasAnnounced) {
            announceInChat(SharedWorldText.string("sharedworld.autosave_recovered"));
        }
    }

    private void resetAutosaveFailureTracking() {
        this.autosaveErrorMessage = null;
        this.consecutiveAutosaveFailures = 0;
        this.lastAutosaveFailureAnnouncedAt = 0L;
        this.announcedAutosaveFailureKind = null;
    }

    private static void announceInChat(String message) {
        link.sharedworld.versioned.ClientCompat.showChatMessage(Minecraft.getInstance(), Component.literal(message));
    }

    private void fail(String message, Throwable throwable) {
        if (this.startupCancelRequested) {
            return;
        }
        HostAttemptContext context = currentAttemptContext();
        this.errorMessage = throwable == null ? message : message + " " + throwable.getMessage();
        invalidateAsyncOperations();
        setPhase(Phase.ERROR);
        if (context != null) {
            releaseHostAsync(context.worldId(), context.runtimeEpoch(), context.hostToken(), "SharedWorld failed to release lease after startup error");
        }
    }

    /** Best-effort lease release off the main thread; a failure is logged, never surfaced. */
    private CompletableFuture<Void> releaseHostAsync(String worldId, long runtimeEpoch, String hostToken, String failureLog) {
        return CompletableFuture.runAsync(() -> {
            try {
                this.apiClient.releaseHost(worldId, false, runtimeEpoch, hostToken);
            } catch (Exception exception) {
                LOGGER.warn(failureLog, exception);
            }
        }, this.backgroundExecutor);
    }

    private String requireHostPlayerUuid() {
        if (this.hostPlayerUuid == null || this.hostPlayerUuid.isBlank()) {
            throw new IllegalStateException("SharedWorld host startup is missing the canonical host player UUID.");
        }
        return this.hostPlayerUuid;
    }

    private HostRecoveryRecord startupRecoveryRecord() {
        if (this.startupMode != StartupMode.ACKNOWLEDGED_UNCLEAN_SHUTDOWN || this.world == null) {
            return null;
        }
        RecoveryEligibility eligibility = evaluateRecoveryEligibility(this.world.id(), requireHostPlayerUuid(), this.runtimeEpoch - 1L);
        if (eligibility.outcome() != RecoveryEligibilityOutcome.RECOVER_LOCAL) {
            return null;
        }
        return eligibility.record();
    }

    private RecoveryEligibility evaluateRecoveryEligibility(String worldId, String hostPlayerUuid, long previousRuntimeEpoch) {
        if (worldId == null || worldId.isBlank() || hostPlayerUuid == null || hostPlayerUuid.isBlank()) {
            return new RecoveryEligibility(RecoveryEligibilityOutcome.FALLBACK_NO_MARKER, null);
        }
        if (this.events.hasPendingReleaseRecovery(worldId)) {
            return new RecoveryEligibility(RecoveryEligibilityOutcome.FALLBACK_PENDING_RELEASE, null);
        }
        HostRecoveryRecord record = this.hostRecoveryStore.load();
        if (record == null) {
            return new RecoveryEligibility(RecoveryEligibilityOutcome.FALLBACK_NO_MARKER, null);
        }
        if (!worldId.equals(record.worldId())) {
            return new RecoveryEligibility(RecoveryEligibilityOutcome.FALLBACK_NO_MARKER, null);
        }
        if (!hostPlayerUuid.equalsIgnoreCase(record.hostUuid())) {
            return new RecoveryEligibility(RecoveryEligibilityOutcome.FALLBACK_NO_MARKER, null);
        }
        this.worldStore.adoptLegacyWorkingCopy(worldId);
        if (!Files.exists(this.worldStore.workingCopy(worldId))) {
            return new RecoveryEligibility(RecoveryEligibilityOutcome.FALLBACK_NO_WORKING_COPY, record);
        }
        if (record.runtimeEpoch() != previousRuntimeEpoch) {
            return new RecoveryEligibility(RecoveryEligibilityOutcome.FALLBACK_STALE_EPOCH, record);
        }
        return new RecoveryEligibility(RecoveryEligibilityOutcome.RECOVER_LOCAL, record);
    }

    private void saveHostRecoveryMarker() {
        if (this.world == null || this.hostPlayerUuid == null || this.hostPlayerUuid.isBlank()) {
            return;
        }
        try {
            this.hostRecoveryStore.save(new HostRecoveryRecord(
                    this.world.id(),
                    this.world.name(),
                    this.hostPlayerUuid,
                    this.runtimeEpoch,
                    Instant.ofEpochMilli(this.lastHeartbeatAt == 0L ? System.currentTimeMillis() : this.lastHeartbeatAt).toString()
            ));
        } catch (Exception ignored) {
        }
    }

    private void setPhase(Phase phase) {
        this.phase = phase;
        this.phaseStartedAt = System.currentTimeMillis();
        this.progressState = switch (phase) {
            case PREPARING -> HostProgressStateFactory.startupIndeterminate("preparing_world", this.progressState);
            case OPENING_WORLD -> HostProgressStateFactory.startupIndeterminate("finishing_up", this.progressState);
            case PUBLISHING -> HostProgressStateFactory.startupIndeterminate("becoming_host", this.progressState);
            case WAITING_FOR_E4MC -> HostProgressStateFactory.startupIndeterminate("connecting", this.progressState);
            case CONFIRMING_HOST -> HostProgressStateFactory.startupIndeterminate("connecting", this.progressState);
            case RUNNING -> null;
            case CANCELLING -> HostProgressStateFactory.startupIndeterminate("finishing_up", this.progressState);
            case SAVING -> HostProgressStateFactory.savingIndeterminate("saving_world", this.progressState);
            case RELEASING -> releasingProgressState();
            case ERROR -> null;
            case IDLE -> null;
        };
        relayStartupProgressIfNeeded();
    }

    private void releaseHostLeaseAfterStartupCancel(HostAttemptContext context) {
        String worldId = context == null ? null : context.worldId();
        if (worldId == null) {
            this.cancelLeaseReleaseSettled = true;
            return;
        }
        releaseHostAsync(worldId, context.runtimeEpoch(), context.hostToken(), "SharedWorld failed to release host after startup cancel")
                .whenComplete((unused, error) -> dispatchToMainThread(() -> this.cancelLeaseReleaseSettled = true));
    }

    private HostAttemptContext currentAttemptContext() {
        if (!this.startupStarted.get() || this.world == null || this.phase == Phase.IDLE) {
            return null;
        }
        return new HostAttemptContext(
                this.hostSessionGeneration,
                this.startupAttemptId,
                this.world.id(),
                this.runtimeEpoch,
                this.hostToken
        );
    }

    private boolean isCurrentAttempt(HostAttemptContext context) {
        return context != null
                && this.startupStarted.get()
                && this.world != null
                && this.hostSessionGeneration == context.generation()
                && this.startupAttemptId == context.startupAttemptId()
                && this.world.id().equals(context.worldId())
                && this.runtimeEpoch == context.runtimeEpoch()
                && Objects.equals(this.hostToken, context.hostToken());
    }

    private HostGameRulesSync.Authority gameRulesAuthority(HostAttemptContext context) {
        return new HostGameRulesSync.Authority(
                context.worldId(),
                context.runtimeEpoch(),
                context.hostToken(),
                context.generation(),
                () -> isCurrentAttempt(context),
                () -> isCurrentAttempt(context)
                        && this.phase == Phase.RUNNING
                        && this.coordinatedRelease == CoordinatedRelease.NONE
        );
    }

    private void invalidateAsyncOperations() {
        this.hostSessionGeneration += 1L;
        this.heartbeatInFlight.set(0L);
        this.saveInFlight.set(0L);
        this.gameRulesSync.abandonInFlightPush();
    }

    private void clearHeartbeatInFlight(HostAttemptContext context) {
        if (context != null) {
            this.heartbeatInFlight.compareAndSet(context.generation(), 0L);
        }
    }

    private void clearSaveInFlight(HostAttemptContext context) {
        if (context != null) {
            this.saveInFlight.compareAndSet(context.generation(), 0L);
        }
    }

    private void dispatchToMainThread(Runnable runnable) {
        this.mainThreadExecutor.execute(runnable);
    }

    private void resetState() {
        String clearedWorldId = this.world == null ? null : this.world.id();
        this.worldOpenInFlight.set(false);
        this.phase = Phase.IDLE;
        this.world = null;
        this.hostPlayerUuid = null;
        this.cancelLeaseReleaseSettled = false;
        resetAttemptRuntimeState();
        this.startupStarted.set(false);
        this.progressState = null;
        this.runtimeEpoch = 0L;
        this.hostToken = null;
        this.startupMode = StartupMode.NORMAL;
        this.startupRecoveringLocalCrash = false;
        this.startupPublishingLocalChanges = false;
        this.pendingLocalChangesPrompt = null;
        E4mcDomainTracker.clear();
        SharedWorldDevSessionBridge.clearHostingSession();
        this.events.onHostStateCleared(clearedWorldId);
    }

    /** Per-attempt runtime bookkeeping shared by a fresh attempt and a full reset. */
    private void resetAttemptRuntimeState() {
        this.publishedJoinTarget = null;
        this.coordinatedRelease = CoordinatedRelease.NONE;
        this.errorMessage = null;
        this.lastHeartbeatAt = 0L;
        this.lastHeartbeatAttemptAt = 0L;
        this.immediateHeartbeatRequested = false;
        this.lastGameRulesLocalPollAt = 0L;
        this.consecutiveHeartbeatFailures = 0;
        this.lastAutosaveAt = 0L;
        this.autosaveNotBefore = 0L;
        // Without this, a failure episode announced in a previous session
        // would fake a "backups are working again" chat line in this one.
        resetAutosaveFailureTracking();
        this.heartbeatIntervalMs = HEARTBEAT_INTERVAL_MS;
        this.autosaveIntervalMs = AUTOSAVE_INTERVAL_MS;
        this.gameRulesSync.reset();
        this.startupProgressRelayActive = false;
        this.startupProgressRelay.reset();
        this.saveInFlight.set(0L);
        this.heartbeatInFlight.set(0L);
        this.startupCancelRequested = false;
        this.cancelDisconnectIssued.set(false);
    }

    private void applyStartupSyncProgress(long startupAttemptId, WorldSyncProgress progress) {
        if (!isActiveStartupAttempt(startupAttemptId)) {
            return;
        }
        // A startup upload is either a crash recovery or a local-changes publish;
        // anything else uploading at startup is reported as generic preparation.
        String localUploadPhase = this.startupRecoveringLocalCrash ? "recovering_local_world"
                : this.startupPublishingLocalChanges ? "uploading_local_changes"
                : null;
        this.progressState = switch (progress.stage()) {
            case WorldSyncCoordinator.STAGE_UPLOADING_CHANGED_FILES -> localUploadPhase == null
                    ? HostProgressStateFactory.startupIndeterminate("preparing_world", this.progressState)
                    : HostProgressStateFactory.startupDeterminate(localUploadPhase, progress.fraction(), this.progressState, progress.bytesDone(), progress.bytesTotal());
            case WorldSyncCoordinator.STAGE_FINALIZING_SNAPSHOT ->
                    HostProgressStateFactory.startupIndeterminate(localUploadPhase == null ? "preparing_world" : localUploadPhase, this.progressState);
            case WorldSyncCoordinator.STAGE_DOWNLOADING_CHANGED_FILES ->
                    HostProgressStateFactory.startupDeterminate("syncing_world", progress.fraction(), this.progressState, progress.bytesDone(), progress.bytesTotal());
            case WorldSyncCoordinator.STAGE_APPLYING_WORLD_UPDATE -> HostProgressStateFactory.startupIndeterminate("finishing_up", this.progressState);
            default -> HostProgressStateFactory.startupIndeterminate("preparing_world", this.progressState);
        };
        relayStartupProgressIfNeeded();
    }

    private void applySaveSyncProgress(HostAttemptContext context, WorldSyncProgress progress) {
        if (!isCurrentAttempt(context)) {
            return;
        }
        this.progressState = switch (progress.stage()) {
            case WorldSyncCoordinator.STAGE_UPLOADING_CHANGED_FILES ->
                    HostProgressStateFactory.savingDeterminate("saving_world", progress.fraction(), this.progressState, progress.bytesDone(), progress.bytesTotal());
            case WorldSyncCoordinator.STAGE_FINALIZING_SNAPSHOT -> HostProgressStateFactory.savingIndeterminate("finishing_up", this.progressState);
            default -> HostProgressStateFactory.savingIndeterminate("saving_world", this.progressState);
        };
        relayStartupProgressIfNeeded();
    }

    private SharedWorldProgressState releasingProgressState() {
        return HostProgressStateFactory.releasingState(
                this.coordinatedRelease == CoordinatedRelease.BACKEND_FINALIZING,
                this.progressState
        );
    }

    private void relayStartupProgressIfNeeded() {
        HostAttemptContext context = currentAttemptContext();
        if (context == null) {
            return;
        }
        SharedWorldProgressState state = this.progressState;
        boolean shouldRelay = state != null
                && this.phase != Phase.RUNNING
                && this.phase != Phase.SAVING
                && this.phase != Phase.ERROR
                && this.phase != Phase.IDLE
                && (this.phase != Phase.RELEASING || this.coordinatedRelease == CoordinatedRelease.BACKEND_FINALIZING);
        if (!shouldRelay) {
            if (this.startupProgressRelayActive) {
                this.startupProgressRelay.clear(progressRelayAuthority(context));
                this.startupProgressRelayActive = false;
            }
            return;
        }

        Double fraction = state.mode() == SharedWorldProgressState.ProgressMode.DETERMINATE ? state.targetFraction() : null;
        this.startupProgressRelayActive = true;
        this.startupProgressRelay.relay(
                progressRelayAuthority(context),
                new StartupProgressDto(
                        state.label().getString(),
                        state.mode() == SharedWorldProgressState.ProgressMode.DETERMINATE ? "determinate" : "indeterminate",
                        fraction,
                        null
                )
        );
    }

    public void relayCoordinatedReleaseProgress(SharedWorldProgressState progressState) {
        if (this.coordinatedRelease == CoordinatedRelease.NONE || progressState == null) {
            return;
        }
        this.progressState = progressState;
        relayStartupProgressIfNeeded();
    }

    public void clearCoordinatedReleaseProgress() {
        if (this.coordinatedRelease == CoordinatedRelease.NONE && this.phase != Phase.RELEASING && this.phase != Phase.ERROR) {
            return;
        }
        HostAttemptContext context = currentAttemptContext();
        if (context == null || !this.startupProgressRelayActive) {
            return;
        }
        this.startupProgressRelay.clear(progressRelayAuthority(context));
        this.startupProgressRelayActive = false;
    }

    private boolean isActiveStartupAttempt(long startupAttemptId) {
        return this.startupStarted.get() && !this.startupCancelRequested && this.startupAttemptId == startupAttemptId;
    }

    private HostStartupProgressRelayController.AuthorityContext progressRelayAuthority(HostAttemptContext context) {
        return new HostStartupProgressRelayController.AuthorityContext(
                context.worldId(),
                context.runtimeEpoch(),
                context.hostToken(),
                context.generation()
        );
    }

    /**
     * Whether the release coordinator currently owns this host session's shutdown,
     * and whether backend finalization has started. Once BACKEND_FINALIZING is
     * reached, heartbeats stop refreshing the host lease.
     */
    enum CoordinatedRelease {
        NONE,
        ACTIVE,
        BACKEND_FINALIZING
    }

    public enum Phase {
        IDLE,
        PREPARING,
        OPENING_WORLD,
        PUBLISHING,
        WAITING_FOR_E4MC,
        CONFIRMING_HOST,
        RUNNING,
        CANCELLING,
        SAVING,
        RELEASING,
        ERROR
    }

    public enum StartupMode {
        NORMAL,
        ACKNOWLEDGED_UNCLEAN_SHUTDOWN
    }

    public record ActiveHostSession(
            String worldId,
            String worldName,
            long runtimeEpoch,
            String hostToken,
            String joinTarget
    ) {
    }

    public record StartupView(
            boolean hasError,
            boolean complete,
            boolean canCancel,
            SharedWorldProgressState progressState,
            String errorMessage,
            LocalChangesPrompt localChangesPrompt
    ) {
    }

    /** Raised when unpublished local changes conflict with a shared copy that moved on; answered via {@link #resolveLocalChanges}. */
    public record LocalChangesPrompt(
            long startupAttemptId,
            String worldName,
            String since,
            String localSnapshotId,
            String remoteSnapshotId
    ) {
    }

    public enum LocalChangesDecision {
        UPLOAD_LOCAL,
        DISCARD_LOCAL
    }

    public record HostRecoveryRecord(
            String worldId,
            String worldName,
            String hostUuid,
            long runtimeEpoch,
            String updatedAt
    ) {
    }

    private record RecoveryEligibility(
            RecoveryEligibilityOutcome outcome,
            HostRecoveryRecord record
    ) {
    }

    private enum RecoveryEligibilityOutcome {
        RECOVER_LOCAL,
        FALLBACK_NO_MARKER,
        FALLBACK_NO_WORKING_COPY,
        FALLBACK_PENDING_RELEASE,
        FALLBACK_STALE_EPOCH
    }

    interface SyncAccess {
        Path ensureSynchronizedWorkingCopy(String worldId, String hostPlayerUuid, WorldSyncProgressListener progressListener) throws IOException, InterruptedException;

        /**
         * True when the working copy's packs differ from their last synced or
         * uploaded hashes. Defaults to the conservative answer: a decision
         * about overwriting local data must never assume "nothing to lose".
         */
        default boolean hasLocalChangesSinceBaseline(String worldId, Path worldDirectory, String hostPlayerUuid) throws IOException, InterruptedException {
            return true;
        }

        /** Returns null when the sync layer skipped an unchanged snapshot; the previous manifest stays valid. */
        SnapshotManifestDto uploadSnapshot(
                String worldId,
                Path worldDirectory,
                String hostPlayerUuid,
                long runtimeEpoch,
                String hostToken,
                WorldSyncProgressListener progressListener
        ) throws IOException, InterruptedException;
    }

    public interface HostRecoveryPersistence {
        HostRecoveryRecord load();

        void save(HostRecoveryRecord record) throws Exception;

        void clear();
    }

    interface WorldOpenController {
        /**
         * Opens the working copy on the render thread unless {@code stillWanted} is false by
         * then: a cancel can land between queueing the open and running it, and opening for a
         * cancelled attempt leaves the save locked for the next one.
         */
        void openExistingWorld(ManagedWorldStore worldStore, WorldSummaryDto world, Path worldDirectory, java.util.function.BooleanSupplier stillWanted);
    }

    private static final class WorldSyncAdapter implements SyncAccess {
        private final WorldSyncCoordinator coordinator;

        private WorldSyncAdapter(WorldSyncCoordinator coordinator) {
            this.coordinator = coordinator;
        }

        @Override
        public Path ensureSynchronizedWorkingCopy(String worldId, String hostPlayerUuid, WorldSyncProgressListener progressListener) throws IOException, InterruptedException {
            return this.coordinator.ensureSynchronizedWorkingCopy(worldId, hostPlayerUuid, progressListener);
        }

        @Override
        public boolean hasLocalChangesSinceBaseline(String worldId, Path worldDirectory, String hostPlayerUuid) throws IOException, InterruptedException {
            return this.coordinator.hasLocalChangesSinceBaseline(worldId, worldDirectory, hostPlayerUuid);
        }

        @Override
        public SnapshotManifestDto uploadSnapshot(
                String worldId,
                Path worldDirectory,
                String hostPlayerUuid,
                long runtimeEpoch,
                String hostToken,
                WorldSyncProgressListener progressListener
        ) throws IOException, InterruptedException {
            return this.coordinator.uploadSnapshot(worldId, worldDirectory, hostPlayerUuid, runtimeEpoch, hostToken, progressListener);
        }
    }

    private static final class MinecraftWorldOpenController implements WorldOpenController {
        private final java.util.concurrent.atomic.AtomicBoolean worldOpenInFlight;
        private final Runnable onVanillaCancel;

        private MinecraftWorldOpenController(java.util.concurrent.atomic.AtomicBoolean worldOpenInFlight, Runnable onVanillaCancel) {
            this.worldOpenInFlight = worldOpenInFlight;
            this.onVanillaCancel = onVanillaCancel;
        }

        @Override
        public void openExistingWorld(ManagedWorldStore worldStore, WorldSummaryDto world, Path worldDirectory, java.util.function.BooleanSupplier stillWanted) {
            Minecraft.getInstance().execute(() -> {
                if (!stillWanted.getAsBoolean()) {
                    return;
                }
                this.worldOpenInFlight.set(true);
                link.sharedworld.versioned.WorldOpenCompat.openExistingWorld(
                        Minecraft.getInstance(),
                        worldStore.levelSource(world.id()),
                        worldStore.levelId(world.id()),
                        () -> {
                            this.worldOpenInFlight.set(false);
                            if (stillWanted.getAsBoolean()) {
                                this.onVanillaCancel.run();
                            }
                        });
            });
        }
    }

    private record HostAttemptContext(
            long generation,
            long startupAttemptId,
            String worldId,
            long runtimeEpoch,
            String hostToken
    ) {
    }
}

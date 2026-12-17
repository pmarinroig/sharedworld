package link.sharedworld.devhelper.e2e;

import link.sharedworld.SharedWorldClient;
import link.sharedworld.SharedWorldDevSessionBridge;
import link.sharedworld.SharedWorldPlaySessionTracker;
import link.sharedworld.api.SharedWorldModels.WorldSummaryDto;
import link.sharedworld.host.MemberCommandGrant;
import link.sharedworld.host.SharedWorldHostingManager;
import link.sharedworld.integration.E4mcDomainTracker;
import link.sharedworld.screen.SharedWorldErrorScreen;
import link.sharedworld.screen.SharedWorldScreen;
import link.sharedworld.versioned.ClientCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.server.IntegratedServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Auto-drive for the hermetic two-client e2e. Inert unless
 * -Dsharedworld.e2e.role=host|guest is set (only the e2eHost/e2eGuest run
 * configs set it; the dev-helper jar never ships). The driver replaces the
 * human in the manual fake-host/fake-guest workflow: it presses the same
 * buttons on the same production screens and observes the same coordinators,
 * emitting a marker per phase for the orchestrator to assert on.
 */
public final class SharedWorldE2eDriver {
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld-e2e");

    private enum HostStep {
        WAIT_TITLE,
        OPEN_MAIN,
        BEGIN_CREATE,
        CREATE_NAVIGATE,
        CREATE_LINK_DRIVE,
        CREATE_SUBMIT,
        AWAIT_WORLD_LISTED,
        BEGIN_HOSTING,
        CANCEL_FIRST_HOSTING,
        AWAIT_CANCEL_COMPLETE,
        AWAIT_PUBLISH,
        AWAIT_HOST_LIVE,
        OP_DRILL_AWAIT_COMMAND,
        OP_DRILL_AWAIT_GRANT,
        OP_DRILL_AWAIT_DIFFICULTY,
        GAMERULE_DRILL_AWAIT_CHANGE,
        BAN_DRILL_AWAIT_COMMAND,
        BAN_DRILL_AWAIT_SURVIVAL,
        WHITELIST_DRILL_AWAIT_COMMAND,
        WHITELIST_DRILL_AWAIT_BLOCKED,
        OWNER_DEOP_DRILL_AWAIT_COMMAND,
        OWNER_DEOP_DRILL_AWAIT_REVOKED,
        OWNER_DEOP_DRILL_AWAIT_BLOCKED,
        OWNER_REOP_DRILL_AWAIT_COMMAND,
        OWNER_REOP_DRILL_AWAIT_RESTORED,
        OWNER_REOP_DRILL_AWAIT_EFFECT,
        SAVE_DRILL_AWAIT_COMMAND,
        SAVE_DRILL_AWAIT_SECOND_COMMAND,
        SAVE_DRILL_AWAIT_REFUSAL,
        AWAIT_SHUTDOWN_COMMAND,
        EXTENDED_SESSION,
        BIGWORLD_SESSION,
        DRIVE_FAILURE_SESSION,
        DRIVE_FAILURE_AWAIT_RECONNECT_SCREEN,
        DRIVE_FAILURE_RECONNECT_INTERACT,
        DRIVE_FAILURE_AWAIT_HUB,
        DRIVE_FAILURE_AWAIT_REHOST_GO,
        DRIVE_FAILURE_REHOST_AWAIT_LIVE,
        MODCOMPAT_SESSION,
        PROMO_SESSION,
        AWAIT_RELEASE_COMPLETE,
        AWAIT_EXIT
    }

    private enum GuestStep {
        WAIT_GO,
        WAIT_TITLE,
        OPEN_MAIN,
        AWAIT_WORLD_LISTED,
        BEGIN_JOIN,
        AWAIT_INGAME,
        AWAIT_COMMAND_DRILL,
        AWAIT_GAMERULE_DRILL,
        AWAIT_HOST_DEPARTURE,
        BIGWORLD_AWAIT_REHOST_GO,
        BIGWORLD_REHOST_BEGIN,
        BIGWORLD_REHOST_AWAIT_PUBLISH,
        BIGWORLD_REHOST_AWAIT_LIVE,
        BIGWORLD_SESSION,
        BIGWORLD_AWAIT_RELEASE_COMPLETE,
        EXTENDED_INGAME,
        EXTENDED_VERIFY_BLOCK,
        MODCOMPAT_INGAME,
        MODCOMPAT_SESSION,
        PROMO_SESSION,
        AWAIT_EXIT
    }

    /**
     * The ui-tour role walks every SharedWorld screen and saves a PNG of each
     * into the run dir's screenshots/ folder, so layout work can be reviewed
     * from actual renders instead of imagination. Driven by scripts/ui-tour.ts.
     */
    private enum TourStep {
        WAIT_TITLE,
        OPEN_HUB,
        SHOT_HUB_EMPTY,
        BEGIN_CREATE,
        SHOT_CREATE_CONNECT,
        PRESS_CONNECT,
        AWAIT_LINK_ADVANCE,
        SHOT_CREATE_WORLD,
        TO_DETAILS,
        SHOT_CREATE_DETAILS,
        SUBMIT_CREATE,
        AWAIT_INVITE,
        SHOT_INVITE,
        DONE_TO_HUB,
        SHOT_HUB_SELECTED,
        OPEN_EDIT,
        SHOT_EDIT_TAB,
        OPEN_REPLACE,
        SHOT_REPLACE,
        BACK_TO_HUB_FOR_SETTINGS,
        OPEN_SETTINGS,
        SHOT_SETTINGS_STORAGE,
        SHOT_SETTINGS_ADVANCED,
        SHOT_RECONNECT,
        HUB_WATCH,
        COMPLETE
    }

    private static final String[] TOUR_EDIT_TAB_SHOTS = {
            "08-edit-details", "09-edit-settings", "10-edit-backups", "11-edit-members",
            "12-edit-storage"
    };

    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private E2eMarkers markers;
    private E2eCommands commands;
    private String role;
    private String worldName;
    /**
     * The bigworld scenario (big-world-e2e.ts) trades the standard drills for
     * a command-driven session: hash-artifacts / mutate-big-file on the live
     * server's world, and a guest that re-hosts after the host departs.
     */
    private boolean bigWorld;
    /** Single-client Drive failure-UX scenario (drive-failure-e2e.ts). */
    private boolean driveFailure;
    /** Two-client S3 + custom-address + handoff + block-persistence scenario (extended-e2e.ts). */
    private boolean extended;
    /**
     * Mod-compat playtest (mod-compat-playtest.ts): both roles park in a
     * generic session that runs server commands, chats, adds Xaero's
     * waypoints and screenshots on request, and the guest re-hosts after the
     * handoff; the host run config may boot as a guest for the role swap.
     */
    private boolean modCompat;
    /** Promo footage scenario: choreography commands instead of drills (see PromoOps). */
    private boolean promo;
    private final PromoOps promoOps = new PromoOps();
    private boolean promoDepartureEmitted;
    private boolean promoJoinReleased;
    private String pendingXaeroWaypoint;
    private boolean s3LinkPressed;
    private boolean s3LinkUrlEmitted;
    /** Async block-drill result slot: null = pending, TRUE/FALSE = read outcome. */
    private final AtomicReference<Boolean> blockCheckResult = new AtomicReference<>();
    private String blockCheckLabel;
    /** Host place-block drill: retried until the async /setblock lands. */
    private net.minecraft.core.BlockPos pendingPlacePos;
    private long placeDeadlineMs;
    /**
     * When set, hosting goes through the SHIPPED custom-join-address path
     * (config store + publishMode + tracker pin) instead of the driver's
     * captureAssignedDomain injection; real 0.5.0 coverage.
     */
    private String customJoinPort;
    private boolean customJoinConfigured;
    private String bigFileRelative;
    private final AtomicBoolean bigWorldOpInFlight = new AtomicBoolean(false);

    private HostStep hostStep = HostStep.WAIT_TITLE;
    private GuestStep guestStep = GuestStep.WAIT_GO;
    private TourStep tourStep = TourStep.WAIT_TITLE;
    private int tourSettleTicks;
    private boolean tourEnvironmentScrolled;
    private int tourEditTabIndex;
    private final AtomicBoolean asyncInFlight = new AtomicBoolean(false);
    private final AtomicReference<WorldSummaryDto> targetWorld = new AtomicReference<>();
    /** The world this host driver created, for the drive-failure re-host leg. */
    private volatile String hostedWorldId;
    private boolean driveLinkPressed;
    private boolean driveLinkFetched;
    private boolean joinTargetInjected;
    private long drillSentAt;
    private boolean ownerDrillThunderBefore;
    private boolean cancelDrillDone;
    private boolean opDrillRequested;
    private boolean opDrillAwaitingGrants;
    private boolean sawErrorScreen;
    private boolean sawReconnectScreen;
    private int chatLinesSeen;
    private boolean chatProbeBroken;
    private boolean reconnectUrlFetched;
    private boolean reconnectClipboardArmed;
    private String clipboardAtReconnectPress;
    private boolean escBouncePending;
    private long escBounceAt;
    private int ticksInStep;

    /**
     * Loader-neutral arming: reads the -Dsharedworld.e2e.* contract and wires
     * the marker/command files. Returns false (inert) without a role. The
     * per-loader shim (Fabric: SharedWorldE2eDriverFabric; NeoForge: the
     * neoforge project's entrypoint) registers {@link #tick} on its own
     * end-of-client-tick event only when armed.
     */
    public boolean init() {
        this.role = System.getProperty("sharedworld.e2e.role");
        if (this.role == null || this.role.isBlank()) {
            return false;
        }
        String markerFile = System.getProperty("sharedworld.e2e.markerFile");
        if (markerFile == null || markerFile.isBlank()) {
            throw new IllegalStateException("sharedworld.e2e.role is set but sharedworld.e2e.markerFile is not.");
        }
        this.markers = new E2eMarkers(Path.of(markerFile));
        String commandFile = System.getProperty("sharedworld.e2e.commandFile");
        this.commands = new E2eCommands(commandFile == null || commandFile.isBlank() ? null : Path.of(commandFile));
        this.worldName = System.getProperty("sharedworld.e2e.worldName", "E2E Fixture");
        String scenario = System.getProperty("sharedworld.e2e.scenario", "");
        this.bigWorld = "bigworld".equals(scenario);
        this.driveFailure = "drive-failure".equals(scenario);
        this.extended = "extended".equals(scenario);
        this.modCompat = "modcompat".equals(scenario);
        this.promo = "promo".equals(scenario);
        this.customJoinPort = System.getProperty("sharedworld.e2e.customJoinPort");
        if (this.customJoinPort != null && this.customJoinPort.isBlank()) {
            this.customJoinPort = null;
        }
        this.bigFileRelative = System.getProperty("sharedworld.e2e.bigFile", "");
        if (this.bigWorld || this.driveFailure || this.extended || this.modCompat || this.promo) {
            // No cancel drill in these scenarios: bigworld's interesting
            // startup is the multi-GB upload, and the custom-join port must
            // not be re-bound straight out of TIME_WAIT after a cancel.
            this.cancelDrillDone = true;
        }
        this.markers.emit("driver-armed", this.role);
        // 0.3.0: surface the realtime channel's lifecycle as markers so the
        // orchestrator can assert real clients actually connect and push.
        link.sharedworld.SharedWorldClient.realtimeEvents().subscribe(
                new link.sharedworld.realtime.RealtimeEvents.Subscriber() {
                    @Override
                    public void onRealtimeConnectionChanged(boolean connected) {
                        SharedWorldE2eDriver.this.markers.emit(
                                connected ? "realtime-connected" : "realtime-disconnected", SharedWorldE2eDriver.this.role);
                    }

                    @Override
                    public void onRealtimeEvent(link.sharedworld.api.SharedWorldModels.RealtimeEventDto event) {
                        SharedWorldE2eDriver.this.markers.emit("realtime-event", event.kind() + " " + event.worldId());
                    }
                });
        return true;
    }

    public void tick(Minecraft minecraft) {
        try {
            this.reportErrorScreens(minecraft);
            if (this.driveFailure) {
                this.probeChat(minecraft);
            }
            if ("host".equals(this.role)) {
                this.tickHost(minecraft);
            } else if ("guest".equals(this.role)) {
                this.tickGuest(minecraft);
            } else if ("ui-tour".equals(this.role)) {
                this.tickUiTour(minecraft);
            }
            // Every ~15s without a step transition, report what the driver is
            // looking at so orchestrator timeouts are diagnosable from markers
            // alone.
            if (this.ticksInStep > 0 && this.ticksInStep % 300 == 0) {
                String screenName = ClientCompat.currentScreen(minecraft) == null ? "none" : ClientCompat.currentScreen(minecraft).getClass().getName();
                String step = "host".equals(this.role) ? this.hostStep.name()
                        : "guest".equals(this.role) ? this.guestStep.name()
                        : this.tourStep.name();
                this.markers.emit("stuck", step + " screen=" + screenName);
            }
        } catch (Exception exception) {
            LOGGER.error("e2e driver tick failed", exception);
            this.markers.emit("driver-exception", exception.toString());
        }
    }

    /** The connect-Drive button (any of its labels) is only visible on the wizard's connect step. */
    private static boolean onConnectDriveStep(Screen screen) {
        return WidgetAutomation.hasVisibleButton(screen, "screen.sharedworld.storage_link_google_drive")
                || WidgetAutomation.hasVisibleButton(screen, "screen.sharedworld.storage_get_new_link")
                || WidgetAutomation.hasVisibleButton(screen, "screen.sharedworld.storage_try_again");
    }

    private void reportErrorScreens(Minecraft minecraft) {
        boolean isErrorScreen = ClientCompat.currentScreen(minecraft) instanceof SharedWorldErrorScreen;
        if (isErrorScreen && !this.sawErrorScreen) {
            Screen screen = ClientCompat.currentScreen(minecraft);
            this.markers.emit("error-screen", screen.getTitle().getString() + ": " + errorScreenBody(screen));
        }
        this.sawErrorScreen = isErrorScreen;
        boolean isReconnectScreen =
                ClientCompat.currentScreen(minecraft) instanceof link.sharedworld.screen.ReleaseDriveReconnectScreen;
        if (isReconnectScreen && !this.sawReconnectScreen) {
            this.markers.emit("drive-reconnect-screen", ClientCompat.currentScreen(minecraft).getTitle().getString());
        }
        this.sawReconnectScreen = isReconnectScreen;
    }

    /**
     * SharedWorld's own warnings (autosave failures/recovery) are LOCAL chat
     * lines added straight to the HUD, so no network event fires; the list is
     * read via reflection (dev-only, default-bucket-pinned like the rest of
     * the driver). Newest-first; fresh lines are emitted oldest-first.
     */
    private void probeChat(Minecraft minecraft) {
        if (this.chatProbeBroken || minecraft.gui == null) {
            return;
        }
        try {
            // 26.3 moved the chat component from Gui onto Gui.hud.
            Object chatOwner = minecraft.gui;
            if (findNoArgMethod(chatOwner, "getChat") == null) {
                chatOwner = minecraft.gui.getClass().getField("hud").get(minecraft.gui);
            }
            Object chat = invokeFirstNoArg(chatOwner, "getChat");
            java.lang.reflect.Field field = chat.getClass().getDeclaredField("allMessages");
            field.setAccessible(true);
            java.util.List<?> all = (java.util.List<?>) field.get(chat);
            int size = all.size();
            if (size > this.chatLinesSeen) {
                for (int index = size - this.chatLinesSeen - 1; index >= 0; index--) {
                    Object message = all.get(index);
                    Object content = message.getClass().getMethod("content").invoke(message);
                    this.markers.emit("chat-line", ((net.minecraft.network.chat.Component) content).getString());
                }
                this.chatLinesSeen = size;
            }
        } catch (ReflectiveOperationException | RuntimeException exception) {
            this.chatProbeBroken = true;
            this.markers.emit("chat-probe-failed", exception.toString());
        }
    }

    /**
     * 0.5.0 custom join address: route hosting through the shipped config
     * path. The hosting manager pins the target itself, so the driver's
     * legacy injection becomes a no-op safety net.
     */
    private void configureCustomJoinAddress() {
        if (this.customJoinPort == null || this.customJoinConfigured) {
            return;
        }
        link.sharedworld.SharedWorldClientConfigStore.shared()
                .setCustomJoinAddress("127.0.0.1:" + this.customJoinPort);
        this.customJoinConfigured = true;
        this.markers.emit("custom-join-configured", "127.0.0.1:" + this.customJoinPort);
    }

    // ---------------------------------------------------------------- host

    /**
     * Answers the pre-hosting prompts the way a player who means to host does:
     * SharedWorld's environment warning, and vanilla's own prompts for a world from another
     * Minecraft version (back up first; on 26.x, join after the file migration).
     * Runs before the step logic on both roles, since a guest re-hosts after a handoff.
     */
    private void answerHostingPrompts(Minecraft minecraft) {
        net.minecraft.client.gui.screens.Screen screen = ClientCompat.currentScreen(minecraft);
        if (screen instanceof link.sharedworld.screen.HostEnvironmentWarningScreen
                && WidgetAutomation.pressButton(screen, "screen.sharedworld.env_host")) {
            this.markers.emit("environment-warning-accepted", null);
        } else if (screen instanceof net.minecraft.client.gui.screens.BackupConfirmScreen
                && WidgetAutomation.pressButton(screen, "selectWorld.backupJoinSkipButton")) {
            this.markers.emit("vanilla-backup-prompt-skipped", null);
        } else if (screen instanceof net.minecraft.client.gui.screens.ConfirmScreen
                && screen.getTitle().getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents title
                && "upgradeWorld.done".equals(title.getKey())
                && WidgetAutomation.pressButton(screen, "gui.yes")) {
            // 26.x: after migrating an older world's files, vanilla asks "join now?".
            this.markers.emit("vanilla-upgrade-join-confirmed", null);
        }
    }

    private void tickHost(Minecraft minecraft) {
        answerHostingPrompts(minecraft);
        HostStep before = this.hostStep;
        switch (this.hostStep) {
            case WAIT_TITLE -> {
                dismissOnboarding(minecraft);
                if (ClientCompat.currentScreen(minecraft) instanceof TitleScreen) {
                    this.hostStep = HostStep.OPEN_MAIN;
                }
            }
            case OPEN_MAIN -> {
                SharedWorldClient.openMainScreen(ClientCompat.currentScreen(minecraft));
                this.hostStep = HostStep.BEGIN_CREATE;
            }
            case BEGIN_CREATE -> {
                if (ClientCompat.currentScreen(minecraft) instanceof SharedWorldScreen screen
                        && WidgetAutomation.pressButton(screen, "screen.sharedworld.create")) {
                    this.hostStep = HostStep.CREATE_NAVIGATE;
                }
            }
            case CREATE_NAVIGATE -> {
                Screen screen = ClientCompat.currentScreen(minecraft);
                if (screen == null) {
                    return;
                }
                if (WidgetAutomation.hasActiveButton(screen, "screen.sharedworld.create_world")) {
                    this.hostStep = HostStep.CREATE_SUBMIT;
                    return;
                }
                // The wizard's connect step comes first now; its button is only
                // visible while that step is showing.
                if (onConnectDriveStep(screen)) {
                    this.hostStep = HostStep.CREATE_LINK_DRIVE;
                    return;
                }
                WidgetAutomation.pressButton(screen, "screen.sharedworld.next");
            }
            case CREATE_LINK_DRIVE -> {
                Screen screen = ClientCompat.currentScreen(minecraft);
                if (screen == null) {
                    return;
                }
                if (WidgetAutomation.hasActiveButton(screen, "screen.sharedworld.create_world")) {
                    this.hostStep = HostStep.CREATE_SUBMIT;
                    return;
                }
                if (!onConnectDriveStep(screen)) {
                    // Link completed and the wizard auto-advanced past the
                    // connect step; walk the remaining steps with Next.
                    this.hostStep = HostStep.CREATE_NAVIGATE;
                    return;
                }
                if (this.extended) {
                    // Extended scenario: the world lives on the S3 bucket. The
                    // orchestrator completes the browser form; the driver only
                    // surfaces the link URL (session + state ride in it).
                    if (!this.s3LinkPressed && WidgetAutomation.pressButton(screen, "screen.sharedworld.storage_link_s3")) {
                        this.s3LinkPressed = true;
                        this.markers.emit("s3-link-started", null);
                        return;
                    }
                    this.emitS3LinkUrlOnce(screen);
                    return;
                }
                if (!this.driveLinkPressed && WidgetAutomation.pressButton(screen, "screen.sharedworld.storage_link_google_drive")) {
                    this.driveLinkPressed = true;
                    this.markers.emit("drive-link-started", null);
                    return;
                }
                this.fetchDriveAuthUrlOnce(screen);
            }
            case CREATE_SUBMIT -> {
                Screen screen = ClientCompat.currentScreen(minecraft);
                if (screen != null && WidgetAutomation.pressButton(screen, "screen.sharedworld.create_world")) {
                    this.markers.emit("create-submitted", this.worldName);
                    this.hostStep = HostStep.AWAIT_WORLD_LISTED;
                }
            }
            case AWAIT_WORLD_LISTED -> {
                // A successful create lands on the share-code screen first.
                if (ClientCompat.currentScreen(minecraft) instanceof link.sharedworld.screen.SharedWorldInviteScreen inviteScreen) {
                    if (WidgetAutomation.pressButton(inviteScreen, "screen.sharedworld.done")) {
                        this.markers.emit("post-create-invite-shown", null);
                    }
                    return;
                }
                if (ClientCompat.currentScreen(minecraft) instanceof SharedWorldScreen) {
                    this.lookUpWorldByName(world -> {
                        this.hostedWorldId = world.id();
                        this.markers.emit("world-created", world.id());
                    });
                    WorldSummaryDto created = this.targetWorld.get();
                    if (created != null) {
                        this.configureCustomJoinAddress();
                        this.hostStep = HostStep.BEGIN_HOSTING;
                    }
                }
            }
            case BEGIN_HOSTING -> {
                WorldSummaryDto world = this.targetWorld.get();
                if (ClientCompat.currentScreen(minecraft) instanceof SharedWorldScreen screen && world != null) {
                    SharedWorldClient.sessionCoordinator().beginJoin(screen, world);
                    this.markers.emit("hosting-requested", world.id());
                    // First pass exercises the cancel drill (cancel mid-startup,
                    // then re-host); the second pass hosts for real.
                    this.hostStep = this.cancelDrillDone ? HostStep.AWAIT_PUBLISH : HostStep.CANCEL_FIRST_HOSTING;
                }
            }
            case CANCEL_FIRST_HOSTING -> {
                // The impatient-player drill: cancel the startup mid-flight. The
                // tiny fixture world usually opens before the next driver tick,
                // so this exercises the world-open cancellation branch (forced
                // disconnect + reset) that historically wedged in CANCELLING.
                if (SharedWorldClient.hostingManager().isStartupCancelable()) {
                    SharedWorldClient.hostingManager().cancelStartup();
                    this.markers.emit("hosting-cancel-requested", null);
                    this.hostStep = HostStep.AWAIT_CANCEL_COMPLETE;
                }
            }
            case AWAIT_CANCEL_COMPLETE -> {
                if (SharedWorldHostingManager.Phase.IDLE == SharedWorldClient.hostingManager().phase()
                        && minecraft.level == null
                        && !minecraft.hasSingleplayerServer()) {
                    this.markers.emit("hosting-cancelled", null);
                    this.cancelDrillDone = true;
                    // The forced disconnect landed on a vanilla screen; reopen
                    // the SharedWorld screen and host again.
                    SharedWorldClient.openMainScreen(ClientCompat.currentScreen(minecraft));
                    this.hostStep = HostStep.BEGIN_HOSTING;
                }
            }
            case AWAIT_PUBLISH -> {
                IntegratedServer server = minecraft.getSingleplayerServer();
                if (!this.joinTargetInjected && server != null && server.isPublished()) {
                    String joinTarget;
                    if (this.customJoinConfigured) {
                        // The shipped 0.5.0 path: publishIfNeeded already
                        // published on the configured port and pinned the
                        // target; nothing to inject.
                        joinTarget = "127.0.0.1:" + this.customJoinPort;
                    } else {
                        // The hermetic transport: stand in for e4mc's relay by
                        // injecting the LAN port as the join target. Everything
                        // downstream (confirm-host heartbeat, backend runtime,
                        // guest connect) runs the production path unchanged.
                        joinTarget = "127.0.0.1:" + server.getPort();
                        E4mcDomainTracker.captureAssignedDomain(joinTarget);
                    }
                    this.joinTargetInjected = true;
                    this.markers.emit("published", joinTarget);
                    this.hostStep = HostStep.AWAIT_HOST_LIVE;
                }
            }
            case AWAIT_HOST_LIVE -> {
                if (SharedWorldClient.hostingManager().phase() == SharedWorldHostingManager.Phase.RUNNING) {
                    this.markers.emit("host-live", this.targetWorld.get().id());
                    this.hostStep = this.bigWorld ? HostStep.BIGWORLD_SESSION
                            : this.driveFailure ? HostStep.DRIVE_FAILURE_SESSION
                            : this.extended ? HostStep.EXTENDED_SESSION
                            : this.modCompat ? HostStep.MODCOMPAT_SESSION
                            : this.promo ? HostStep.PROMO_SESSION
                            : HostStep.OP_DRILL_AWAIT_COMMAND;
                }
            }
            case BIGWORLD_SESSION -> {
                if (this.bigWorldSessionTick(minecraft)) {
                    if (ClientCompat.currentScreen(minecraft) == null) {
                        ClientCompat.setScreen(minecraft, new PauseScreen(true));
                    }
                    this.hostStep = HostStep.AWAIT_RELEASE_COMPLETE;
                }
            }
            case OP_DRILL_AWAIT_COMMAND -> {
                // The host (owner) grants the guest command permission through the
                // real in-game /op; the same chat-command path a player uses.
                if (minecraft.player == null) {
                    return;
                }
                if (!this.opDrillRequested && "op-drill".equals(this.commands.poll())) {
                    this.opDrillRequested = true;
                }
                if (this.opDrillRequested) {
                    // Member grants reach the host via heartbeat responses, so a
                    // just-joined guest may not be in the map yet; keep retrying
                    // under the orchestrator's timeout instead of failing on the
                    // first empty poll.
                    String guestName = firstNonOwnerMemberName();
                    if (guestName == null) {
                        if (!this.opDrillAwaitingGrants) {
                            this.opDrillAwaitingGrants = true;
                            this.markers.emit("op-drill-waiting", "no non-owner member in hosted grants yet");
                        }
                        return;
                    }
                    minecraft.player.connection.sendCommand("op " + guestName);
                    this.markers.emit("op-drill-sent", guestName);
                    this.hostStep = HostStep.OP_DRILL_AWAIT_GRANT;
                }
            }
            case OP_DRILL_AWAIT_GRANT -> {
                boolean granted = SharedWorldDevSessionBridge.hostedMemberGrants().values().stream()
                        .anyMatch(MemberCommandGrant::canUseCommands);
                if (granted) {
                    this.markers.emit("op-drill-granted", null);
                    this.hostStep = HostStep.OP_DRILL_AWAIT_DIFFICULTY;
                }
            }
            case OP_DRILL_AWAIT_DIFFICULTY -> {
                // Proof the grant is live: the guest's vanilla /difficulty took
                // effect on the integrated server.
                IntegratedServer server = minecraft.getSingleplayerServer();
                if (server != null && server.getWorldData().getDifficulty() == net.minecraft.world.Difficulty.HARD) {
                    this.markers.emit("difficulty-changed", "hard");
                    this.hostStep = HostStep.GAMERULE_DRILL_AWAIT_CHANGE;
                }
            }
            case GAMERULE_DRILL_AWAIT_CHANGE -> {
                // Gamerule persistence proof, local half: the guest's vanilla
                // /gamerule flipped keepInventory on the integrated server.
                // The hosting manager's next heartbeat snapshot reports it to
                // the backend; the orchestrator asserts that half against
                // GET /worlds/:id before allowing shutdown.
                IntegratedServer server = minecraft.getSingleplayerServer();
                if (server != null && Boolean.TRUE.equals(
                        link.sharedworld.host.WorldSettingsReader.readGameRules(server).get("keepInventory"))) {
                    this.markers.emit("gamerule-changed", "keepInventory=true");
                    this.hostStep = HostStep.BAN_DRILL_AWAIT_COMMAND;
                }
            }
            case BAN_DRILL_AWAIT_COMMAND -> {
                if (minecraft.player == null) {
                    return;
                }
                if ("ban-self-drill".equals(this.commands.poll())) {
                    // The field-reported footgun verbatim: the hosting owner types
                    // /ban on themselves. e4mc restores vanilla's ban on integrated
                    // servers; SharedWorld must reroute it into the membership ban,
                    // whose guards refuse owner and self targets; the session
                    // survives and no local banlist entry appears.
                    minecraft.player.connection.sendCommand("ban " + minecraft.player.getName().getString());
                    this.markers.emit("ban-drill-sent", null);
                    this.drillSentAt = System.currentTimeMillis();
                    this.hostStep = HostStep.BAN_DRILL_AWAIT_SURVIVAL;
                }
            }
            case BAN_DRILL_AWAIT_SURVIVAL -> {
                // The failure mode is the host being kicked out of its own
                // server; give a wrongly executed vanilla ban time to land,
                // then assert everything still stands.
                if (System.currentTimeMillis() - this.drillSentAt < 3_000L) {
                    return;
                }
                IntegratedServer server = minecraft.getSingleplayerServer();
                if (server == null || minecraft.player == null || minecraft.level == null) {
                    this.markers.emit("ban-drill-failed", "host lost its own server after self /ban");
                    return;
                }
                if (SharedWorldClient.hostingManager().phase() != SharedWorldHostingManager.Phase.RUNNING) {
                    this.markers.emit("ban-drill-failed", "hosting phase left RUNNING after self /ban");
                    return;
                }
                if (E2eVersionCompat.isBanned(server, minecraft.player)) {
                    this.markers.emit("ban-drill-failed", "vanilla banlist recorded the hosting player");
                    return;
                }
                this.markers.emit("ban-drill-survived", null);
                this.hostStep = HostStep.WHITELIST_DRILL_AWAIT_COMMAND;
            }
            case WHITELIST_DRILL_AWAIT_COMMAND -> {
                if (minecraft.player == null) {
                    return;
                }
                if ("whitelist-drill".equals(this.commands.poll())) {
                    // e4mc also restores vanilla /whitelist; enabling it on a
                    // hosted shared world would silently lock members out.
                    // The mutation must be refused and the flag stay off.
                    minecraft.player.connection.sendCommand("whitelist on");
                    this.markers.emit("whitelist-drill-sent", null);
                    this.drillSentAt = System.currentTimeMillis();
                    this.hostStep = HostStep.WHITELIST_DRILL_AWAIT_BLOCKED;
                }
            }
            case WHITELIST_DRILL_AWAIT_BLOCKED -> {
                if (System.currentTimeMillis() - this.drillSentAt < 3_000L) {
                    return;
                }
                IntegratedServer server = minecraft.getSingleplayerServer();
                if (server == null) {
                    this.markers.emit("whitelist-drill-failed", "server gone after /whitelist on");
                    return;
                }
                if (server.getPlayerList().isUsingWhitelist()) {
                    this.markers.emit("whitelist-drill-failed", "whitelist was enabled on a hosted shared world");
                    return;
                }
                this.markers.emit("whitelist-drill-blocked", null);
                this.hostStep = HostStep.OWNER_DEOP_DRILL_AWAIT_COMMAND;
            }
            case OWNER_DEOP_DRILL_AWAIT_COMMAND -> {
                // #40: the owner turns their own commands off with the real
                // in-game /deop; a vanilla admin command must then be refused.
                if (minecraft.player == null) {
                    return;
                }
                if ("owner-deop-drill".equals(this.commands.poll())) {
                    minecraft.player.connection.sendCommand("deop " + minecraft.player.getName().getString());
                    this.markers.emit("owner-deop-sent", null);
                    this.hostStep = HostStep.OWNER_DEOP_DRILL_AWAIT_REVOKED;
                }
            }
            case OWNER_DEOP_DRILL_AWAIT_REVOKED -> {
                IntegratedServer server = minecraft.getSingleplayerServer();
                if (minecraft.player == null || server == null || ownerCanUseCommands() != Boolean.FALSE) {
                    return;
                }
                this.ownerDrillThunderBefore = server.overworld().isThundering();
                minecraft.player.connection.sendCommand(ownerDrillWeatherCommand());
                this.drillSentAt = System.currentTimeMillis();
                this.markers.emit("owner-deop-revoked", null);
                this.hostStep = HostStep.OWNER_DEOP_DRILL_AWAIT_BLOCKED;
            }
            case OWNER_DEOP_DRILL_AWAIT_BLOCKED -> {
                if (System.currentTimeMillis() - this.drillSentAt < 3_000L) {
                    return;
                }
                IntegratedServer server = minecraft.getSingleplayerServer();
                if (server == null) {
                    this.markers.emit("owner-deop-drill-failed", "server gone after the owner's /weather");
                    return;
                }
                if (server.overworld().isThundering() != this.ownerDrillThunderBefore) {
                    this.markers.emit("owner-deop-drill-failed", "the owner ran /weather with their commands off");
                    return;
                }
                this.markers.emit("owner-deop-blocked", null);
                this.hostStep = HostStep.OWNER_REOP_DRILL_AWAIT_COMMAND;
            }
            case OWNER_REOP_DRILL_AWAIT_COMMAND -> {
                // With commands off the owner still manages members, so /op on
                // themselves gives the commands back.
                if (minecraft.player == null) {
                    return;
                }
                if ("owner-reop-drill".equals(this.commands.poll())) {
                    minecraft.player.connection.sendCommand("op " + minecraft.player.getName().getString());
                    this.markers.emit("owner-reop-sent", null);
                    this.hostStep = HostStep.OWNER_REOP_DRILL_AWAIT_RESTORED;
                }
            }
            case OWNER_REOP_DRILL_AWAIT_RESTORED -> {
                if (minecraft.player == null || ownerCanUseCommands() != Boolean.TRUE) {
                    return;
                }
                minecraft.player.connection.sendCommand(ownerDrillWeatherCommand());
                this.hostStep = HostStep.OWNER_REOP_DRILL_AWAIT_EFFECT;
            }
            case OWNER_REOP_DRILL_AWAIT_EFFECT -> {
                IntegratedServer server = minecraft.getSingleplayerServer();
                if (server != null && server.overworld().isThundering() != this.ownerDrillThunderBefore) {
                    this.markers.emit("owner-reop-restored", null);
                    this.hostStep = HostStep.SAVE_DRILL_AWAIT_COMMAND;
                }
            }
            case SAVE_DRILL_AWAIT_COMMAND -> {
                // /sharedworld save: the orchestrator watches the backend for
                // the backup it must upload right away.
                if (minecraft.player != null && "save-drill".equals(this.commands.poll())) {
                    minecraft.player.connection.sendCommand("sharedworld save");
                    this.markers.emit("save-drill-sent", null);
                    this.hostStep = HostStep.SAVE_DRILL_AWAIT_SECOND_COMMAND;
                }
            }
            case SAVE_DRILL_AWAIT_SECOND_COMMAND -> {
                // A second save inside the one-minute floor must not start.
                if (minecraft.player != null && "save-again-drill".equals(this.commands.poll())) {
                    minecraft.player.connection.sendCommand("sharedworld save");
                    this.drillSentAt = System.currentTimeMillis();
                    this.hostStep = HostStep.SAVE_DRILL_AWAIT_REFUSAL;
                }
            }
            case SAVE_DRILL_AWAIT_REFUSAL -> {
                if (SharedWorldClient.hostingManager().phase() == SharedWorldHostingManager.Phase.SAVING) {
                    this.markers.emit("save-drill-failed", "a second /sharedworld save started within a minute");
                    this.hostStep = HostStep.AWAIT_SHUTDOWN_COMMAND;
                    return;
                }
                if (System.currentTimeMillis() - this.drillSentAt >= 3_000L) {
                    this.markers.emit("save-again-refused", null);
                    this.hostStep = HostStep.AWAIT_SHUTDOWN_COMMAND;
                }
            }
            case AWAIT_SHUTDOWN_COMMAND -> {
                if ("shutdown".equals(this.commands.poll())) {
                    this.markers.emit("shutdown-received", null);
                    if (ClientCompat.currentScreen(minecraft) == null) {
                        ClientCompat.setScreen(minecraft, new PauseScreen(true));
                    }
                    this.hostStep = HostStep.AWAIT_RELEASE_COMPLETE;
                }
            }
            case EXTENDED_SESSION -> {
                if (this.pendingPlacePos != null) {
                    // /setblock executes asynchronously on the server thread;
                    // poll until the diamond shows up (or the deadline passes).
                    Boolean result = this.blockCheckResult.get();
                    if (this.blockCheckLabel == null) {
                        this.beginServerBlockCheck(minecraft, this.pendingPlacePos);
                    } else if (result != null) {
                        if (result) {
                            this.markers.emit("block-placed", this.blockCheckLabel);
                            this.pendingPlacePos = null;
                        } else if (System.currentTimeMillis() > this.placeDeadlineMs) {
                            this.markers.emit("block-place-failed", this.blockCheckLabel);
                            this.pendingPlacePos = null;
                        } else {
                            this.beginServerBlockCheck(minecraft, this.pendingPlacePos);
                        }
                    }
                    if (this.pendingPlacePos == null) {
                        this.blockCheckLabel = null;
                        this.blockCheckResult.set(null);
                    }
                    return;
                }
                String command = this.commands.poll();
                if (command == null) {
                    return;
                }
                if ("place-block".equals(command)) {
                    if (minecraft.player == null || minecraft.getSingleplayerServer() == null) {
                        this.markers.emit("driver-exception", "place-block with no player/server");
                        return;
                    }
                    net.minecraft.core.BlockPos pos = minecraft.player.blockPosition().above(20);
                    minecraft.player.connection.sendCommand(
                            "setblock " + pos.getX() + " " + pos.getY() + " " + pos.getZ() + " minecraft:diamond_block");
                    this.pendingPlacePos = pos;
                    this.placeDeadlineMs = System.currentTimeMillis() + 10_000L;
                    this.beginServerBlockCheck(minecraft, pos);
                } else if ("shutdown".equals(command)) {
                    this.markers.emit("shutdown-received", null);
                    if (ClientCompat.currentScreen(minecraft) == null) {
                        ClientCompat.setScreen(minecraft, new PauseScreen(true));
                    }
                    this.hostStep = HostStep.AWAIT_RELEASE_COMPLETE;
                } else {
                    this.markers.emit("driver-exception", "unknown extended command " + command);
                }
            }
            case DRIVE_FAILURE_SESSION -> {
                // Parked in-game while the orchestrator toggles /__test/drive-mode
                // and watches the chat-line markers; "shutdown" begins the
                // failing release.
                if ("shutdown".equals(this.commands.poll())) {
                    this.markers.emit("shutdown-received", null);
                    if (ClientCompat.currentScreen(minecraft) == null) {
                        ClientCompat.setScreen(minecraft, new PauseScreen(true));
                    }
                    this.hostStep = HostStep.DRIVE_FAILURE_AWAIT_RECONNECT_SCREEN;
                }
            }
            case DRIVE_FAILURE_AWAIT_RECONNECT_SCREEN -> {
                if (ClientCompat.currentScreen(minecraft) instanceof PauseScreen pauseScreen) {
                    WidgetAutomation.pressButton(pauseScreen, "menu.returnToMenu");
                    return;
                }
                if (ClientCompat.currentScreen(minecraft) instanceof link.sharedworld.screen.ReleaseDriveReconnectScreen) {
                    // reportErrorScreens already emitted drive-reconnect-screen.
                    this.screenshot(minecraft, "drive-reconnect-screen");
                    this.hostStep = HostStep.DRIVE_FAILURE_RECONNECT_INTERACT;
                } else if (ClientCompat.currentScreen(minecraft) instanceof SharedWorldErrorScreen) {
                    // A storage-full release parks on the plain error screen
                    // (Retry Saving plus the keep-changes escape hatch).
                    this.screenshot(minecraft, "release-error-screen");
                    this.hostStep = HostStep.DRIVE_FAILURE_RECONNECT_INTERACT;
                }
            }
            case DRIVE_FAILURE_AWAIT_HUB -> {
                // The escape hatch must land on the SharedWorld hub with no
                // release state left and the hosting manager back at idle.
                if (ClientCompat.currentScreen(minecraft) instanceof SharedWorldScreen
                        && SharedWorldClient.releaseCoordinator().view() == null
                        && SharedWorldClient.hostingManager().phase() == SharedWorldHostingManager.Phase.IDLE) {
                    this.markers.emit("left-to-hub", null);
                    this.hostStep = HostStep.DRIVE_FAILURE_AWAIT_REHOST_GO;
                }
            }
            case DRIVE_FAILURE_AWAIT_REHOST_GO -> {
                if (!"rehost-go".equals(this.commands.poll())) {
                    return;
                }
                this.markers.emit("rehost-go-received", null);
                String worldId = this.hostedWorldId;
                WorldSummaryDto world = SharedWorldClient.listState().cachedWorlds().stream()
                        .filter(candidate -> candidate.id().equals(worldId))
                        .findFirst()
                        .orElse(null);
                if (ClientCompat.currentScreen(minecraft) instanceof SharedWorldScreen screen && world != null) {
                    SharedWorldClient.sessionCoordinator().beginJoin(screen, world);
                    this.markers.emit("rehost-requested", world.id());
                    this.hostStep = HostStep.DRIVE_FAILURE_REHOST_AWAIT_LIVE;
                } else {
                    this.markers.emit("driver-exception", "rehost-go: hub not showing world " + worldId);
                }
            }
            case DRIVE_FAILURE_REHOST_AWAIT_LIVE -> {
                // The abandoned upload left an unclean-shutdown warning, so even
                // the same account is asked first; acknowledge it like a player
                // (own shutdown: a single Launch press, no second confirmation).
                if (ClientCompat.currentScreen(minecraft) instanceof link.sharedworld.screen.UncleanShutdownWarningScreen screen) {
                    if (WidgetAutomation.pressButton(screen, "screen.sharedworld.unclean_shutdown_launch")
                            || WidgetAutomation.pressButton(screen, "screen.sharedworld.unclean_shutdown_confirm_launch")) {
                        this.markers.emit("unclean-warning-acknowledged", null);
                    }
                    return;
                }
                // Custom join address is configured for this run, so nothing
                // to inject; the startup publishes the kept local changes first.
                if (SharedWorldClient.hostingManager().phase() == SharedWorldHostingManager.Phase.RUNNING) {
                    this.markers.emit("rehost-live", null);
                    this.hostStep = HostStep.DRIVE_FAILURE_SESSION;
                }
            }
            case DRIVE_FAILURE_RECONNECT_INTERACT -> {
                if (this.escBouncePending) {
                    if (System.currentTimeMillis() - this.escBounceAt < 500L) {
                        return;
                    }
                    this.escBouncePending = false;
                    boolean bounced = ClientCompat.currentScreen(minecraft) instanceof link.sharedworld.screen.ReleaseDriveReconnectScreen
                            || ClientCompat.currentScreen(minecraft) instanceof link.sharedworld.screen.SharedWorldSavingScreen
                            || ClientCompat.currentScreen(minecraft) instanceof SharedWorldErrorScreen;
                    this.markers.emit(bounced ? "esc-bounced" : "esc-escaped",
                            ClientCompat.currentScreen(minecraft) == null ? "none" : ClientCompat.currentScreen(minecraft).getClass().getSimpleName());
                    return;
                }
                if (SharedWorldClient.hostingManager().startupView().complete()) {
                    this.markers.emit("release-complete", null);
                    this.hostStep = HostStep.AWAIT_EXIT;
                    return;
                }
                this.fetchReconnectUrlFromClipboard(minecraft);
                String command = this.commands.poll();
                if (command == null) {
                    return;
                }
                switch (command) {
                    case "press-esc" -> {
                        if (ClientCompat.currentScreen(minecraft) != null) {
                            ClientCompat.currentScreen(minecraft).onClose();
                        }
                        this.escBouncePending = true;
                        this.escBounceAt = System.currentTimeMillis();
                    }
                    case "keep-and-leave" -> {
                        Screen screen = ClientCompat.currentScreen(minecraft);
                        if (screen != null
                                && WidgetAutomation.pressButton(screen, "screen.sharedworld.release_keep_changes_and_leave")) {
                            this.markers.emit("keep-and-leave-pressed", null);
                            this.hostStep = HostStep.DRIVE_FAILURE_AWAIT_HUB;
                        } else {
                            this.markers.emit("driver-exception",
                                    "keep-and-leave: button not found on "
                                            + (screen == null ? "none" : screen.getClass().getSimpleName()));
                        }
                    }
                    case "drive-reconnect" -> {
                        Screen screen = ClientCompat.currentScreen(minecraft);
                        // The create flow already left ITS auth URL on the
                        // clipboard; only a URL appearing after this press is
                        // the reconnect session's.
                        try {
                            this.clipboardAtReconnectPress = minecraft.keyboardHandler.getClipboard();
                        } catch (RuntimeException ignored) {
                            this.clipboardAtReconnectPress = "";
                        }
                        if (screen != null
                                && WidgetAutomation.pressButton(screen, "screen.sharedworld.account_reconnect")) {
                            this.reconnectClipboardArmed = true;
                            this.markers.emit("drive-reconnect-pressed", null);
                        } else {
                            this.markers.emit("driver-exception",
                                    "drive-reconnect: reconnect button not found on "
                                            + (screen == null ? "none" : screen.getClass().getSimpleName()));
                        }
                    }
                    default -> this.markers.emit("driver-exception", "unknown drive-failure command " + command);
                }
            }
            case MODCOMPAT_SESSION -> {
                if (this.modCompatSessionTick(minecraft)) {
                    this.hostStep = HostStep.AWAIT_RELEASE_COMPLETE;
                }
            }
            case PROMO_SESSION -> {
                if (this.promoOps.tick(minecraft, this.commands, this.markers)) {
                    if (ClientCompat.currentScreen(minecraft) == null) {
                        ClientCompat.setScreen(minecraft, new PauseScreen(true));
                    }
                    this.hostStep = HostStep.AWAIT_RELEASE_COMPLETE;
                }
            }
            case AWAIT_RELEASE_COMPLETE -> {
                if (ClientCompat.currentScreen(minecraft) instanceof PauseScreen pauseScreen) {
                    WidgetAutomation.pressButton(pauseScreen, "menu.returnToMenu");
                    return;
                }
                if (SharedWorldClient.hostingManager().startupView().complete()) {
                    this.markers.emit("release-complete", null);
                    this.hostStep = HostStep.AWAIT_EXIT;
                }
            }
            case AWAIT_EXIT -> {
                String exitCommand = this.commands.poll();
                if ("exit".equals(exitCommand)) {
                    this.markers.emit("exiting", null);
                    minecraft.stop();
                } else if (exitCommand != null && this.promo) {
                    // Promo: recording stop and screenshots after a release.
                    this.promoOps.handle(minecraft, exitCommand, this.markers);
                }
            }
        }
        this.trackStepProgress(before != this.hostStep, this.hostStep.name());
    }

    /**
     * The create screen stands in a browser's place in dev-mock OAuth mode:
     * the auth URL it receives is the backend's own callback, and one GET
     * completes the link (the screen's poller then flips to linked). The URL
     * is read from the screen's storageLink field on the tick thread;
     * reflection instead of the clipboard because GLFW clipboard access off
     * the render thread segfaults under X11.
     */
    private void fetchDriveAuthUrlOnce(Screen screen) {
        if (this.driveLinkFetched || !(screen instanceof link.sharedworld.screen.CreateSharedWorldScreen)) {
            return;
        }
        String authUrl;
        try {
            java.lang.reflect.Field field = screen.getClass().getDeclaredField("storageLink");
            field.setAccessible(true);
            Object storageLink = field.get(screen);
            if (storageLink == null) {
                return;
            }
            authUrl = (String) storageLink.getClass().getMethod("authUrl").invoke(storageLink);
        } catch (ReflectiveOperationException exception) {
            this.markers.emit("drive-link-failed", "storageLink reflection failed: " + exception);
            return;
        }
        if (authUrl == null || !authUrl.startsWith("http")) {
            return;
        }
        this.driveLinkFetched = true;
        CompletableFuture.runAsync(() -> {
            try {
                HttpResponse<String> response = this.httpClient.send(
                        HttpRequest.newBuilder(URI.create(authUrl)).timeout(Duration.ofSeconds(20)).GET().build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                this.markers.emit("drive-link-callback-fetched", "HTTP " + response.statusCode());
            } catch (Exception exception) {
                this.markers.emit("drive-link-failed", exception.toString());
            }
        }, SharedWorldClient.ioExecutor());
    }

    /**
     * Extended scenario: surface the S3 link form URL (the orchestrator
     * completes the form; a bare GET renders it without linking anything).
     */
    private void emitS3LinkUrlOnce(Screen screen) {
        if (this.s3LinkUrlEmitted || !(screen instanceof link.sharedworld.screen.CreateSharedWorldScreen)) {
            return;
        }
        try {
            java.lang.reflect.Field field = screen.getClass().getDeclaredField("storageLink");
            field.setAccessible(true);
            Object storageLink = field.get(screen);
            if (storageLink == null) {
                return;
            }
            String authUrl = (String) storageLink.getClass().getMethod("authUrl").invoke(storageLink);
            if (authUrl == null || !authUrl.contains("/storage/s3/link")) {
                return;
            }
            this.s3LinkUrlEmitted = true;
            this.markers.emit("s3-link-url", authUrl);
        } catch (ReflectiveOperationException exception) {
            this.markers.emit("drive-link-failed", "s3 link reflection failed: " + exception);
        }
    }

    private static net.minecraft.core.BlockPos parseBlockPos(String spec) {
        String[] parts = spec.split(",");
        if (parts.length != 3) {
            return null;
        }
        try {
            return new net.minecraft.core.BlockPos(
                    Integer.parseInt(parts[0].trim()),
                    Integer.parseInt(parts[1].trim()),
                    Integer.parseInt(parts[2].trim()));
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * Block reads belong on the server thread; the result lands in
     * blockCheckResult and finishPendingBlockCheck() emits it next tick.
     */
    private void beginServerBlockCheck(Minecraft minecraft, net.minecraft.core.BlockPos pos) {
        IntegratedServer server = minecraft.getSingleplayerServer();
        this.blockCheckResult.set(null);
        this.blockCheckLabel = pos.getX() + "," + pos.getY() + "," + pos.getZ();
        server.execute(() -> {
            boolean present = server.overworld().getBlockState(pos)
                    .is(net.minecraft.world.level.block.Blocks.DIAMOND_BLOCK);
            this.blockCheckResult.set(present);
        });
    }

    /** True while a block check is pending or just finished (marker emitted). */
    private boolean finishPendingBlockCheck(String presentMarker, String absentMarker) {
        if (this.blockCheckLabel == null) {
            return false;
        }
        Boolean result = this.blockCheckResult.get();
        if (result == null) {
            return true;
        }
        this.markers.emit(result ? presentMarker : absentMarker, this.blockCheckLabel);
        this.blockCheckLabel = null;
        this.blockCheckResult.set(null);
        return true;
    }

    /**
     * The reconnect screen copies its auth URL to the clipboard before the
     * browser attempt; in dev-mock OAuth mode one GET of that URL completes
     * the link. Clipboard reads happen here on the render thread (off-thread
     * GLFW clipboard access segfaults under X11).
     */
    private void fetchReconnectUrlFromClipboard(Minecraft minecraft) {
        if (this.reconnectUrlFetched || !this.reconnectClipboardArmed) {
            return;
        }
        String clipboard;
        try {
            clipboard = minecraft.keyboardHandler.getClipboard();
        } catch (RuntimeException exception) {
            return;
        }
        if (clipboard == null
                || clipboard.equals(this.clipboardAtReconnectPress)
                || !clipboard.startsWith("http")
                || !clipboard.contains("/storage/google/callback")) {
            return;
        }
        this.reconnectUrlFetched = true;
        String authUrl = clipboard;
        CompletableFuture.runAsync(() -> {
            try {
                HttpResponse<String> response = this.httpClient.send(
                        HttpRequest.newBuilder(URI.create(authUrl)).timeout(Duration.ofSeconds(20)).GET().build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                this.markers.emit("drive-reconnect-callback-fetched", "HTTP " + response.statusCode());
            } catch (Exception exception) {
                this.markers.emit("drive-link-failed", exception.toString());
            }
        }, SharedWorldClient.ioExecutor());
    }

    // ---------------------------------------------------------------- guest

    private void tickGuest(Minecraft minecraft) {
        answerHostingPrompts(minecraft);
        GuestStep before = this.guestStep;
        switch (this.guestStep) {
            case WAIT_GO -> {
                if (this.promo) {
                    // Promo: the idle guest already shoots title-screen footage
                    // (dead server entry on the multiplayer screen) before it joins.
                    this.promoOps.tickEffects(minecraft, this.markers);
                }
                String goCommand = this.commands.poll();
                if ("guest-go".equals(goCommand)) {
                    this.markers.emit("guest-go-received", null);
                    this.guestStep = GuestStep.WAIT_TITLE;
                } else if (goCommand != null && this.promo) {
                    this.promoOps.handle(minecraft, goCommand, this.markers);
                }
            }
            case WAIT_TITLE -> {
                dismissOnboarding(minecraft);
                if (ClientCompat.currentScreen(minecraft) instanceof TitleScreen) {
                    this.guestStep = GuestStep.OPEN_MAIN;
                }
            }
            case OPEN_MAIN -> {
                SharedWorldClient.openMainScreen(ClientCompat.currentScreen(minecraft));
                this.guestStep = GuestStep.AWAIT_WORLD_LISTED;
            }
            case AWAIT_WORLD_LISTED -> {
                if (ClientCompat.currentScreen(minecraft) instanceof SharedWorldScreen) {
                    this.lookUpWorldByName(world -> this.markers.emit("guest-sees-world", world.id()));
                    WorldSummaryDto seen = this.targetWorld.get();
                    if (seen != null) {
                        this.configureCustomJoinAddress();
                        this.guestStep = GuestStep.BEGIN_JOIN;
                    }
                }
            }
            case BEGIN_JOIN -> {
                if (this.promo && !this.promoJoinReleased) {
                    // Promo: hold on the Shared Worlds screen (footage) until join-go.
                    this.promoOps.tickEffects(minecraft, this.markers);
                    String held = this.commands.poll();
                    if ("join-go".equals(held)) {
                        this.promoJoinReleased = true;
                    } else if (held != null) {
                        this.promoOps.handle(minecraft, held, this.markers);
                    }
                    return;
                }
                WorldSummaryDto world = this.targetWorld.get();
                if (ClientCompat.currentScreen(minecraft) instanceof SharedWorldScreen screen && world != null) {
                    SharedWorldClient.sessionCoordinator().beginJoin(screen, world);
                    this.markers.emit("guest-join-requested", world.id());
                    this.guestStep = GuestStep.AWAIT_INGAME;
                }
            }
            case AWAIT_INGAME -> {
                SharedWorldPlaySessionTracker.ActiveWorldSession session = SharedWorldClient.playSessionTracker().currentSession();
                if (minecraft.level != null && session != null
                        && session.role() == SharedWorldPlaySessionTracker.SessionRole.GUEST) {
                    this.markers.emit("guest-ingame", session.worldId());
                    this.guestStep = this.bigWorld ? GuestStep.AWAIT_HOST_DEPARTURE
                            : this.extended ? GuestStep.EXTENDED_INGAME
                            : this.modCompat ? GuestStep.MODCOMPAT_INGAME
                            : this.promo ? GuestStep.PROMO_SESSION
                            : GuestStep.AWAIT_COMMAND_DRILL;
                }
            }
            case AWAIT_COMMAND_DRILL -> {
                if (minecraft.player == null) {
                    return;
                }
                if ("command-drill".equals(this.commands.poll())) {
                    // Freshly /op'ed by the host; a vanilla admin command must work.
                    minecraft.player.connection.sendCommand("difficulty hard");
                    this.markers.emit("guest-command-sent", "difficulty hard");
                    this.guestStep = GuestStep.AWAIT_GAMERULE_DRILL;
                }
            }
            case AWAIT_GAMERULE_DRILL -> {
                if (minecraft.player == null) {
                    return;
                }
                if ("gamerule-drill".equals(this.commands.poll())) {
                    // A managed gamerule changed in game must persist to the
                    // backend (the host reports it; see the orchestrator).
                    String command = "gamerule " + E2eVersionCompat.KEEP_INVENTORY_RULE + " true";
                    minecraft.player.connection.sendCommand(command);
                    this.markers.emit("guest-gamerule-sent", command);
                    this.guestStep = GuestStep.AWAIT_HOST_DEPARTURE;
                }
            }
            case AWAIT_HOST_DEPARTURE -> {
                if (minecraft.level == null || SharedWorldClient.playSessionTracker().currentSession() == null) {
                    String screenName = ClientCompat.currentScreen(minecraft) == null ? "none" : ClientCompat.currentScreen(minecraft).getClass().getSimpleName();
                    this.markers.emit("guest-observed-host-departure", screenName);
                    this.guestStep = this.bigWorld || this.extended
                            ? GuestStep.BIGWORLD_AWAIT_REHOST_GO
                            : GuestStep.AWAIT_EXIT;
                }
            }
            case BIGWORLD_AWAIT_REHOST_GO -> {
                String command = this.commands.poll();
                if ("rehost-go".equals(command)) {
                    this.markers.emit("rehost-go-received", null);
                    this.guestStep = GuestStep.BIGWORLD_REHOST_BEGIN;
                } else if ("exit".equals(command)) {
                    this.markers.emit("exiting", null);
                    minecraft.stop();
                }
            }
            case BIGWORLD_REHOST_BEGIN -> {
                // The departure rejoin flow may have auto-claimed the handoff and
                // started hosting already; only press buttons when it hasn't.
                if (SharedWorldClient.hostingManager().phase() != SharedWorldHostingManager.Phase.IDLE) {
                    this.markers.emit("rehost-requested", "auto-handoff");
                    this.guestStep = GuestStep.BIGWORLD_REHOST_AWAIT_PUBLISH;
                    return;
                }
                WorldSummaryDto world = this.targetWorld.get();
                if (ClientCompat.currentScreen(minecraft) instanceof SharedWorldScreen screen && world != null) {
                    SharedWorldClient.sessionCoordinator().beginJoin(screen, world);
                    this.markers.emit("rehost-requested", world.id());
                    this.guestStep = GuestStep.BIGWORLD_REHOST_AWAIT_PUBLISH;
                    return;
                }
                if (minecraft.level == null && this.ticksInStep % 40 == 0) {
                    SharedWorldClient.openMainScreen(ClientCompat.currentScreen(minecraft));
                }
            }
            case BIGWORLD_REHOST_AWAIT_PUBLISH -> {
                IntegratedServer server = minecraft.getSingleplayerServer();
                if (!this.joinTargetInjected && server != null && server.isPublished()) {
                    String joinTarget;
                    if (this.customJoinConfigured) {
                        // Extended: the guest re-hosts through ITS OWN shipped
                        // custom-join-address config; nothing to inject.
                        joinTarget = "127.0.0.1:" + this.customJoinPort;
                    } else {
                        joinTarget = "127.0.0.1:" + server.getPort();
                        E4mcDomainTracker.captureAssignedDomain(joinTarget);
                    }
                    this.joinTargetInjected = true;
                    this.markers.emit("published", joinTarget);
                    this.guestStep = GuestStep.BIGWORLD_REHOST_AWAIT_LIVE;
                }
            }
            case BIGWORLD_REHOST_AWAIT_LIVE -> {
                if (SharedWorldClient.hostingManager().phase() == SharedWorldHostingManager.Phase.RUNNING) {
                    this.markers.emit("rehost-live", null);
                    this.guestStep = this.extended ? GuestStep.EXTENDED_VERIFY_BLOCK
                            : this.modCompat ? GuestStep.MODCOMPAT_SESSION
                            : GuestStep.BIGWORLD_SESSION;
                }
            }
            case PROMO_SESSION -> {
                // The guest stays in this step across the host's departure and
                // its own takeover: the choreography drives every screen from
                // the command file; the departure marker is informational.
                if (!this.promoDepartureEmitted && minecraft.level == null
                        && SharedWorldClient.playSessionTracker().currentSession() == null) {
                    this.promoDepartureEmitted = true;
                    this.markers.emit("guest-observed-host-departure", PromoOps.screenName(minecraft));
                }
                if (this.promoOps.tick(minecraft, this.commands, this.markers)) {
                    if (ClientCompat.currentScreen(minecraft) == null) {
                        ClientCompat.setScreen(minecraft, new PauseScreen(true));
                    }
                    this.guestStep = GuestStep.BIGWORLD_AWAIT_RELEASE_COMPLETE;
                }
            }
            case EXTENDED_INGAME -> {
                // Pre-handoff: prove the placed block synced to this guest's
                // CLIENT view of the live world (check-block:x,y,z), then wait
                // for the host to leave.
                if (minecraft.level == null || SharedWorldClient.playSessionTracker().currentSession() == null) {
                    String screenName = ClientCompat.currentScreen(minecraft) == null ? "none" : ClientCompat.currentScreen(minecraft).getClass().getSimpleName();
                    this.markers.emit("guest-observed-host-departure", screenName);
                    this.guestStep = GuestStep.BIGWORLD_AWAIT_REHOST_GO;
                    return;
                }
                String command = this.commands.poll();
                if (command != null && command.startsWith("check-block:")) {
                    net.minecraft.core.BlockPos pos = parseBlockPos(command.substring("check-block:".length()));
                    if (pos == null || minecraft.level == null) {
                        this.markers.emit("driver-exception", "check-block unusable: " + command);
                        return;
                    }
                    boolean present = minecraft.level.getBlockState(pos)
                            .is(net.minecraft.world.level.block.Blocks.DIAMOND_BLOCK);
                    this.markers.emit(present ? "block-seen" : "block-not-seen", pos.toShortString());
                }
            }
            case EXTENDED_VERIFY_BLOCK -> {
                if (this.finishPendingBlockCheck("block-persisted", "block-missing")) {
                    return;
                }
                String command = this.commands.poll();
                if (command != null && command.startsWith("verify-block:")) {
                    net.minecraft.core.BlockPos pos = parseBlockPos(command.substring("verify-block:".length()));
                    if (pos == null || minecraft.getSingleplayerServer() == null) {
                        this.markers.emit("driver-exception", "verify-block unusable: " + command);
                        return;
                    }
                    this.beginServerBlockCheck(minecraft, pos);
                } else if ("shutdown".equals(command)) {
                    this.markers.emit("shutdown-received", null);
                    if (ClientCompat.currentScreen(minecraft) == null) {
                        ClientCompat.setScreen(minecraft, new PauseScreen(true));
                    }
                    this.guestStep = GuestStep.BIGWORLD_AWAIT_RELEASE_COMPLETE;
                }
            }
            case MODCOMPAT_INGAME -> {
                // Generic session as a guest; the host leaving ends it and the
                // orchestrator decides between re-hosting and exiting.
                if (minecraft.level == null || SharedWorldClient.playSessionTracker().currentSession() == null) {
                    String screenName = ClientCompat.currentScreen(minecraft) == null ? "none" : ClientCompat.currentScreen(minecraft).getClass().getSimpleName();
                    this.markers.emit("guest-observed-host-departure", screenName);
                    this.guestStep = GuestStep.BIGWORLD_AWAIT_REHOST_GO;
                    return;
                }
                this.modCompatSessionTick(minecraft);
            }
            case MODCOMPAT_SESSION -> {
                if (this.modCompatSessionTick(minecraft)) {
                    this.guestStep = GuestStep.BIGWORLD_AWAIT_RELEASE_COMPLETE;
                }
            }
            case BIGWORLD_SESSION -> {
                if (this.bigWorldSessionTick(minecraft)) {
                    if (ClientCompat.currentScreen(minecraft) == null) {
                        ClientCompat.setScreen(minecraft, new PauseScreen(true));
                    }
                    this.guestStep = GuestStep.BIGWORLD_AWAIT_RELEASE_COMPLETE;
                }
            }
            case BIGWORLD_AWAIT_RELEASE_COMPLETE -> {
                if (ClientCompat.currentScreen(minecraft) instanceof PauseScreen pauseScreen) {
                    WidgetAutomation.pressButton(pauseScreen, "menu.returnToMenu");
                    return;
                }
                if (SharedWorldClient.hostingManager().startupView().complete()) {
                    this.markers.emit("release-complete", null);
                    this.guestStep = GuestStep.AWAIT_EXIT;
                }
            }
            case AWAIT_EXIT -> {
                String exitCommand = this.commands.poll();
                if ("exit".equals(exitCommand)) {
                    this.markers.emit("exiting", null);
                    minecraft.stop();
                } else if (exitCommand != null && this.promo) {
                    // Promo: recording stop and screenshots after a release.
                    this.promoOps.handle(minecraft, exitCommand, this.markers);
                }
            }
        }
        this.trackStepProgress(before != this.guestStep, this.guestStep.name());
    }

    // ---------------------------------------------------------------- shared

    /**
     * The bigworld command loop, shared by the hosting host and the re-hosting
     * guest: hash-artifacts and mutate-big-file run async against the live
     * server's world dir (results arrive as markers); returns true when the
     * orchestrator asked for shutdown. Commands are never polled while an op
     * is in flight, so ops observe a quiescent file.
     */
    /**
     * Mod-compat session loop for either role. Commands: {@code server-cmd:<cmd>}
     * (sent as this player's chat command; the host is op on its own server),
     * {@code chat:<text>}, {@code xaero-waypoint:<name>:<initials>:<x>:<y>:<z>}
     * (Xaero's own add flow, confirmed on the next ticks), {@code screenshot:<label>},
     * and {@code shutdown}, which opens the pause menu and returns true so the
     * caller moves to the release wait.
     */
    private boolean modCompatSessionTick(Minecraft minecraft) {
        if (this.pendingXaeroWaypoint != null) {
            if (XaeroE2eOps.confirmAddWaypoint(minecraft)) {
                this.markers.emit("xaero-waypoint-added", this.pendingXaeroWaypoint);
                this.pendingXaeroWaypoint = null;
            }
            return false;
        }
        if (minecraft.player == null) {
            return false;
        }
        String command = this.commands.poll();
        if (command == null) {
            return false;
        }
        if (command.startsWith("server-cmd:")) {
            String serverCommand = command.substring("server-cmd:".length());
            minecraft.player.connection.sendCommand(serverCommand);
            this.markers.emit("server-cmd-sent", serverCommand);
        } else if (command.startsWith("chat:")) {
            String text = command.substring("chat:".length());
            minecraft.player.connection.sendChat(text);
            this.markers.emit("chat-sent", text);
        } else if (command.startsWith("xaero-waypoint:")) {
            String[] parts = command.substring("xaero-waypoint:".length()).split(":");
            try {
                if (parts.length != 5 || !XaeroE2eOps.isInstalled()) {
                    this.markers.emit("xaero-waypoint-failed", "unusable: " + command);
                } else if (XaeroE2eOps.beginAddWaypoint(parts[0], parts[1], Integer.parseInt(parts[2]), Integer.parseInt(parts[3]), Integer.parseInt(parts[4]))) {
                    this.pendingXaeroWaypoint = parts[0];
                } else {
                    this.markers.emit("xaero-waypoint-failed", "refused: " + command);
                }
            } catch (ReflectiveOperationException | RuntimeException exception) {
                this.markers.emit("xaero-waypoint-failed", exception.toString());
            }
        } else if (command.startsWith("screenshot:")) {
            this.screenshot(minecraft, command.substring("screenshot:".length()));
        } else if (command.startsWith("press-key:")) {
            // Simulates one press of a key binding by name (e.g. Xaero's
            // "gui.xaero_open_map"); the owning mod consumes the click on its
            // next tick exactly as for a real key press.
            String name = command.substring("press-key:".length());
            this.markers.emit(pressKeyMapping(minecraft, name) ? "key-pressed" : "key-missing", name);
        } else if (command.startsWith("scroll:")) {
            // Mouse wheel at the screen centre (Xaero's map zooms on scroll).
            double amount = Double.parseDouble(command.substring("scroll:".length()));
            if (ClientCompat.currentScreen(minecraft) != null) {
                E2eVersionCompat.scroll(ClientCompat.currentScreen(minecraft), minecraft.getWindow().getGuiScaledWidth() / 2.0, minecraft.getWindow().getGuiScaledHeight() / 2.0, amount);
            }
            this.markers.emit("scrolled", Double.toString(amount));
        } else if (command.startsWith("gui-scale:")) {
            // resizeDisplay became resizeGui in 26.3.
            minecraft.options.guiScale().set(Integer.parseInt(command.substring("gui-scale:".length())));
            try {
                invokeFirstNoArg(minecraft, "resizeDisplay", "resizeGui");
                this.markers.emit("gui-scaled", command.substring("gui-scale:".length()));
            } catch (ReflectiveOperationException exception) {
                this.markers.emit("gui-scale-failed", exception.toString());
            }
        } else if ("close-screen".equals(command)) {
            ClientCompat.setScreen(minecraft, null);
            this.markers.emit("screen-closed", null);
        } else if ("shutdown".equals(command)) {
            this.markers.emit("shutdown-received", null);
            if (ClientCompat.currentScreen(minecraft) == null) {
                ClientCompat.setScreen(minecraft, new PauseScreen(true));
            }
            return true;
        } else {
            this.markers.emit("driver-exception", "modcompat: unknown command " + command);
        }
        return false;
    }

    private static boolean pressKeyMapping(Minecraft minecraft, String name) {
        for (net.minecraft.client.KeyMapping mapping : minecraft.options.keyMappings) {
            if (!name.equals(mapping.getName())) {
                continue;
            }
            try {
                // Dev-only driver on the default bucket: Mojang names apply.
                java.lang.reflect.Field keyField = net.minecraft.client.KeyMapping.class.getDeclaredField("key");
                keyField.setAccessible(true);
                net.minecraft.client.KeyMapping.click((com.mojang.blaze3d.platform.InputConstants.Key) keyField.get(mapping));
                return true;
            } catch (ReflectiveOperationException | RuntimeException exception) {
                return false;
            }
        }
        return false;
    }

    private boolean bigWorldSessionTick(Minecraft minecraft) {
        if (this.bigWorldOpInFlight.get()) {
            return false;
        }
        String command = this.commands.poll();
        if (command == null) {
            return false;
        }
        switch (command) {
            case "hash-artifacts" -> this.runBigWorldOp(minecraft, "artifacts-hashed",
                    worldRoot -> BigWorldOps.hashArtifacts(worldRoot, this.bigFileRelative));
            case "mutate-big-file" -> this.runBigWorldOp(minecraft, "big-file-mutated",
                    worldRoot -> String.valueOf(BigWorldOps.mutateBigFile(worldRoot, this.bigFileRelative)));
            case "shutdown" -> {
                this.markers.emit("shutdown-received", null);
                return true;
            }
            default -> this.markers.emit("bigworld-unknown-command", command);
        }
        return false;
    }

    private interface BigWorldOp {
        String run(java.nio.file.Path worldRoot) throws Exception;
    }

    private void runBigWorldOp(Minecraft minecraft, String markerEvent, BigWorldOp op) {
        IntegratedServer server = minecraft.getSingleplayerServer();
        if (server == null) {
            this.markers.emit("bigworld-op-failed", markerEvent + ": no integrated server");
            return;
        }
        java.nio.file.Path worldRoot = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).normalize();
        this.bigWorldOpInFlight.set(true);
        CompletableFuture.runAsync(() -> {
            try {
                this.markers.emit(markerEvent, op.run(worldRoot));
            } catch (Exception exception) {
                this.markers.emit("bigworld-op-failed", markerEvent + ": " + exception);
            } finally {
                this.bigWorldOpInFlight.set(false);
            }
        }, SharedWorldClient.ioExecutor());
    }

    /** The owner's own command grant as the host last heard it; null before the first heartbeat. */
    private static Boolean ownerCanUseCommands() {
        String ownerUuid = SharedWorldDevSessionBridge.hostingSharedWorldOwnerUuid();
        MemberCommandGrant grant = ownerUuid == null ? null : SharedWorldDevSessionBridge.hostedMemberGrants()
                .get(link.sharedworld.host.SharedWorldHostPermissionPolicy.commandGrantKey(ownerUuid));
        return grant == null ? null : grant.canUseCommands();
    }

    /** A level-2 admin command whose effect the host can observe: flip the thunder. */
    private String ownerDrillWeatherCommand() {
        return this.ownerDrillThunderBefore ? "weather clear" : "weather thunder";
    }

    private static String firstNonOwnerMemberName() {
        String ownerUuid = SharedWorldDevSessionBridge.hostingSharedWorldOwnerUuid();
        for (MemberCommandGrant grant : SharedWorldDevSessionBridge.hostedMemberGrants().values()) {
            if (ownerUuid == null || !link.sharedworld.CanonicalPlayerIdentity.sameUuid(grant.playerUuid(), ownerUuid)) {
                return grant.playerName();
            }
        }
        return null;
    }

    private void lookUpWorldByName(java.util.function.Consumer<WorldSummaryDto> onFound) {
        // Refresh at most every 2 seconds and never concurrently.
        if (this.targetWorld.get() != null || this.ticksInStep % 40 != 0 || !this.asyncInFlight.compareAndSet(false, true)) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                List<WorldSummaryDto> worlds = SharedWorldClient.apiClient().listWorlds();
                worlds.stream()
                        .filter(world -> this.worldName.equals(world.name()))
                        .findFirst()
                        .ifPresent(world -> {
                            if (this.targetWorld.compareAndSet(null, world)) {
                                onFound.accept(world);
                            }
                        });
            } catch (Exception exception) {
                LOGGER.debug("e2e world lookup failed; will retry", exception);
            } finally {
                this.asyncInFlight.set(false);
            }
        }, SharedWorldClient.ioExecutor());
    }

    /** A fresh run dir boots into accessibility onboarding; continue past it. */
    // ---------------------------------------------------------------- ui tour

    private void tickUiTour(Minecraft minecraft) {
        TourStep before = this.tourStep;
        if (this.tourSettleTicks > 0) {
            this.tourSettleTicks--;
            return;
        }
        Screen screen = ClientCompat.currentScreen(minecraft);
        switch (this.tourStep) {
            case WAIT_TITLE -> {
                dismissOnboarding(minecraft);
                if (screen instanceof TitleScreen) {
                    this.tourStep = TourStep.OPEN_HUB;
                }
            }
            case OPEN_HUB -> {
                SharedWorldClient.openMainScreen(screen);
                this.settleThen(TourStep.SHOT_HUB_EMPTY, 40);
            }
            case SHOT_HUB_EMPTY -> {
                this.screenshot(minecraft, "01-hub-empty");
                this.settleThen(TourStep.BEGIN_CREATE, 10);
            }
            case BEGIN_CREATE -> {
                if (screen instanceof SharedWorldScreen hub && WidgetAutomation.pressButton(hub, "screen.sharedworld.create")) {
                    this.settleThen(TourStep.SHOT_CREATE_CONNECT, 30);
                }
            }
            case SHOT_CREATE_CONNECT -> {
                this.screenshot(minecraft, "02-create-connect");
                this.tourStep = TourStep.PRESS_CONNECT;
            }
            case PRESS_CONNECT -> {
                if (screen != null && WidgetAutomation.pressButton(screen, "screen.sharedworld.storage_link_google_drive")) {
                    this.tourStep = TourStep.AWAIT_LINK_ADVANCE;
                }
            }
            case AWAIT_LINK_ADVANCE -> {
                if (screen == null) {
                    return;
                }
                if (!onConnectDriveStep(screen)) {
                    this.settleThen(TourStep.SHOT_CREATE_WORLD, 20);
                    return;
                }
                this.fetchDriveAuthUrlOnce(screen);
            }
            case SHOT_CREATE_WORLD -> {
                this.emitListGeometry("wizard-list", screen);
                this.screenshot(minecraft, "03-create-world");
                this.tourStep = TourStep.TO_DETAILS;
            }
            case TO_DETAILS -> {
                if (screen != null && WidgetAutomation.pressButton(screen, "screen.sharedworld.next")) {
                    this.settleThen(TourStep.SHOT_CREATE_DETAILS, 20);
                }
            }
            case SHOT_CREATE_DETAILS -> {
                this.screenshot(minecraft, "04-create-details");
                this.tourStep = TourStep.SUBMIT_CREATE;
            }
            case SUBMIT_CREATE -> {
                if (screen != null && WidgetAutomation.pressButton(screen, "screen.sharedworld.create_world")) {
                    this.tourStep = TourStep.AWAIT_INVITE;
                }
            }
            case AWAIT_INVITE -> {
                if (screen instanceof link.sharedworld.screen.SharedWorldInviteScreen) {
                    this.settleThen(TourStep.SHOT_INVITE, 40);
                }
            }
            case SHOT_INVITE -> {
                this.screenshot(minecraft, "05-invite-created");
                this.tourStep = TourStep.DONE_TO_HUB;
            }
            case DONE_TO_HUB -> {
                if (screen != null && WidgetAutomation.pressButton(screen, "screen.sharedworld.done")) {
                    this.settleThen(TourStep.SHOT_HUB_SELECTED, 60);
                }
            }
            case SHOT_HUB_SELECTED -> {
                this.screenshot(minecraft, "06-hub-selected");
                this.tourStep = TourStep.OPEN_EDIT;
            }
            case OPEN_EDIT -> {
                if (screen instanceof SharedWorldScreen hub && WidgetAutomation.pressButton(hub, "screen.sharedworld.edit")) {
                    this.tourEditTabIndex = 0;
                    this.settleThen(TourStep.SHOT_EDIT_TAB, 40);
                }
            }
            case SHOT_EDIT_TAB -> {
                if (!(screen instanceof link.sharedworld.screen.EditSharedWorldScreen edit)) {
                    return;
                }
                this.screenshot(minecraft, TOUR_EDIT_TAB_SHOTS[this.tourEditTabIndex]);
                this.tourEditTabIndex++;
                if (this.tourEditTabIndex < TOUR_EDIT_TAB_SHOTS.length) {
                    edit.sharedworldSelectTab(this.tourEditTabIndex);
                    this.settleThen(TourStep.SHOT_EDIT_TAB, 20);
                } else {
                    edit.sharedworldSelectTab(0);
                    this.settleThen(TourStep.OPEN_REPLACE, 20);
                }
            }
            case OPEN_REPLACE -> {
                if (screen != null && WidgetAutomation.pressButton(screen, "screen.sharedworld.replace_world")) {
                    this.settleThen(TourStep.SHOT_REPLACE, 30);
                }
            }
            case SHOT_REPLACE -> {
                this.emitListGeometry("replace-list", screen);
                this.screenshot(minecraft, "07-replace");
                if (screen != null) {
                    WidgetAutomation.pressButton(screen, "gui.back");
                    // Back lands on the edit screen; leave it for the hub too.
                }
                this.settleThen(TourStep.BACK_TO_HUB_FOR_SETTINGS, 20);
            }
            case BACK_TO_HUB_FOR_SETTINGS -> {
                if (screen instanceof link.sharedworld.screen.EditSharedWorldScreen edit) {
                    WidgetAutomation.pressButton(edit, "gui.back");
                    return;
                }
                if (screen instanceof SharedWorldScreen) {
                    this.tourStep = TourStep.OPEN_SETTINGS;
                }
            }
            case OPEN_SETTINGS -> {
                if (screen instanceof SharedWorldScreen hub
                        && WidgetAutomation.pressButton(hub, "screen.sharedworld.settings")) {
                    // Settle long enough for both storage summaries to load.
                    this.settleThen(TourStep.SHOT_SETTINGS_STORAGE, 40);
                }
            }
            case SHOT_SETTINGS_STORAGE -> {
                this.screenshot(minecraft, "13-settings-storage");
                if (screen instanceof link.sharedworld.screen.SettingsScreen settings) {
                    settings.sharedworldSelectTab(1);
                }
                this.settleThen(TourStep.SHOT_SETTINGS_ADVANCED, 20);
            }
            case SHOT_SETTINGS_ADVANCED -> {
                this.screenshot(minecraft, "14-settings-advanced");
                this.tourStep = TourStep.SHOT_RECONNECT;
            }
            case SHOT_RECONNECT -> {
                // The Drive-reconnect screen only exists mid-release-failure;
                // for the layout shot it is constructed directly with the
                // production copy.
                ClientCompat.setScreen(minecraft, new link.sharedworld.screen.ReleaseDriveReconnectScreen(
                        screen,
                        net.minecraft.network.chat.Component.translatable("screen.sharedworld.release_error_title"),
                        net.minecraft.network.chat.Component.translatable("screen.sharedworld.release_upload_failed_reauth")));
                this.settleThen(TourStep.HUB_WATCH, 30);
            }
            case HUB_WATCH -> {
                if (screen instanceof link.sharedworld.screen.ReleaseDriveReconnectScreen reconnect) {
                    this.screenshot(minecraft, "15-release-drive-reconnect");
                    // Worst case for the host-start warning: a version upgrade plus a whole
                    // wrong modpack, long names included. Cancel lands back on settings.
                    java.util.List<String> mods = new java.util.ArrayList<>();
                    mods.add("A Mod With An Absurdly Long Display Name That Will Never Fit On One Row Of Any Screen");
                    mods.add("Dynamic Trees");
                    for (int i = 1; i <= 298; i++) {
                        mods.add("Pack Mod " + i);
                    }
                    ClientCompat.setScreen(minecraft, new link.sharedworld.screen.HostEnvironmentWarningScreen(
                            screen,
                            "A world name long enough to wrap the intro onto a second line on smaller windows",
                            new link.sharedworld.host.HostEnvironmentCheck.Changes("26.2", "26.3", false, mods),
                            () -> {
                            },
                            reconnect::onClose));
                    this.settleThen(TourStep.HUB_WATCH, 30);
                    return;
                }
                if (screen instanceof link.sharedworld.screen.HostEnvironmentWarningScreen warning) {
                    // Top of the list, then scrolled into the mod rows (long-name truncation).
                    if (!this.tourEnvironmentScrolled) {
                        this.screenshot(minecraft, "16-host-environment-warning");
                        E2eVersionCompat.scroll(warning, warning.width / 2.0, warning.height / 2.0, -2.0);
                        this.tourEnvironmentScrolled = true;
                        this.tourSettleTicks = 10;
                        return;
                    }
                    this.screenshot(minecraft, "17-host-environment-warning-scrolled");
                    warning.onClose();
                    return;
                }
                if (screen instanceof link.sharedworld.screen.SettingsScreen settings) {
                    // Closing the reconnect shot lands back here; return to the hub.
                    settings.onClose();
                    return;
                }
                if (screen instanceof link.sharedworld.screen.EditSharedWorldScreen edit) {
                    WidgetAutomation.pressButton(edit, "gui.back");
                    return;
                }
                if (screen instanceof SharedWorldScreen) {
                    // Sit on the hub through several auto-refresh cycles so the
                    // rebuild log (and a final shot) reveal any periodic flicker.
                    this.markers.emit("hub-watch-started", null);
                    this.settleThen(TourStep.COMPLETE, 300);
                }
            }
            case COMPLETE -> {
                this.screenshot(minecraft, "16-hub-watch");
                this.markers.emit("tour-complete", null);
                this.tourStep = TourStep.WAIT_TITLE;
                this.tourSettleTicks = Integer.MAX_VALUE;
            }
        }
        this.trackStepProgress(before != this.tourStep, this.tourStep.name());
    }

    /** The error screen's message, so a failure is diagnosable from the markers alone. */
    private static String errorScreenBody(Screen screen) {
        try {
            java.lang.reflect.Field field = SharedWorldErrorScreen.class.getDeclaredField("body");
            field.setAccessible(true);
            return ((net.minecraft.network.chat.Component) field.get(screen)).getString();
        } catch (ReflectiveOperationException exception) {
            return "(body unreadable: " + exception + ")";
        }
    }

    /** Layout diagnostics for the ui-tour: geometry of a screen's saveList field. */
    private void emitListGeometry(String label, Screen screen) {
        try {
            java.lang.reflect.Field field = screen.getClass().getDeclaredField("saveList");
            field.setAccessible(true);
            var list = (net.minecraft.client.gui.components.AbstractSelectionList<?>) field.get(screen);
            this.markers.emit(label, "rows=" + list.children().size() + " " + E2eVersionCompat.geometry(list));
        } catch (ReflectiveOperationException exception) {
            this.markers.emit(label, "reflection failed: " + exception);
        }
    }

    private void settleThen(TourStep next, int ticks) {
        this.tourStep = next;
        this.tourSettleTicks = ticks;
    }

    /**
     * Save the current frame as screenshots/<name>.png in the run dir. Looked up
     * reflectively: 26.3 dropped both Minecraft.getMainRenderTarget and
     * Screenshot.takeScreenshot, so there the shot reports shot-failed.
     */
    private void screenshot(Minecraft minecraft, String name) {
        java.util.function.Consumer<com.mojang.blaze3d.platform.NativeImage> onImage = image -> {
            try (image) {
                java.nio.file.Path directory = minecraft.gameDirectory.toPath().resolve("screenshots");
                java.nio.file.Files.createDirectories(directory);
                image.writeToFile(directory.resolve(name + ".png"));
                this.markers.emit("shot", name);
            } catch (Exception exception) {
                this.markers.emit("shot-failed", name + ": " + exception);
            }
        };
        try {
            Object renderTarget = invokeFirstNoArg(minecraft, "getMainRenderTarget");
            java.lang.reflect.Method take = java.util.Arrays.stream(net.minecraft.client.Screenshot.class.getMethods())
                    .filter(method -> method.getName().equals("takeScreenshot") && method.getParameterCount() == 2)
                    .findFirst()
                    .orElseThrow(() -> new NoSuchMethodException("Screenshot.takeScreenshot"));
            take.invoke(null, renderTarget, onImage);
        } catch (Exception exception) {
            this.markers.emit("shot-failed", name + ": " + exception);
        }
    }

    private static java.lang.reflect.Method findNoArgMethod(Object target, String name) {
        try {
            return target.getClass().getMethod(name);
        } catch (NoSuchMethodException exception) {
            return null;
        }
    }

    /** Invokes the first public no-arg method that exists under one of {@code names}. */
    private static Object invokeFirstNoArg(Object target, String... names) throws ReflectiveOperationException {
        for (String name : names) {
            java.lang.reflect.Method method = findNoArgMethod(target, name);
            if (method != null) {
                return method.invoke(target);
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + String.join("|", names));
    }

    private static void dismissOnboarding(Minecraft minecraft) {
        if (ClientCompat.currentScreen(minecraft) instanceof net.minecraft.client.gui.screens.AccessibilityOnboardingScreen onboarding) {
            WidgetAutomation.pressButton(onboarding, "gui.continue");
        }
    }

    private void trackStepProgress(boolean changed, String stepName) {
        if (changed) {
            this.markers.emit("step", stepName);
            this.ticksInStep = 0;
        } else {
            this.ticksInStep += 1;
        }
    }
}

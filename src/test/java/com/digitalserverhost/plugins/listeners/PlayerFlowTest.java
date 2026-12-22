package com.digitalserverhost.plugins.listeners;

import org.mockmc.mockmc.MockMC;
import org.mockmc.mockmc.ServerMock;
import org.mockmc.mockmc.entity.PlayerMock;
import com.digitalserverhost.plugins.MCDataBridge;
import com.digitalserverhost.plugins.managers.DatabaseManager;
import com.digitalserverhost.plugins.utils.PlayerData;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.net.InetAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PlayerFlowTest {

    private ServerMock server;

    @Mock
    private MCDataBridge mockPlugin;
    @Mock
    private DatabaseManager mockDatabaseManager;
    @Mock
    private Connection mockConnection;
    @Mock
    private PreparedStatement mockStatement;
    @Mock
    private ResultSet mockResultSet;

    private org.mockito.MockedStatic<com.digitalserverhost.plugins.utils.SchedulerUtils> mockedSchedulerUtils;

    @BeforeEach
    void setup() {
        MockitoAnnotations.openMocks(this);
        server = MockMC.mock();

        // Mock SchedulerUtils
        @SuppressWarnings("null")
        org.mockito.MockedStatic<com.digitalserverhost.plugins.utils.SchedulerUtils> staticMock = mockStatic(com.digitalserverhost.plugins.utils.SchedulerUtils.class);
        mockedSchedulerUtils = staticMock;
        mockedSchedulerUtils.when(com.digitalserverhost.plugins.utils.SchedulerUtils::isFolia).thenReturn(false);
        mockedSchedulerUtils.when(com.digitalserverhost.plugins.utils.SchedulerUtils::getScheduler).thenReturn(new com.digitalserverhost.plugins.utils.BukkitScheduler());
        mockedSchedulerUtils.when(com.digitalserverhost.plugins.utils.SchedulerUtils::getBridge).thenReturn(new com.digitalserverhost.plugins.utils.BukkitBridge());
        mockedSchedulerUtils.when(() -> com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntity(any(), any(), any())).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(2);
            runnable.run();
            return null;
        });
        mockedSchedulerUtils.when(() -> com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(any(), any())).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(1);
            runnable.run();
            return null;
        });
        mockedSchedulerUtils.when(() -> com.digitalserverhost.plugins.utils.SchedulerUtils.runLater(any(), any(), anyLong())).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(1);
            runnable.run();
            return null;
        });

        // stub generic plugin methods
        org.bukkit.configuration.file.FileConfiguration mockConfig = mock(org.bukkit.configuration.file.FileConfiguration.class);
        lenient().when(mockPlugin.getConfig()).thenReturn(mockConfig);
        lenient().when(mockConfig.getBoolean(anyString(), anyBoolean())).thenReturn(true);

        doReturn(true).when(mockPlugin).isEnabled();
        lenient().when(mockPlugin.getServer()).thenReturn(server);
        lenient().when(mockPlugin.getLogger()).thenReturn(Logger.getLogger("MCDataBridge"));
        lenient().when(mockPlugin.getServerId()).thenReturn("test-server");
        lenient().when(mockPlugin.getLockHeartbeatSeconds()).thenReturn(30);
        lenient().when(mockPlugin.isDebugMode()).thenReturn(true);
        lenient().when(mockPlugin.isSyncEnabled(anyString())).thenReturn(true);
        lenient().when(mockPlugin.isSyncEnabledNewFeature(anyString())).thenReturn(true);
        // Explicitly disable features that fail in MockBukkit environment
        lenient().when(mockPlugin.isSyncEnabledNewFeature("pdc")).thenReturn(false);
        lenient().when(mockPlugin.isSyncEnabledNewFeature("advancements")).thenReturn(false);
        lenient().when(mockPlugin.isSyncEnabledNewFeature("statistics")).thenReturn(false);
        lenient().when(mockPlugin.isSyncEnabledNewFeature("ender-chest")).thenReturn(false);
        lenient().when(mockPlugin.getIdentityMode()).thenReturn("HYBRID");
        lenient().when(mockPlugin.getSecuritySeed()).thenReturn("test-seed");
    }

    @AfterEach
    void tearDown() {
        if (mockedSchedulerUtils != null) {
            mockedSchedulerUtils.close();
        }
        MockMC.unmock();
    }

    @Test
    void testAsyncPlayerPreLogin_AcquireLockSuccess() throws Exception {
        // Prepare Helper Mocks
        when(mockPlugin.getServerId()).thenReturn("test-server");
        when(mockPlugin.isDebugMode()).thenReturn(true);
        // getLogger already stubbed

        // Setup Listener with mocks
        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);

        UUID uuid = UUID.randomUUID();
        AsyncPlayerPreLoginEvent event = new AsyncPlayerPreLoginEvent(
                "TestPlayer", InetAddress.getByName("127.0.0.1"), uuid, false);

        // Mocks for DB
        when(mockDatabaseManager.getTableName()).thenReturn("`player_data`");
        when(mockDatabaseManager.acquireLock(eq(uuid), anyString())).thenReturn(true);
        when(mockDatabaseManager.getConnection()).thenReturn(mockConnection);
        when(mockConnection.prepareStatement(anyString())).thenReturn(mockStatement);
        when(mockStatement.executeQuery()).thenReturn(mockResultSet);

        // Sequence:
        // 1. isLockOwner -> rs.next() = true, rs.getString("locking_server") =
        // "test-server"
        // 2. data load -> rs.next() = false (simulate new player)
        when(mockResultSet.next()).thenReturn(true).thenReturn(false);
        when(mockResultSet.getString("locking_server")).thenReturn("test-server");

        // Fire Event manual call
        listener.onAsyncPlayerPreLogin(event);

        // Verify
        assertEquals(AsyncPlayerPreLoginEvent.Result.ALLOWED, event.getLoginResult());
        verify(mockDatabaseManager).acquireLock(eq(uuid), anyString());
    }

    @Test
    void testPlayerJoinSchedulesHeartbeat() throws Exception {
        // Prepare Helper Mocks
        when(mockPlugin.getServerId()).thenReturn("test-server");
        when(mockPlugin.getLockHeartbeatSeconds()).thenReturn(30);

        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);

        lenient().when(mockDatabaseManager.acquireLock(any(UUID.class), anyString())).thenReturn(true);
        lenient().when(mockDatabaseManager.getTableName()).thenReturn("`player_data`");
        try {
            lenient().when(mockDatabaseManager.getConnection()).thenReturn(mockConnection);
            lenient().when(mockConnection.prepareStatement(anyString())).thenReturn(mockStatement);
            lenient().when(mockStatement.executeQuery()).thenReturn(mockResultSet);
            lenient().when(mockResultSet.next()).thenReturn(false);
        } catch (Exception _) {
            // Ignore setup errors in mock chaining
        }

        PlayerMock player = server.addPlayer();
        PlayerJoinEvent event = new PlayerJoinEvent(player, net.kyori.adventure.text.Component.text("Joined"));

        listener.onPlayerJoin(event);

        // Advance time to trigger heartbeat (30s * 20 = 600 ticks)
        server.getScheduler().performTicks(30 * 20L + 5);

        // Use timeout to verify async execution managed by MockBukkit's pool
        verify(mockDatabaseManager, timeout(2000).atLeastOnce()).updateLock(eq(player.getUniqueId()), anyString());
    }

    @Test
    void testSaveOnQuit() throws Exception {
        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);

        lenient().when(mockDatabaseManager.acquireLock(any(UUID.class), anyString())).thenReturn(true);
        lenient().when(mockDatabaseManager.getTableName()).thenReturn("`player_data`");
        lenient().when(mockDatabaseManager.getConnection()).thenReturn(mockConnection);
        lenient().when(mockConnection.prepareStatement(anyString())).thenReturn(mockStatement);
        lenient().when(mockStatement.executeQuery()).thenReturn(mockResultSet);
        lenient().when(mockResultSet.next()).thenReturn(false);

        PlayerMock player = server.addPlayer();

        when(mockDatabaseManager.saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(player.getUniqueId()), anyString(), any()))
                .thenReturn(true);

        PlayerQuitEvent event = new PlayerQuitEvent(player, net.kyori.adventure.text.Component.text("Quit"), org.bukkit.event.player.PlayerQuitEvent.QuitReason.DISCONNECTED);

        listener.onPlayerQuit(event);

        // Verify async save call with timeout
        verify(mockDatabaseManager, timeout(2000)).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(player.getUniqueId()),
                anyString(), any());
    }

    @Test
    void testLockCancellation() throws Exception {
        // Prepare Helper Mocks
        when(mockPlugin.getServerId()).thenReturn("test-server");
        when(mockPlugin.getLockHeartbeatSeconds()).thenReturn(30);

        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);

        // Setup passing checks
        lenient().when(mockDatabaseManager.acquireLock(any(UUID.class), anyString())).thenReturn(true);
        lenient().when(mockDatabaseManager.getTableName()).thenReturn("`player_data`");
        lenient().when(mockDatabaseManager.getConnection()).thenReturn(mockConnection);
        lenient().when(mockConnection.prepareStatement(anyString())).thenReturn(mockStatement);
        lenient().when(mockStatement.executeQuery()).thenReturn(mockResultSet);

        PlayerMock player = server.addPlayer();
        PlayerJoinEvent event = new PlayerJoinEvent(player, net.kyori.adventure.text.Component.text("Joined"));

        listener.onPlayerJoin(event);

        // 1. Advance time -> triggers heartbeat
        server.getScheduler().performTicks(30 * 20L + 50);
        verify(mockDatabaseManager, timeout(2000).atLeastOnce()).updateLock(eq(player.getUniqueId()), anyString());

        // Reset invocations to verify future calls cleanly
        clearInvocations(mockDatabaseManager);

        // 2. Quit -> triggers cancelHeartbeat (and save)
        PlayerQuitEvent quitEvent = new PlayerQuitEvent(player, net.kyori.adventure.text.Component.text("Quit"), org.bukkit.event.player.PlayerQuitEvent.QuitReason.DISCONNECTED);
        listener.onPlayerQuit(quitEvent);

        // Wait for save to complete (async)
        verify(mockDatabaseManager, timeout(2000)).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(player.getUniqueId()),
                anyString(), any());

        // 3. Advance time again -> Heartbeat should NOT run
        server.getScheduler().performTicks(30 * 20L + 50);

        // Verify updateLock was NEVER called after quit
        verify(mockDatabaseManager, never()).updateLock(eq(player.getUniqueId()), anyString());
    }

    @Test
    void testBlacklistedServerSkipsLock() throws Exception {
        // Prepare Helper Mocks
        when(mockPlugin.getServerId()).thenReturn("test-server");
        when(mockPlugin.isServerBlacklisted("test-server")).thenReturn(true);

        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);

        UUID uuid = UUID.randomUUID();
        AsyncPlayerPreLoginEvent event = new AsyncPlayerPreLoginEvent(
                "TestPlayer", InetAddress.getLoopbackAddress(), uuid, false);

        listener.onAsyncPlayerPreLogin(event);

        verify(mockDatabaseManager, never()).acquireLock(any(UUID.class), anyString());
    }

    @Test
    void testProxyMessageTriggersSaveAndSkipQuit() throws Exception {
        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);

        // Setup passing checks for save
        lenient().when(mockDatabaseManager.saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), any(UUID.class), anyString(), any()))
                .thenReturn(true);

        PlayerMock player = server.addPlayer();
        UUID uuid = player.getUniqueId();

        // Construct Plugin Message: "SaveAndRelease" + UUID
        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput out = com.google.common.io.ByteStreams.newDataOutput();
        out.writeUTF("SaveAndRelease");
        out.writeUTF(java.util.Objects.requireNonNull(uuid.toString(), "UUID string cannot be null"));
        byte[] message = out.toByteArray();

        // 1. Receive Message -> Triggers async save
        listener.onPluginMessageReceived("mc-data-bridge:main", player, message);

        verify(mockDatabaseManager, timeout(2000)).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(uuid), anyString(), any());

        // Clear invocations to verify Quit behavior
        clearInvocations(mockDatabaseManager);

        // 2. Quit Event -> Should be ignored due to switchingPlayers flag
        PlayerQuitEvent quitEvent = new PlayerQuitEvent(player, net.kyori.adventure.text.Component.text("Quit"), org.bukkit.event.player.PlayerQuitEvent.QuitReason.DISCONNECTED);
        listener.onPlayerQuit(quitEvent);

        // Verify save was NOT called again
        verify(mockDatabaseManager, never()).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(uuid), anyString(), any());
    }

    @Test
    void testItemDuplicationProtectionDuringSwitching() {
        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);
        PlayerMock player = server.addPlayer();
        UUID uuid = player.getUniqueId();

        // Initially not locked
        org.junit.jupiter.api.Assertions.assertFalse(listener.isPlayerLocked(uuid));

        // Trigger SaveAndRelease plugin message
        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput out = com.google.common.io.ByteStreams.newDataOutput();
        out.writeUTF("SaveAndRelease");
        out.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        listener.onPluginMessageReceived("mc-data-bridge:main", player, out.toByteArray());

        // Player should now be locked
        org.junit.jupiter.api.Assertions.assertTrue(listener.isPlayerLocked(uuid));

        // Simulate PlayerDropItemEvent
        org.bukkit.entity.Item itemMock = mock(org.bukkit.entity.Item.class);
        org.bukkit.event.player.PlayerDropItemEvent dropEvent = new org.bukkit.event.player.PlayerDropItemEvent(player, itemMock);
        listener.onPlayerDropItem(dropEvent);
        org.junit.jupiter.api.Assertions.assertTrue(dropEvent.isCancelled(), "PlayerDropItemEvent should be cancelled during server transfer");

        // Simulate PlayerInteractEvent
        org.bukkit.event.player.PlayerInteractEvent interactEvent = new org.bukkit.event.player.PlayerInteractEvent(player, org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK, null, null, org.bukkit.block.BlockFace.UP);
        listener.onPlayerInteract(interactEvent);
        org.junit.jupiter.api.Assertions.assertEquals(org.bukkit.event.Event.Result.DENY, interactEvent.useInteractedBlock(), "PlayerInteractEvent block result should be DENY during server transfer");
    }

    @Test
    void testCancelSwitchReacquiresLockAndUnfreezesPlayer() throws Exception {
        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);
        lenient().when(mockDatabaseManager.saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), any(UUID.class), anyString(), any()))
                .thenReturn(true);
        when(mockDatabaseManager.acquireLock(any(UUID.class), anyString())).thenReturn(true);
        when(mockDatabaseManager.acquireLockVersion(any(UUID.class), anyString())).thenReturn(5L);

        PlayerMock player = server.addPlayer();
        UUID uuid = player.getUniqueId();

        // 1. Proxy sends SaveAndRelease -> player is frozen on origin server
        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput saveOut = com.google.common.io.ByteStreams.newDataOutput();
        saveOut.writeUTF("SaveAndRelease");
        saveOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        listener.onPluginMessageReceived("mc-data-bridge:main", player, saveOut.toByteArray());

        org.junit.jupiter.api.Assertions.assertTrue(listener.isPlayerLocked(uuid), "Player should be locked during switch");
        verify(mockDatabaseManager, timeout(2000)).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(uuid), anyString(), any());

        // 2. Target server rejects connection -> Proxy sends CancelSwitch back to origin server
        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput cancelOut = com.google.common.io.ByteStreams.newDataOutput();
        cancelOut.writeUTF("CancelSwitch");
        cancelOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        listener.onPluginMessageReceived("mc-data-bridge:main", player, cancelOut.toByteArray());

        // 3. Backend re-acquires DB lock and unfreezes player
        verify(mockDatabaseManager, timeout(2000)).acquireLock(eq(uuid), anyString());
        long deadline = System.currentTimeMillis() + 2000L;
        while (listener.isPlayerLocked(uuid) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        org.junit.jupiter.api.Assertions.assertFalse(listener.isPlayerLocked(uuid), "Player should be unfrozen after CancelSwitch rollback");

        // 4. Subsequent PlayerDropItemEvent should no longer be blocked
        org.bukkit.entity.Item itemMock = mock(org.bukkit.entity.Item.class);
        org.bukkit.event.player.PlayerDropItemEvent dropEvent = new org.bukkit.event.player.PlayerDropItemEvent(player, itemMock);
        listener.onPlayerDropItem(dropEvent);
        org.junit.jupiter.api.Assertions.assertFalse(dropEvent.isCancelled(), "PlayerDropItemEvent should be allowed after rollback");
    }

    @Test
    void testStaleSwitchARollbackCannotInterfereWithSwitchB() throws Exception {
        // Use real background threads so Switch A rollback and Switch B overlap concurrently
        mockedSchedulerUtils.when(() -> com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(any(), any())).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(1);
            java.util.concurrent.CompletableFuture.runAsync(runnable);
            return null;
        });

        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);
        lenient().when(mockDatabaseManager.saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), any(UUID.class), anyString(), any()))
                .thenReturn(true);

        PlayerMock player = server.addPlayer();
        UUID uuid = player.getUniqueId();

        // Switch A starts (token = 1)
        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput saveOut = com.google.common.io.ByteStreams.newDataOutput();
        saveOut.writeUTF("SaveAndRelease");
        saveOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        byte[] saveMsg = saveOut.toByteArray();

        listener.onPluginMessageReceived("mc-data-bridge:main", player, saveMsg);
        verify(mockDatabaseManager, timeout(2000)).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(uuid), anyString(), any());

        // When Switch A's rollback enters acquireLock, Switch B starts and replaces the switch token
        java.util.concurrent.CountDownLatch acquireEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch switchBStarted = new java.util.concurrent.CountDownLatch(1);
        when(mockDatabaseManager.acquireLock(eq(uuid), anyString())).thenAnswer(inv -> {
            acquireEntered.countDown();
            switchBStarted.await(2, java.util.concurrent.TimeUnit.SECONDS);
            return true;
        });
        when(mockDatabaseManager.acquireLockVersion(eq(uuid), anyString())).thenReturn(6L);

        // Start Switch A rollback (token = 1)
        listener.rollbackFailedSwitch(player, 1L, "stale switch A");
        org.junit.jupiter.api.Assertions.assertTrue(acquireEntered.await(2, java.util.concurrent.TimeUnit.SECONDS));

        // Switch B starts while Switch A rollback is in flight (token = 2)
        listener.onPluginMessageReceived("mc-data-bridge:main", player, saveMsg);
        switchBStarted.countDown();

        // Switch A must release the stale lock it acquired and MUST NOT unfreeze Switch B
        verify(mockDatabaseManager, timeout(2000)).releaseLock(eq(uuid), anyString());
        org.junit.jupiter.api.Assertions.assertTrue(listener.isPlayerLocked(uuid),
                "Stale Switch A rollback must not remove Switch B's lock marker");
    }

    @Test
    void testRollbackFailsClosedWhenSaveTimesOut() throws Exception {
        // Use real background threads for async work, and dispatch entity tasks back to the server main thread
        mockedSchedulerUtils.when(() -> com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(any(), any())).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(1);
            java.util.concurrent.CompletableFuture.runAsync(runnable);
            return null;
        });
        mockedSchedulerUtils.when(() -> com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntity(any(), any(), any())).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(2);
            server.getScheduler().runTask(mockPlugin, runnable);
            return null;
        });

        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);
        listener.setSaveCompletionWaitMsForTest(150L);

        java.util.concurrent.CountDownLatch saveStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch blockSave = new java.util.concurrent.CountDownLatch(1);
        when(mockDatabaseManager.saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), any(UUID.class), anyString(), any()))
                .thenAnswer(inv -> {
                    saveStarted.countDown();
                    blockSave.await(2, java.util.concurrent.TimeUnit.SECONDS);
                    return true;
                });

        PlayerMock player = server.addPlayer();
        UUID uuid = player.getUniqueId();

        try {
            // Start SaveAndRelease whose async DB save hangs longer than saveCompletionWaitMs
            @SuppressWarnings("UnstableApiUsage")
            com.google.common.io.ByteArrayDataOutput saveOut = com.google.common.io.ByteStreams.newDataOutput();
            saveOut.writeUTF("SaveAndRelease");
            saveOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
            listener.onPluginMessageReceived("mc-data-bridge:main", player, saveOut.toByteArray());
            org.junit.jupiter.api.Assertions.assertTrue(saveStarted.await(2, java.util.concurrent.TimeUnit.SECONDS));

            // Send CancelSwitch while save is still in flight
            @SuppressWarnings("UnstableApiUsage")
            com.google.common.io.ByteArrayDataOutput cancelOut = com.google.common.io.ByteStreams.newDataOutput();
            cancelOut.writeUTF("CancelSwitch");
            cancelOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
            listener.onPluginMessageReceived("mc-data-bridge:main", player, cancelOut.toByteArray());

            // Wait past the 150ms save timeout and tick server scheduler so main-thread kick executes
            long deadline = System.currentTimeMillis() + 2000L;
            while (player.isOnline() && System.currentTimeMillis() < deadline) {
                server.getScheduler().performTicks(1L);
                Thread.sleep(25L);
            }

            // Must NEVER attempt to reacquire lock while previous save is still in flight
            verify(mockDatabaseManager, never()).acquireLock(eq(uuid), anyString());
            org.junit.jupiter.api.Assertions.assertFalse(player.isOnline(),
                    "Player must be safely kicked (fail-closed) when save does not complete in time");
        } finally {
            blockSave.countDown();
        }
    }

    @Test
    void testRollbackFailsClosedOnDatabaseException() throws Exception {
        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);
        lenient().when(mockDatabaseManager.saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), any(UUID.class), anyString(), any()))
                .thenReturn(true);
        when(mockDatabaseManager.acquireLock(any(UUID.class), anyString()))
                .thenThrow(new java.sql.SQLException("Simulated DB outage"));

        PlayerMock player = server.addPlayer();
        UUID uuid = player.getUniqueId();

        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput saveOut = com.google.common.io.ByteStreams.newDataOutput();
        saveOut.writeUTF("SaveAndRelease");
        saveOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        listener.onPluginMessageReceived("mc-data-bridge:main", player, saveOut.toByteArray());
        verify(mockDatabaseManager, timeout(2000)).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(uuid), anyString(), any());

        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput cancelOut = com.google.common.io.ByteStreams.newDataOutput();
        cancelOut.writeUTF("CancelSwitch");
        cancelOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        listener.onPluginMessageReceived("mc-data-bridge:main", player, cancelOut.toByteArray());

        long deadline = System.currentTimeMillis() + 2000L;
        while (player.isOnline() && System.currentTimeMillis() < deadline) {
            server.getScheduler().performTicks(2L);
            Thread.sleep(25L);
        }
        org.junit.jupiter.api.Assertions.assertFalse(player.isOnline(),
                "Player must be safely kicked (fail-closed) when DB throws during rollback");
    }

    @Test
    void testDuplicateCancelSwitchMessagesExecuteSingleRollback() throws Exception {
        mockedSchedulerUtils.when(() -> com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(any(), any())).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(1);
            java.util.concurrent.CompletableFuture.runAsync(runnable);
            return null;
        });

        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);
        lenient().when(mockDatabaseManager.saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), any(UUID.class), anyString(), any()))
                .thenReturn(true);
        java.util.concurrent.CountDownLatch slowAcquire = new java.util.concurrent.CountDownLatch(1);
        when(mockDatabaseManager.acquireLock(any(UUID.class), anyString())).thenAnswer(inv -> {
            slowAcquire.await(150, java.util.concurrent.TimeUnit.MILLISECONDS);
            return true;
        });
        when(mockDatabaseManager.acquireLockVersion(any(UUID.class), anyString())).thenReturn(7L);

        PlayerMock player = server.addPlayer();
        UUID uuid = player.getUniqueId();

        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput saveOut = com.google.common.io.ByteStreams.newDataOutput();
        saveOut.writeUTF("SaveAndRelease");
        saveOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        listener.onPluginMessageReceived("mc-data-bridge:main", player, saveOut.toByteArray());
        verify(mockDatabaseManager, timeout(2000)).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(uuid), anyString(), any());

        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput cancelOut = com.google.common.io.ByteStreams.newDataOutput();
        cancelOut.writeUTF("CancelSwitch");
        cancelOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        byte[] cancelMsg = cancelOut.toByteArray();

        // Send duplicate CancelSwitch messages back-to-back
        listener.onPluginMessageReceived("mc-data-bridge:main", player, cancelMsg);
        listener.onPluginMessageReceived("mc-data-bridge:main", player, cancelMsg);

        long deadline = System.currentTimeMillis() + 2000L;
        while (listener.isPlayerLocked(uuid) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        org.junit.jupiter.api.Assertions.assertFalse(listener.isPlayerLocked(uuid));
        verify(mockDatabaseManager, times(1)).acquireLock(eq(uuid), anyString());
    }

    @Test
    void testStaleRollbackAfterSuccessfulDestinationConnectionDoesNotTouchLock() throws Exception {
        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);
        lenient().when(mockDatabaseManager.saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), any(UUID.class), anyString(), any()))
                .thenReturn(true);

        PlayerMock player = server.addPlayer();
        UUID uuid = player.getUniqueId();

        // 1. Origin server runs SaveAndRelease
        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput saveOut = com.google.common.io.ByteStreams.newDataOutput();
        saveOut.writeUTF("SaveAndRelease");
        saveOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        listener.onPluginMessageReceived("mc-data-bridge:main", player, saveOut.toByteArray());
        verify(mockDatabaseManager, timeout(2000)).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(uuid), anyString(), any());

        // 2. Transfer succeeds: player leaves origin server and is now active on destination server
        PlayerQuitEvent quitEvent = new PlayerQuitEvent(player, net.kyori.adventure.text.Component.text("Transferred"),
                org.bukkit.event.player.PlayerQuitEvent.QuitReason.DISCONNECTED);
        listener.onPlayerQuit(quitEvent);
        player.disconnect();
        clearInvocations(mockDatabaseManager);

        // 3. Delayed CancelSwitch / stale rollback arrives on origin server
        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput cancelOut = com.google.common.io.ByteStreams.newDataOutput();
        cancelOut.writeUTF("CancelSwitch");
        cancelOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        listener.onPluginMessageReceived("mc-data-bridge:main", player, cancelOut.toByteArray());
        listener.rollbackFailedSwitch(player, 1L, "delayed timeout");

        // Destination server's lock must never be acquired, released, or updated by stale origin rollback
        verify(mockDatabaseManager, never()).acquireLock(eq(uuid), anyString());
        verify(mockDatabaseManager, never()).releaseLock(eq(uuid), anyString());
        verify(mockDatabaseManager, never()).releaseLock(eq(uuid));
        verify(mockDatabaseManager, never()).updateLock(eq(uuid), anyString());
        verify(mockDatabaseManager, never()).updateLock(eq(uuid), anyString(), anyLong());
    }

    @Test
    void testPlayerDisconnectDuringLockReacquisitionReleasesLock() throws Exception {
        mockedSchedulerUtils.when(() -> com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(any(), any())).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(1);
            java.util.concurrent.CompletableFuture.runAsync(runnable);
            return null;
        });

        PlayerListener listener = new PlayerListener(mockDatabaseManager, mockPlugin);
        lenient().when(mockDatabaseManager.saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), any(UUID.class), anyString(), any()))
                .thenReturn(true);

        PlayerMock player = server.addPlayer();
        UUID uuid = player.getUniqueId();

        // 1. SaveAndRelease completes (token = 1)
        @SuppressWarnings("UnstableApiUsage")
        com.google.common.io.ByteArrayDataOutput saveOut = com.google.common.io.ByteStreams.newDataOutput();
        saveOut.writeUTF("SaveAndRelease");
        saveOut.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
        listener.onPluginMessageReceived("mc-data-bridge:main", player, saveOut.toByteArray());
        verify(mockDatabaseManager, timeout(2000)).saveAndReleaseLockComponents(eq(mockPlugin), any(PlayerData.class), anyString(), eq(uuid), anyString(), any());

        // 2. Rollback enters acquireLock; player disconnects before acquireLock returns
        java.util.concurrent.CountDownLatch acquireEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch disconnected = new java.util.concurrent.CountDownLatch(1);
        when(mockDatabaseManager.acquireLock(eq(uuid), anyString())).thenAnswer(inv -> {
            acquireEntered.countDown();
            disconnected.await(2, java.util.concurrent.TimeUnit.SECONDS);
            return true;
        });
        when(mockDatabaseManager.acquireLockVersion(eq(uuid), anyString())).thenReturn(8L);

        listener.rollbackFailedSwitch(player, 1L, "proxy cancel");
        org.junit.jupiter.api.Assertions.assertTrue(acquireEntered.await(2, java.util.concurrent.TimeUnit.SECONDS));

        // Player disconnects mid-reacquisition
        player.disconnect();
        disconnected.countDown();

        // Rollback must immediately release the newly acquired lock and NOT restore/heartbeat an offline session
        verify(mockDatabaseManager, timeout(2000)).releaseLock(eq(uuid), eq("test-server"));
        server.getScheduler().performTicks(30 * 20L + 50);
        verify(mockDatabaseManager, never()).updateLock(eq(uuid), anyString());
        verify(mockDatabaseManager, never()).updateLock(eq(uuid), anyString(), anyLong());
    }
}

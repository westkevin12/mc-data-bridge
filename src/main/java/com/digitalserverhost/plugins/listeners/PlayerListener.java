package com.digitalserverhost.plugins.listeners;

import com.digitalserverhost.plugins.MCDataBridge;
import com.digitalserverhost.plugins.managers.DatabaseManager;
import com.digitalserverhost.plugins.utils.PlayerData;
import org.bukkit.Bukkit;
import org.jetbrains.annotations.NotNull;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.plugin.messaging.PluginMessageListener;
import com.digitalserverhost.plugins.managers.MetricsManager;
import com.google.common.io.ByteStreams;
import com.google.common.io.ByteArrayDataInput;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public class PlayerListener implements Listener, PluginMessageListener {

    private static final String WARNING_BORDER = "!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!";
    private static final String PLAYER_PREFIX = "Player ";
    static final long DEFAULT_SAVE_COMPLETION_WAIT_MS = 5000L;

    private final DatabaseManager databaseManager;
    private final MCDataBridge plugin;
    private volatile long saveCompletionWaitMs = DEFAULT_SAVE_COMPLETION_WAIT_MS;
    private final Map<UUID, PlayerData> loadingCache = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> savingPlayers = new ConcurrentHashMap<>();
    private final Map<UUID, Long> switchingPlayers = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong switchSequence = new java.util.concurrent.atomic.AtomicLong();
    private final Map<UUID, Boolean> rollingBackPlayers = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> editedPlayers = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> applyingDataPlayers = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lockVersions = new ConcurrentHashMap<>();
    private final Map<UUID, Object> lockMonitors = new ConcurrentHashMap<>();

    public PlayerListener(DatabaseManager databaseManager, MCDataBridge plugin) {

        this.databaseManager = databaseManager;
        this.plugin = plugin;
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!"mc-data-bridge:main".equals(channel) || message == null) {
            return;
        }

        ByteArrayDataInput in = ByteStreams.newDataInput(message);
        String subchannel = in.readUTF();

        switch (subchannel) {
            case "SaveAndRelease" -> handleSaveAndReleaseMessage(in);
            case "CancelSwitch" -> handleCancelSwitchMessage(in);
            case "ForceUnlock" -> handleForceUnlockMessage(in);
            case "LiveInventorySync" -> handleLiveInventorySyncMessage(in);
            case "LockReleased" -> handleLockReleasedMessage(in);
            default -> {
                /* ignore unrecognized subchannels */ }
        }
    }

    private void handleSaveAndReleaseMessage(ByteArrayDataInput in) {
        String uuidStr = in.readUTF();
        UUID uuid = UUID.fromString(uuidStr);
        Player playerToSave = Bukkit.getPlayer(uuid);

        if (playerToSave != null) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO, "Received ''SaveAndRelease'' request for {0}. Triggering save.",
                        playerToSave.getName());
            }

            final long switchToken = switchSequence.incrementAndGet();
            switchingPlayers.put(uuid, switchToken);
            safelyCloseInventory(playerToSave);
            savePlayerDataAndReleaseLock(playerToSave);

            // Safety fallback: if the target server is unreachable and no CancelSwitch arrives,
            // recover automatically after 10 seconds if the player is still stuck in this same switch.
            try {
                com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntityLater(plugin, playerToSave, () -> {
                    if (playerToSave.isOnline() && Long.valueOf(switchToken).equals(switchingPlayers.get(uuid))) {
                        rollbackFailedSwitch(playerToSave, switchToken, "switch timeout");
                    }
                }, 200L);
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING,
                        "Failed to schedule switch rollback fallback timer for {0}: {1}",
                        new Object[] { playerToSave.getName(), e.getMessage() });
            }
        }
    }

    private void handleCancelSwitchMessage(ByteArrayDataInput in) {
        String uuidStr = in.readUTF();
        UUID uuid = UUID.fromString(uuidStr);
        Player playerToRestore = Bukkit.getPlayer(uuid);

        if (playerToRestore != null && playerToRestore.isOnline()) {
            Long currentToken = switchingPlayers.get(uuid);
            if (currentToken == null) {
                return;
            }
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO, "Received ''CancelSwitch'' request for {0}. Rolling back transfer lock.",
                        playerToRestore.getName());
            }
            rollbackFailedSwitch(playerToRestore, currentToken, "proxy cancel");
        }
    }

    void setSaveCompletionWaitMsForTest(long waitMs) {
        this.saveCompletionWaitMs = waitMs;
    }

    void rollbackFailedSwitch(Player player, long expectedToken, String reason) {
        if (player == null || !player.isOnline()) {
            return;
        }
        final UUID uuid = player.getUniqueId();
        if (!Long.valueOf(expectedToken).equals(switchingPlayers.get(uuid))) {
            return;
        }
        if (rollingBackPlayers.putIfAbsent(uuid, true) != null) {
            return;
        }

        final String name = player.getName();
        final String serverId = plugin.getServerId();

        com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(plugin, () -> {
            try {
                // Invariant: never reacquire ownership while the previous save-and-release is still in flight
                boolean saveFinished = waitForSaveCompletion(uuid);
                if (!player.isOnline() || !Long.valueOf(expectedToken).equals(switchingPlayers.get(uuid))) {
                    return;
                }
                if (!saveFinished) {
                    failClosedRollback(player, uuid, expectedToken, reason,
                            "in-flight save did not complete within " + saveCompletionWaitMs + "ms");
                    return;
                }

                boolean reacquired = waitForLock(uuid, name, serverId);
                if (!reacquired) {
                    failClosedRollback(player, uuid, expectedToken, reason,
                            "lock could not be re-acquired on " + serverId);
                    return;
                }

                // Atomically verify the switch token is still current before restoring session
                if (player.isOnline() && switchingPlayers.remove(uuid, expectedToken)) {
                    long versionVal = lockVersions.getOrDefault(uuid, 0L);
                    startLockHeartbeat(player, uuid, serverId, versionVal);
                    plugin.getLogger().log(Level.INFO,
                            "Server transfer for {0} aborted ({1}). Re-acquired lock and unlocked session on {2}.",
                            new Object[] { name, reason, serverId });
                } else {
                    // Player left or a newer switch started during lock reacquisition — release the stale lock immediately
                    lockVersions.remove(uuid);
                    databaseManager.releaseLock(uuid, serverId);
                }
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                failClosedRollback(player, uuid, expectedToken, reason, "rollback thread interrupted");
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE,
                        "Failed to roll back aborted server switch for {0}: {1}",
                        new Object[] { name, e.getMessage() });
                failClosedRollback(player, uuid, expectedToken, reason, "exception: " + e.getMessage());
            } finally {
                rollingBackPlayers.remove(uuid);
            }
        });
    }

    private void failClosedRollback(Player player, UUID uuid, long expectedToken, String reason, String detail) {
        if (!player.isOnline() || !Long.valueOf(expectedToken).equals(switchingPlayers.get(uuid))) {
            return;
        }
        plugin.getLogger().log(Level.WARNING,
                "Server transfer for {0} aborted ({1}), failing closed ({2}). Kicking player to prevent desync.",
                new Object[] { player.getName(), reason, detail });
        com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntity(plugin, player, () -> {
            if (player.isOnline() && Long.valueOf(expectedToken).equals(switchingPlayers.get(uuid))) {
                com.digitalserverhost.plugins.utils.SchedulerUtils.getBridge().kickPlayer(
                        player,
                        "§c[DataBridge] Server transfer failed and your session lock could not be restored. Please reconnect.");
            }
        });
    }

    private boolean waitForSaveCompletion(UUID uuid) throws InterruptedException {
        if (!savingPlayers.containsKey(uuid)) {
            return true;
        }
        Object monitor = lockMonitors.computeIfAbsent(uuid, k -> new Object());
        long deadline = System.currentTimeMillis() + saveCompletionWaitMs;
        while (savingPlayers.containsKey(uuid)) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return false;
            }
            synchronized (monitor) {
                if (savingPlayers.containsKey(uuid)) {
                    monitor.wait(Math.min(100L, remaining));
                }
            }
        }
        return true;
    }

    private void handleForceUnlockMessage(ByteArrayDataInput in) {
        String uuidStr = in.readUTF();
        UUID uuid = UUID.fromString(uuidStr);
        if (plugin.isDebugMode()) {
            plugin.getLogger().log(Level.INFO, "Received ''ForceUnlock'' request for UUID: {0}", uuid);
        }
        databaseManager.releaseLock(uuid);
    }

    private void handleLiveInventorySyncMessage(ByteArrayDataInput in) {
        String uuidStr = in.readUTF();
        String viewTypeStr = in.readUTF();
        UUID uuid = UUID.fromString(uuidStr);
        Player targetPlayer = Bukkit.getPlayer(uuid);
        if (targetPlayer != null && targetPlayer.isOnline()) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO,
                        "Received ''LiveInventorySync'' request for {0} ({1}). Reloading data from DB.",
                        new Object[] { targetPlayer.getName(), viewTypeStr });
            }
            com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(plugin, () -> {
                PlayerData updatedData = loadPlayerData(uuid, targetPlayer.getName(),
                        targetPlayer.getGameMode().name());
                if (updatedData != null) {
                    com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntity(plugin, targetPlayer, () -> {
                        if (!targetPlayer.isOnline())
                            return;
                        if ("INVENTORY".equalsIgnoreCase(viewTypeStr) && updatedData.getInventoryContents() != null) {
                            targetPlayer.getInventory().setContents(updatedData.getInventoryContents());
                            if (updatedData.getArmorContents() != null) {
                                targetPlayer.getInventory().setArmorContents(updatedData.getArmorContents());
                            }
                            targetPlayer.updateInventory();
                        } else if ("ENDERCHEST".equalsIgnoreCase(viewTypeStr)
                                && updatedData.getEnderChestContents() != null) {
                            targetPlayer.getEnderChest().setContents(updatedData.getEnderChestContents());
                            targetPlayer.updateInventory();
                        }
                    });
                }
            });
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onAsyncPlayerPreLogin(AsyncPlayerPreLoginEvent event) {
        UUID uuid = event.getUniqueId();
        String name = event.getName();
        String serverId = plugin.getServerId();

        if (plugin.isServerBlacklisted(serverId)) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO, "Server {0} is on the blacklist. Skipping sync.", serverId);
            }
            return;
        }

        try {
            if (!waitForLock(uuid, name, serverId)) {
                String kickMsg = "§c[DataBridge] Your data is still being saved by another server.\n§7Please wait a few seconds and try again.";
                com.digitalserverhost.plugins.utils.SchedulerUtils.getBridge().disallowPlayer(
                        event, AsyncPlayerPreLoginEvent.Result.KICK_OTHER, kickMsg);
                plugin.getLogger().log(Level.WARNING, "{0}{1} was disallowed due to a persistent data lock.",
                        new Object[] { PLAYER_PREFIX, name });
                return;
            }

            handleIdentityCollision(uuid, name);
            verifyIdentityRecord(uuid, name);

            PlayerData data = loadPlayerData(uuid, name);
            if (data != null) {
                loadingCache.put(uuid, data);
            }
        } catch (PlayerData.ItemDeserializationException e) {
            plugin.getLogger().log(Level.SEVERE,
                    "A critical error occurred while deserializing inventory for player {0}. {1}",
                    new Object[] { name, e.getMessage() });
            String kickMsg = "§c[DataBridge] A critical error occurred while deserializing your inventory. Please contact an administrator.";
            com.digitalserverhost.plugins.utils.SchedulerUtils.getBridge().disallowPlayer(event,
                    AsyncPlayerPreLoginEvent.Result.KICK_OTHER, kickMsg);
            databaseManager.releaseLock(uuid, serverId);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            plugin.getLogger().log(Level.SEVERE, "Pre-login thread was interrupted for player {0}", name);
            databaseManager.releaseLock(uuid, serverId);
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Critical error during pre-login for player {0}: {1}",
                    new Object[] { name, e.getMessage() });
            String kickMsg = "§c[DataBridge] Could not process your player data. Please relog.";
            com.digitalserverhost.plugins.utils.SchedulerUtils.getBridge().disallowPlayer(event,
                    AsyncPlayerPreLoginEvent.Result.KICK_OTHER, kickMsg);
            databaseManager.releaseLock(uuid, serverId);
        }
    }

    private void handleLockReleasedMessage(ByteArrayDataInput in) {
        String uuidStr = in.readUTF();
        UUID uuid = UUID.fromString(uuidStr);
        Object monitor = lockMonitors.get(uuid);
        if (monitor != null) {
            synchronized (monitor) {
                monitor.notifyAll();
            }
        }
    }

    private boolean waitForLock(UUID uuid, String name, String serverId) throws InterruptedException, SQLException {
        int attempts = 0;
        final int MAX_ATTEMPTS = 20;
        final long WAIT_TIME_MS = 500;
        Object monitor = lockMonitors.computeIfAbsent(uuid, k -> new Object());

        try {
            while (attempts < MAX_ATTEMPTS) {
                if (databaseManager.acquireLock(uuid, serverId)) {
                    long version = databaseManager.acquireLockVersion(uuid, serverId);
                    lockVersions.put(uuid, version > 0 ? version : 1L);
                    return true;
                }

                MetricsManager.getInstance().incrementLockContentionRetries();

                if (plugin.isDebugMode()) {
                    plugin.getLogger().log(Level.INFO, "{0}{1}''s data is locked. Waiting for event or poll... (Attempt {2})",
                            new Object[] { PLAYER_PREFIX, name, attempts + 1 });
                }

                synchronized (monitor) {
                    monitor.wait(WAIT_TIME_MS);
                }
                attempts++;
            }
        } finally {
            lockMonitors.remove(uuid);
        }
        return isLockOwner(uuid, serverId);
    }



    private void handleIdentityCollision(UUID uuid, String name) {
        UUID nameOwnerUuid = databaseManager.getUuidByName(name);
        if (nameOwnerUuid == null || nameOwnerUuid.equals(uuid)) {
            return;
        }

        boolean autoMigrated = false;
        if (plugin.isAutoMigrateFastLogin() && "HYBRID".equals(plugin.getIdentityMode())) {
            autoMigrated = attemptFastLoginMigration(name, uuid, nameOwnerUuid);
        }

        if (!autoMigrated) {
            if ("PREMIUM".equals(plugin.getIdentityMode())) {
                plugin.getLogger().log(Level.SEVERE, WARNING_BORDER);
                plugin.getLogger().log(Level.SEVERE, "!!! IDENTITY COLLISION (PREMIUM): {0} joined with new UUID !!!",
                        name);
                plugin.getLogger().log(Level.SEVERE, "!!! Current UUID:  {0}", uuid);
                plugin.getLogger().log(Level.SEVERE, "!!! Previous UUID: {0}", nameOwnerUuid);
                plugin.getLogger().log(Level.SEVERE, "!!! Join ALLOWED, but data load is BLOCKED for safety. !!!");
                plugin.getLogger().log(Level.SEVERE, "!!! Use ''/databridge migrate'' to unblock this user.    !!!");
                plugin.getLogger().log(Level.SEVERE, WARNING_BORDER);
            } else if (plugin.getConfig().getBoolean("security.log-uuid-mismatches", true)) {
                plugin.getLogger().log(Level.WARNING, WARNING_BORDER);
                plugin.getLogger().log(Level.WARNING, "!!! IDENTITY COLLISION: Player {0} joined with new UUID !!!",
                        name);
                plugin.getLogger().log(Level.WARNING, "!!! Current UUID:  {0}", uuid);
                plugin.getLogger().log(Level.WARNING, "!!! Previous UUID: {0}", nameOwnerUuid);
                plugin.getLogger().log(Level.WARNING, "!!! This is common in Cracked -> Premium transitions.   !!!");
                plugin.getLogger().log(Level.WARNING, "!!! Data is SECURE (tied to UUID), but sync is paused. !!!");
                plugin.getLogger().log(Level.WARNING, "!!! Use ''/databridge migrate'' to transfer data safely. !!!");
                plugin.getLogger().log(Level.WARNING, WARNING_BORDER);
            }
        }
    }

    private boolean attemptFastLoginMigration(String name, UUID uuid, UUID nameOwnerUuid) {
        try {
            org.bukkit.plugin.Plugin fastLoginPlugin = Bukkit.getPluginManager().getPlugin("FastLogin");
            if (fastLoginPlugin != null && fastLoginPlugin.isEnabled()) {
                Object status = fastLoginPlugin.getClass().getMethod("getStatus", UUID.class).invoke(fastLoginPlugin,
                        uuid);
                boolean isPremium = (boolean) status.getClass().getMethod("isPremium").invoke(status);

                if (isPremium) {
                    plugin.getLogger().log(Level.INFO,
                            "FastLogin verified Premium status for {0}. Attempting auto-migration from {1} to {2}",
                            new Object[] { name, nameOwnerUuid, uuid });
                    if (databaseManager.migrateData(nameOwnerUuid, uuid)) {
                        plugin.getLogger().log(Level.INFO, "Auto-migration successful for {0}", name);
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.WARNING, "FastLogin integration check failed: {0}", e.getMessage());
            }
        }
        return false;
    }

    private void verifyIdentityRecord(UUID uuid, String name) {
        DatabaseManager.IdentityRecord identityRecord = databaseManager.getIdentityRecord(uuid);
        if (identityRecord != null) {
            String currentHash = com.digitalserverhost.plugins.utils.HashUtils.generateIdentityHash(name, uuid,
                    plugin.getSecuritySeed());
            String storedHash = identityRecord.getIdentityHash();

            if (storedHash != null && !currentHash.equals(storedHash) && plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO, "Verified name change or seed update for {0}: {1} -> {2}",
                        new Object[] { uuid, identityRecord.getLastKnownName(), name });
            }
        }
    }

    private boolean isLockOwner(UUID uuid, String serverId) {
        return databaseManager.isLockOwner(uuid, serverId);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(org.bukkit.event.player.PlayerGameModeChangeEvent event) {
        if (!plugin.isSyncEnabledNewFeature("separate-gamemode-inventories"))
            return;

        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        if (applyingDataPlayers.containsKey(uuid))
            return;
        if (plugin.isServerBlacklisted(plugin.getServerId())
                || plugin.isWorldBlacklisted(player.getWorld().getName())) {
            return;
        }

        org.bukkit.GameMode oldMode = player.getGameMode();
        org.bukkit.GameMode newMode = event.getNewGameMode();
        if (oldMode == newMode)
            return;

        // Snapshot inventory synchronously on the main/entity thread before entering
        // async scheduler
        PlayerData oldData = new PlayerData(player, plugin);
        oldData.setGameMode(oldMode.name());

        com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(plugin, () -> {
            try {
                // 1. Save old gamemode inventory profile asynchronously
                databaseManager.saveInventoryComponent(plugin, oldData, uuid);

                // 2. Load inventory snapshot for new gamemode
                PlayerData newData = databaseManager.loadPlayerDataComponents(plugin, uuid, player.getName(),
                        newMode.name());
                if (newData == null) {
                    newData = new PlayerData();
                    newData.setGameMode(newMode.name());
                }

                // 3. Apply new gamemode inventory profile on main thread
                final PlayerData targetData = newData;
                com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntity(plugin, player, () -> {
                    if (player.isOnline()) {
                        applyInventory(player, targetData);
                    }
                });
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to swap gamemode inventory for {0}: {1}",
                        new Object[] { player.getName(), e.getMessage() });
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String serverId = plugin.getServerId();

        if (plugin.isServerBlacklisted(serverId) || plugin.isWorldBlacklisted(player.getWorld().getName())) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO, "{0}{1} joined a blacklisted server/world. Sync disabled.",
                        new Object[] { PLAYER_PREFIX, player.getName() });
            }
            return;
        }

        switchingPlayers.remove(uuid);
        savingPlayers.remove(player.getUniqueId());
        PlayerData data = loadingCache.remove(player.getUniqueId());
        if (data != null) {
            applyPlayerData(player, data);
        } else {
            plugin.getLogger().log(Level.INFO, "{0}{1} joining with fresh profile. Lock will be released on quit.",
                    new Object[] { PLAYER_PREFIX, player.getName() });
        }

        com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(plugin,
                () -> databaseManager.updateLastKnownName(uuid, player.getName(), plugin.getSecuritySeed()));

        Long cachedVersion = lockVersions.get(uuid);
        long versionVal = (cachedVersion != null && cachedVersion > 0) ? cachedVersion : (data != null ? data.getLockVersion() : 0L);
        startLockHeartbeat(player, uuid, serverId, versionVal);
    }

    private void startLockHeartbeat(Player player, UUID uuid, String serverId, long versionVal) {
        long heartbeatTicks = plugin.getLockHeartbeatSeconds() * 20L;
        if (versionVal > 0) {
            com.digitalserverhost.plugins.utils.SchedulerUtils.getScheduler().startHeartbeat(
                    plugin, player, uuid, serverId, heartbeatTicks,
                    targetUuid -> databaseManager.updateLock(targetUuid, serverId, versionVal));
        } else {
            com.digitalserverhost.plugins.utils.SchedulerUtils.getScheduler().startHeartbeat(
                    plugin, player, uuid, serverId, heartbeatTicks,
                    targetUuid -> databaseManager.updateLock(targetUuid, serverId));
        }
    }


    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerKick(PlayerKickEvent event) {
        if (switchingPlayers.remove(event.getPlayer().getUniqueId()) != null) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO, "PlayerKickEvent for {0} ignored, handled by ''SaveAndRelease''.",
                        event.getPlayer().getName());
            }
            return;
        }
        savePlayerDataAndReleaseLock(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (switchingPlayers.remove(event.getPlayer().getUniqueId()) != null) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO, "PlayerQuitEvent for {0} ignored, handled by ''SaveAndRelease''.",
                        event.getPlayer().getName());
            }
            return;
        }
        savePlayerDataAndReleaseLock(event.getPlayer());
    }

    public void savePlayerDataAndReleaseLock(Player player) {
        final UUID uuid = player.getUniqueId();
        final String name = player.getName();
        final String serverId = plugin.getServerId();
        final Long versionToken = lockVersions.remove(uuid);

        cancelHeartbeat(uuid);

        if (savingPlayers.putIfAbsent(uuid, true) != null) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO, "Save for {0} skipped: already in progress.", name);
            }
            return;
        }

        final PlayerData finalData;
        try {
            safelyCloseInventory(player);
            finalData = new PlayerData(player, plugin);
            if (versionToken != null && versionToken > 0) {
                finalData.setLockVersion(versionToken);
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE,
                    "Failed to create final data snapshot for {0}. Data will not be saved. Error: {1}",
                    new Object[] { name, e.getMessage() });
            databaseManager.releaseLock(uuid, serverId);
            savingPlayers.remove(uuid);
            return;
        }


        if (plugin.isDebugMode()) {
            plugin.getLogger().log(Level.INFO, "Got data snapshot for {0}. Scheduling save and lock release.", name);
        }

        com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(plugin, () -> {
            try {
                String seed = plugin.getSecuritySeed();
                boolean success = databaseManager.saveAndReleaseLockComponents(plugin, finalData, name, uuid, serverId,
                        seed);

                if (success) {
                    dispatchLockReleasedMessage(uuid);
                    if (plugin.isDebugMode()) {
                        plugin.getLogger().log(Level.INFO, "Successfully saved data and released lock for {0}.", name);
                    }
                } else if (plugin.isDebugMode()) {
                    plugin.getLogger().log(Level.WARNING,
                            "Could not save data for {0}: lock was lost or not held by this server ({1}).",
                            new Object[] { name, serverId });
                }
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE,
                        "A critical error occurred during async save for {0}. Releasing lock to prevent player being stuck. ERROR: {1}",
                        new Object[] { name, e.getMessage() });
                databaseManager.releaseLock(uuid, serverId);
            } finally {
                savingPlayers.remove(uuid);
                Object monitor = lockMonitors.get(uuid);
                if (monitor != null) {
                    synchronized (monitor) {
                        monitor.notifyAll();
                    }
                }
            }
        });
    }

    public void savePlayerDataAndReleaseLockSync(Player player) {
        final UUID uuid = player.getUniqueId();
        final String name = player.getName();
        final String serverId = plugin.getServerId();
        final Long versionToken = lockVersions.remove(uuid);

        cancelHeartbeat(uuid);

        try {
            PlayerData finalData = new PlayerData(player, plugin);
            if (versionToken != null && versionToken > 0) {
                finalData.setLockVersion(versionToken);
            }
            String seed = plugin.getSecuritySeed();
            if (databaseManager.saveAndReleaseLockComponents(plugin, finalData, name, uuid, serverId, seed)) {
                dispatchLockReleasedMessage(uuid);
            }
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.INFO, "Synchronously saved data for {0}.", name);
            }
        } catch (Exception e) {

            plugin.getLogger().severe("Failed to sync save data for " + name + ": " + e.getMessage());
            databaseManager.releaseLock(uuid, serverId);
        } finally {
            savingPlayers.remove(uuid);
        }
    }

    private void dispatchLockReleasedMessage(UUID uuid) {
        if (uuid == null) return;
        try {
            var onlinePlayers = Bukkit.getOnlinePlayers().iterator();
            if (onlinePlayers.hasNext()) {
                org.bukkit.entity.Player sender = onlinePlayers.next();
                com.google.common.io.ByteArrayDataOutput out = com.google.common.io.ByteStreams.newDataOutput();
                out.writeUTF("LockReleased");
                out.writeUTF(java.util.Objects.requireNonNull(uuid.toString()));
                sender.sendPluginMessage(plugin, "mc-data-bridge:main", out.toByteArray());
            }
        } catch (Exception e) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.WARNING, "Failed to dispatch LockReleased plugin message: {0}", e.getMessage());
            }
        }
    }

    public void shutdown() {
        plugin.getLogger().log(Level.INFO, "Performing final data sync for all players...");
        for (Player player : Bukkit.getOnlinePlayers()) {
            savePlayerDataAndReleaseLockSync(player);
        }
    }

    private void cancelHeartbeat(UUID uuid) {
        com.digitalserverhost.plugins.utils.SchedulerUtils.getScheduler().cancelHeartbeat(uuid);
        if (plugin.isDebugMode()) {
            plugin.getLogger().log(Level.INFO, "Requested heartbeat cancellation for UUID: {0}", uuid);
        }
    }

    public void applyPlayerData(Player player, PlayerData data) {
        if (data == null || player == null)
            return;
        final UUID uuid = player.getUniqueId();

        com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntity(plugin, player, () -> {
            try {
                if (!player.isOnline())
                    return;
                applyingDataPlayers.put(uuid, true);

                applyFlightAndGameMode(player, data);

                if (plugin.isSyncEnabledNewFeature("separate-gamemode-inventories") && data.getGameMode() != null
                        && !player.getGameMode().name().equalsIgnoreCase(data.getGameMode())) {
                    loadAndApplyGamemodeInventory(player, player.getGameMode().name());
                } else {
                    applyInventory(player, data);
                }

                applyPotionEffects(player, data);
                applyBasicStats(player, data);
                applyAdvancementsAndRecipes(player, data);
                applyStatistics(player, data);
                applyPersistentData(player, data);
                applyLocation(player, data);
                applyCompanions(player, data);

                // Schedule delayed map packet dispatch to force client rendering after player
                // spawns
                com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntityLater(plugin, player, () -> {
                    if (!player.isOnline())
                        return;
                    for (org.bukkit.inventory.ItemStack item : player.getInventory().getContents()) {
                        if (item != null && item.getType() == org.bukkit.Material.FILLED_MAP
                                && item.getItemMeta() instanceof org.bukkit.inventory.meta.MapMeta meta
                                && meta.hasMapView()) {
                            org.bukkit.map.MapView view = meta.getMapView();
                            if (view != null) {
                                player.sendMap(view);
                            }
                        }
                    }
                    player.updateInventory();
                }, 20L);

                plugin.getLogger().log(Level.INFO, "Successfully applied data to player {0}", player.getName());
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, e,
                        () -> "A critical error occurred while applying data to player " + player.getName());
            } finally {
                applyingDataPlayers.remove(uuid);
            }
        });
    }

    private void loadAndApplyGamemodeInventory(Player player, String gamemode) {
        final UUID uuid = player.getUniqueId();
        final String name = player.getName();
        com.digitalserverhost.plugins.utils.SchedulerUtils.runAsync(plugin, () -> {
            try {
                PlayerData gmData = databaseManager.loadPlayerDataComponents(plugin, uuid, name, gamemode);
                com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntity(plugin, player, () -> {
                    if (player.isOnline() && player.getGameMode().name().equalsIgnoreCase(gamemode)) {
                        applyingDataPlayers.put(uuid, true);
                        try {
                            if (gmData != null) {
                                applyInventory(player, gmData);
                            } else {
                                player.getInventory().clear();
                                player.updateInventory();
                            }
                        } finally {
                            applyingDataPlayers.remove(uuid);
                        }
                    }
                });
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to load {0} inventory for {1}: {2}",
                        new Object[] { gamemode, name, e.getMessage() });
            }
        });
    }

    private void applyBasicStats(Player player, PlayerData data) {
        if (plugin.isSyncEnabled("food-level")) {
            player.setFoodLevel(data.getFoodLevel());
            player.setSaturation(data.getSaturation());
            player.setExhaustion(data.getExhaustion());
        }
        if (plugin.isSyncEnabled("experience")) {
            player.setTotalExperience(data.getTotalExperience());
            player.setExp(data.getExp());
            player.setLevel(data.getLevel());
        }
        if (plugin.isSyncEnabled("health")) {
            org.bukkit.attribute.AttributeInstance maxHealthAttr = player
                    .getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
            double maxHealth = maxHealthAttr != null ? maxHealthAttr.getValue() : 20.0;
            player.setHealth(Math.min(data.getHealth(), maxHealth));
        }
    }

    private void applyInventory(Player player, PlayerData data) {
        com.digitalserverhost.plugins.utils.MapSnapshot[] mapSnapshots = null;
        if (plugin.isSyncEnabledNewFeature("maps") && data.getMapsNBT() != null && !data.getMapsNBT().isEmpty()) {
            try {
                mapSnapshots = MCDataBridge.getGson().fromJson(data.getMapsNBT(),
                        com.digitalserverhost.plugins.utils.MapSnapshot[].class);
            } catch (Exception _) {
                // Default to null if maps snapshot JSON parsing fails
            }
        }

        if (plugin.isSyncEnabled("inventory")) {
            player.getInventory()
                    .setContents(processMapItemsInline(player, data.getInventoryContents(), "MAIN", mapSnapshots));
        }
        if (plugin.isSyncEnabled("armor")) {
            player.getInventory()
                    .setArmorContents(processMapItemsInline(player, data.getArmorContents(), "ARMOR", mapSnapshots));
        }
        if (plugin.isSyncEnabledNewFeature("ender-chest") && data.getEnderChestContents() != null
                && data.getEnderChestContents().length > 0) {
            player.getEnderChest().setContents(
                    processMapItemsInline(player, data.getEnderChestContents(), "ENDERCHEST", mapSnapshots));
        }
    }

    private org.bukkit.inventory.ItemStack[] processMapItemsInline(Player player,
            org.bukkit.inventory.ItemStack[] items, String invType,
            com.digitalserverhost.plugins.utils.MapSnapshot[] mapSnapshots) {
        if (items == null)
            return new org.bukkit.inventory.ItemStack[0];
        org.bukkit.inventory.ItemStack[] processed = new org.bukkit.inventory.ItemStack[items.length];
        for (int i = 0; i < items.length; i++) {
            org.bukkit.inventory.ItemStack item = items[i];
            if (item != null && item.getType() == org.bukkit.Material.FILLED_MAP
                    && item.getItemMeta() instanceof org.bukkit.inventory.meta.MapMeta meta) {
                // Find matching map snapshot for pixel artwork
                byte[] canvasPixels = null;
                if (mapSnapshots != null) {
                    for (com.digitalserverhost.plugins.utils.MapSnapshot snap : mapSnapshots) {
                        if (snap != null && snap.getCanvasPixels() != null && snap.getCanvasPixels().length > 0
                                && snap.getSlot() == i && invType.equalsIgnoreCase(snap.getInventoryType())) {
                            canvasPixels = snap.getCanvasPixels();
                            break;
                        }
                    }
                    if (canvasPixels == null && meta.hasMapId()) {
                        int mapId = meta.getMapId();
                        for (com.digitalserverhost.plugins.utils.MapSnapshot snap : mapSnapshots) {
                            if (snap != null && snap.getCanvasPixels() != null && snap.getCanvasPixels().length > 0
                                    && snap.getOriginalMapId() == mapId) {
                                canvasPixels = snap.getCanvasPixels();
                                break;
                            }
                        }
                    }
                }

                org.bukkit.inventory.ItemStack cleanItem = new org.bukkit.inventory.ItemStack(
                        org.bukkit.Material.FILLED_MAP, item.getAmount());
                org.bukkit.inventory.meta.MapMeta cleanMeta = (org.bukkit.inventory.meta.MapMeta) cleanItem
                        .getItemMeta();
                if (cleanMeta != null) {
                    copyMapDisplayMeta(meta, cleanMeta);
                    cleanItem.setItemMeta(cleanMeta);

                    if (canvasPixels != null && canvasPixels.length > 0) {
                        applyGlobalMapCanvasRenderer(player,
                                (org.bukkit.inventory.meta.MapMeta) cleanItem.getItemMeta(), cleanItem, canvasPixels);
                    } else {
                        org.bukkit.map.MapView view = meta.hasMapView() ? meta.getMapView()
                                : Bukkit.createMap(player.getWorld());
                        boolean lockGlobal = plugin.getConfig().getBoolean("maps.lock-global-maps", false);
                        if (lockGlobal && view != null) {
                            view.setLocked(true);
                        }
                        org.bukkit.inventory.meta.MapMeta currentMeta = (org.bukkit.inventory.meta.MapMeta) cleanItem
                                .getItemMeta();
                        if (currentMeta != null) {
                            currentMeta.setMapView(view);
                            cleanItem.setItemMeta(currentMeta);
                        }
                    }
                    processed[i] = cleanItem;
                } else {
                    processed[i] = item;
                }
            } else {
                processed[i] = item;
            }
        }
        return processed;
    }

    private void applyPotionEffects(Player player, PlayerData data) {
        if (plugin.isSyncEnabled("potion-effects")) {
            for (PotionEffect effect : player.getActivePotionEffects()) {
                player.removePotionEffect(effect.getType());
            }
            if (data.getPotionEffects() != null) {
                for (PotionEffect effect : data.getPotionEffects()) {
                    if (effect != null) {
                        player.addPotionEffect(effect);
                    }
                }
            }
        }
    }

    private void applyAdvancementsAndRecipes(Player player, PlayerData data) {
        if (!plugin.isSyncEnabledNewFeature("advancements"))
            return;
        applyDiscoveredRecipes(player, data);
        applyAdvancementProgress(player, data);
    }

    private void applyDiscoveredRecipes(Player player, PlayerData data) {
        if (data.getDiscoveredRecipes() == null)
            return;
        for (String recipeKey : data.getDiscoveredRecipes()) {
            try {
                org.bukkit.NamespacedKey key = org.bukkit.NamespacedKey.fromString(recipeKey);
                if (key != null && !player.hasDiscoveredRecipe(key)) {
                    player.discoverRecipe(key);
                }
            } catch (Exception _) {
                // Skip invalid recipes
            }
        }
    }

    private void applyAdvancementProgress(Player player, PlayerData data) {
        if (data.getAdvancements() == null)
            return;
        for (java.util.Map.Entry<String, java.util.List<String>> entry : data.getAdvancements().entrySet()) {
            applySingleAdvancement(player, entry.getKey(), entry.getValue());
        }
    }

    private void applySingleAdvancement(Player player, String advancementKey, java.util.List<String> criteria) {
        try {
            org.bukkit.NamespacedKey key = org.bukkit.NamespacedKey.fromString(advancementKey);
            if (key != null) {
                org.bukkit.advancement.Advancement adv = Bukkit.getAdvancement(key);
                if (adv != null) {
                    org.bukkit.advancement.AdvancementProgress progress = player.getAdvancementProgress(adv);
                    for (String criterion : criteria) {
                        if (!progress.getAwardedCriteria().contains(criterion)) {
                            progress.awardCriteria(criterion);
                        }
                    }
                }
            }
        } catch (Exception _) {
            // Skip invalid advancements
        }
    }

    private void applyStatistics(Player player, PlayerData data) {
        if (plugin.isSyncEnabledNewFeature("statistics") && data.getStatistics() != null) {
            Map<String, Integer> dbStats = data.getStatistics();
            for (org.bukkit.Statistic stat : org.bukkit.Statistic.values()) {
                try {
                    applySingleStatistic(player, stat, dbStats);
                } catch (Exception _) {
                    // Ignore unsupported statistics on this server version
                }
            }
        }
    }

    private void applySingleStatistic(@NotNull Player player, @NotNull org.bukkit.Statistic stat,
            @NotNull Map<String, Integer> dbStats) {
        if (stat.getType() == org.bukkit.Statistic.Type.UNTYPED) {
            String key = stat.name();
            int dbVal = dbStats.getOrDefault(key, 0);
            if (player.getStatistic(stat) != dbVal) {
                player.setStatistic(stat, dbVal);
            }
        } else if (stat.getType() == org.bukkit.Statistic.Type.BLOCK
                || stat.getType() == org.bukkit.Statistic.Type.ITEM) {
            applyMaterialStatistic(player, stat, dbStats);
        } else if (stat.getType() == org.bukkit.Statistic.Type.ENTITY) {
            applyEntityStatistic(player, stat, dbStats);
        }
    }

    private void applyMaterialStatistic(@NotNull Player player, @NotNull org.bukkit.Statistic stat,
            @NotNull Map<String, Integer> dbStats) {
        for (org.bukkit.Material mat : org.bukkit.Material.values()) {
            try {
                String key = stat.name() + ":" + mat.name();
                int dbVal = dbStats.getOrDefault(key, 0);
                if (player.getStatistic(stat, mat) != dbVal) {
                    player.setStatistic(stat, mat, dbVal);
                }
            } catch (IllegalArgumentException _) {
                // Material not valid for this statistic
            }
        }
    }

    private void applyEntityStatistic(@NotNull Player player, @NotNull org.bukkit.Statistic stat,
            @NotNull Map<String, Integer> dbStats) {
        for (org.bukkit.entity.EntityType entityType : org.bukkit.entity.EntityType.values()) {
            try {
                String key = stat.name() + ":" + entityType.name();
                int dbVal = dbStats.getOrDefault(key, 0);
                if (player.getStatistic(stat, entityType) != dbVal) {
                    player.setStatistic(stat, entityType, dbVal);
                }
            } catch (IllegalArgumentException _) {
                // EntityType not valid for this statistic
            }
        }
    }

    private void applyPersistentData(Player player, PlayerData data) {
        if (plugin.isSyncEnabledNewFeature("pdc") && data.getPdcNBT() != null && !data.getPdcNBT().isEmpty()) {
            try {
                de.tr7zw.changeme.nbtapi.NBT.modify(player,
                        (java.util.function.Consumer<de.tr7zw.changeme.nbtapi.iface.ReadWriteNBT>) nbt -> nbt
                                .getOrCreateCompound("PublicBukkitValues")
                                .mergeCompound(de.tr7zw.changeme.nbtapi.NBT.parseNBT(data.getPdcNBT())));
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Failed to apply PDC for {0}: {1}",
                        new Object[] { player.getName(), e.getMessage() });
            }
        }
    }

    private void applyFlightAndGameMode(Player player, PlayerData data) {
        if (!plugin.isSyncEnabledNewFeature("flight-gamemode"))
            return;

        String gameMode = data.getGameMode();
        if (gameMode != null) {
            try {
                player.setGameMode(org.bukkit.GameMode.valueOf(gameMode));
            } catch (Exception _) {
                // Ignore invalid gamemode
            }
        }

        com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntityLater(plugin, player, () -> {
            if (player.isOnline()) {
                player.setAllowFlight(data.isAllowFlight());
                player.setFlying(data.isFlying());
                if (plugin.isDebugMode()) {
                    plugin.getLogger().log(Level.INFO, "Delayed flight applied for {0}: Allow={1}, Flying={2}",
                            new Object[] { player.getName(), data.isAllowFlight(), data.isFlying() });
                }
            }
        }, 5L);
    }

    private void applyLocation(Player player, PlayerData data) {
        if (plugin.isSyncEnabledNewFeature("location") && data.getWorld() != null) {
            org.bukkit.World world = Bukkit.getWorld(data.getWorld());
            if (world != null) {
                org.bukkit.Location loc = new org.bukkit.Location(world, data.getX(), data.getY(), data.getZ(),
                        data.getYaw(), data.getPitch());
                player.teleport(loc);
            }
        }
    }

    private void applyCompanions(Player player, PlayerData data) {
        if (!plugin.isSyncEnabledNewFeature("companions"))
            return;
        String mode = plugin.getConfig().getString("companions.mode", "follow").toLowerCase();
        if (mode.equals("untracked") || mode.equals("off"))
            return;

        String companionsNbt = data.getCompanionsNBT();
        if (companionsNbt == null || companionsNbt.isEmpty())
            return;

        PlayerData.CompanionSnapshot[] snapshots;
        try {
            snapshots = new com.google.gson.Gson().fromJson(companionsNbt, PlayerData.CompanionSnapshot[].class);
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to parse companions NBT for {0}: {1}",
                    new Object[] { player.getName(), e.getMessage() });
            return;
        }
        if (snapshots == null || snapshots.length == 0)
            return;

        com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntity(plugin, player, () -> {
            if (!player.isOnline())
                return;
            for (PlayerData.CompanionSnapshot snap : snapshots) {
                spawnCompanion(player, snap);
            }
        });
    }

    private void applyGlobalMapCanvasRenderer(Player player, org.bukkit.inventory.meta.MapMeta meta,
            org.bukkit.inventory.ItemStack item, byte[] canvasPixels) {
        try {
            org.bukkit.map.MapView view = meta.hasMapView() ? meta.getMapView() : Bukkit.createMap(player.getWorld());
            if (view != null) {
                boolean lockGlobal = plugin.getConfig().getBoolean("maps.lock-global-maps", false);
                if (lockGlobal) {
                    view.setLocked(true);
                }
                updateNmsMapBuffer(view, canvasPixels);
                writeMapDatFiles(view, canvasPixels);

                view.getRenderers().clear();
                byte[] pixels = canvasPixels;
                if (pixels != null && pixels.length > 0) {
                    // Set contextual = false so rendering applies globally regardless of held item state
                    view.addRenderer(new org.bukkit.map.MapRenderer(false) {
                        @Override
                        @SuppressWarnings("deprecation") // Raw palette byte write; setPixelColor requires deprecated MapPalette.getColor
                        public void render(@NotNull org.bukkit.map.MapView mapView,
                                @NotNull org.bukkit.map.MapCanvas mapCanvas, @NotNull Player p) {
                            for (int x = 0; x < 128; x++) {
                                for (int y = 0; y < 128; y++) {
                                    int idx = y * 128 + x;
                                    if (idx < pixels.length) {
                                        mapCanvas.setPixel(x, y, pixels[idx]);
                                    }
                                }
                            }
                        }
                    });
                }
                org.bukkit.inventory.meta.MapMeta finalMeta = (org.bukkit.inventory.meta.MapMeta) item.getItemMeta();
                if (finalMeta != null) {
                    finalMeta.setMapView(view);
                    item.setItemMeta(finalMeta);
                }
            }
        } catch (Exception e) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.WARNING, "Failed to apply custom map canvas renderer: {0}",
                        e.getMessage());
            }
        }
    }

    private void updateNmsMapBuffer(org.bukkit.map.MapView view, byte[] canvasPixels) {
        try {
            Object targetMap = findNmsWorldMapObject(view);
            if (targetMap == null) return;
            Class<?> targetClass = targetMap.getClass();
            while (targetClass != null && targetClass != Object.class) {
                if (tryInjectCanvasPixelsIntoField(targetClass, targetMap, canvasPixels)) {
                    markMapDataDirty(targetClass, targetMap);
                    break;
                }
                targetClass = targetClass.getSuperclass();
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.FINE, "NMS map buffer reflection skipped: {0}", e.getMessage());
        }
    }

    private Object findNmsWorldMapObject(Object target) {
        Class<?> currentClass = target.getClass();
        while (currentClass != null && currentClass != Object.class) {
            for (java.lang.reflect.Field field : currentClass.getDeclaredFields()) {
                field.setAccessible(true);
                try {
                    Object val = field.get(target);
                    if (val != null && (val.getClass().getName().contains("WorldMap")
                            || val.getClass().getName().contains("MapItemSavedData")
                            || val.getClass().getName().contains("MapData")
                            || val.getClass().getName().contains("SavedData"))) {
                        return val;
                    }
                } catch (Exception _) {
                    // Ignore field access exceptions during reflection lookup
                }
            }
            currentClass = currentClass.getSuperclass();
        }
        return null;
    }

    private boolean tryInjectCanvasPixelsIntoField(Class<?> targetClass, Object targetMap, byte[] canvasPixels) {
        for (java.lang.reflect.Field field : targetClass.getDeclaredFields()) {
            field.setAccessible(true);
            if (field.getType() == byte[].class) {
                try {
                    byte[] rawColors = (byte[]) field.get(targetMap);
                    if (rawColors != null && rawColors.length >= 16384) {
                        System.arraycopy(canvasPixels, 0, rawColors, 0, Math.min(canvasPixels.length, 16384));
                        return true;
                    }
                } catch (Exception _) {
                    // Ignore reflection read/write failures
                }
            }
        }
        return false;
    }

    private void markMapDataDirty(Class<?> targetClass, Object targetMap) {
        if (tryInvokeDirtyMethod(targetClass, targetMap, "setDirty", true)) return;
        if (tryInvokeDirtyNoArgMethod(targetClass, targetMap, "setDirty")) return;
        setDirtyFieldFallback(targetClass, targetMap);
    }

    private boolean tryInvokeDirtyMethod(Class<?> targetClass, Object targetMap, String methodName, boolean value) {
        try {
            java.lang.reflect.Method method = targetClass.getMethod(methodName, boolean.class);
            method.invoke(targetMap, value);
            return true;
        } catch (Exception _) {
            return false;
        }
    }

    private boolean tryInvokeDirtyNoArgMethod(Class<?> targetClass, Object targetMap, String methodName) {
        try {
            java.lang.reflect.Method method = targetClass.getMethod(methodName);
            method.invoke(targetMap);
            return true;
        } catch (Exception _) {
            return false;
        }
    }

    private void setDirtyFieldFallback(Class<?> targetClass, Object targetMap) {
        for (java.lang.reflect.Field boolField : targetClass.getDeclaredFields()) {
            if (boolField.getType() == boolean.class && boolField.getName().toLowerCase().contains("dirty")) {
                boolField.setAccessible(true);
                try {
                    boolField.setBoolean(targetMap, true);
                } catch (Exception _) {
                    // Ignore field mutation failure
                }
            }
        }
    }

    private void writeMapDatFiles(org.bukkit.map.MapView view, byte[] canvasPixels) {
        try {
            org.bukkit.World mainWorld = Bukkit.getWorlds().get(0);
            java.io.File rootFolder = mainWorld.getWorldFolder();
            java.io.File mapsFolder = new java.io.File(rootFolder, "data/minecraft/maps");
            if (!mapsFolder.exists())
                mapsFolder.mkdirs();

            java.io.File mapFileModern = new java.io.File(mapsFolder, view.getId() + ".dat");
            java.io.File mapFileLegacy = new java.io.File(mapsFolder, "map_" + view.getId() + ".dat");

            if (canvasPixels != null && canvasPixels.length >= 16384) {
                for (java.io.File mapFile : new java.io.File[] { mapFileModern, mapFileLegacy }) {
                    writeSingleMapDatFile(view, mapFile, canvasPixels);
                }
            }
        } catch (Exception _) {
            // Ignore world folder retrieval failures
        }
    }

    private void copyMapDisplayMeta(org.bukkit.inventory.meta.MapMeta source, org.bukkit.inventory.meta.MapMeta target) {
        try {
            if (source.hasDisplayName()) {
                target.displayName(source.displayName());
            }
            if (source.hasLore()) {
                target.lore(source.lore());
            }
        } catch (LinkageError _) {
            copyLegacyDisplayMeta(source, target);
        }

        try {
            if (source.hasCustomModelDataComponent()) {
                target.setCustomModelDataComponent(source.getCustomModelDataComponent());
            }
        } catch (LinkageError _) {
            copyLegacyCustomModelData(source, target);
        }
    }

    @SuppressWarnings("deprecation")
    private void copyLegacyDisplayMeta(org.bukkit.inventory.meta.MapMeta source, org.bukkit.inventory.meta.MapMeta target) {
        if (source.hasDisplayName()) {
            target.setDisplayName(source.getDisplayName());
        }
        if (source.hasLore()) {
            target.setLore(source.getLore());
        }
    }

    @SuppressWarnings("deprecation")
    private void copyLegacyCustomModelData(org.bukkit.inventory.meta.MapMeta source, org.bukkit.inventory.meta.MapMeta target) {
        if (source.hasCustomModelData()) {
            target.setCustomModelData(source.getCustomModelData());
        }
    }

    private void writeSingleMapDatFile(org.bukkit.map.MapView view, java.io.File mapFile, byte[] canvasPixels) {
        try {
            de.tr7zw.changeme.nbtapi.iface.NBTFileHandle nbtFile = de.tr7zw.changeme.nbtapi.NBT.getFileHandle(mapFile);
            de.tr7zw.changeme.nbtapi.iface.ReadWriteNBT nbtData = nbtFile.getOrCreateCompound("data");
            nbtData.setByte("scale", view.getScale().getValue());
            nbtData.setByte("dimension", (byte) 0);
            nbtData.setByte("trackingPosition", (byte) 0);
            nbtData.setByte("unlimitedTracking", (byte) 0);
            nbtData.setByte("locked", (byte) (view.isLocked() ? 1 : 0));
            nbtData.setInteger("xCenter", view.getCenterX());
            nbtData.setInteger("zCenter", view.getCenterZ());
            nbtData.setByteArray("colors", canvasPixels);
            nbtFile.save();
        } catch (Exception e) {
            plugin.getLogger().log(Level.FINE, "NBT map file creation fallback error: {0}", e.getMessage());
        }
    }

    private void spawnCompanion(Player player, PlayerData.CompanionSnapshot snap) {
        try {
            org.bukkit.entity.EntityType entityType = org.bukkit.entity.EntityType.valueOf(snap.entityType);
            Class<? extends org.bukkit.entity.Entity> entityClass = entityType.getEntityClass();
            org.bukkit.Location loc = player.getLocation();
            if (entityClass != null && loc != null) {
                player.getWorld().spawn(
                        loc,
                        entityClass,
                        org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CUSTOM,
                        entity -> {
                            if (entity != null) {
                                applyCompanionProperties(player, entity, snap);
                            }
                        });
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "[mc-data-bridge] Failed to reconstruct companion {0}: {1}",
                    new Object[] { snap.entityType, e.getMessage() });
        }
    }

    @SuppressWarnings("deprecation")
    private void applyCompanionProperties(Player player, org.bukkit.entity.Entity entity,
            PlayerData.CompanionSnapshot snap) {
        // Inject NBT before entity enters world tick
        if (snap.nbtData != null && !snap.nbtData.isEmpty()) {
            try {
                de.tr7zw.changeme.nbtapi.NBT.modify(entity,
                        (java.util.function.Consumer<de.tr7zw.changeme.nbtapi.iface.ReadWriteNBT>) nbt -> {
                            de.tr7zw.changeme.nbtapi.iface.ReadWriteNBT sourceNbt = de.tr7zw.changeme.nbtapi.NBT
                                    .parseNBT(snap.nbtData);
                            sourceNbt.removeKey("UUID");
                            sourceNbt.removeKey("UUIDMost");
                            sourceNbt.removeKey("UUIDLeast");
                            sourceNbt.removeKey("Pos");
                            sourceNbt.removeKey("Motion");
                            sourceNbt.removeKey("Rotation");
                            sourceNbt.removeKey("Dimension");
                            sourceNbt.removeKey("WorldUUIDMost");
                            sourceNbt.removeKey("WorldUUIDLeast");
                            sourceNbt.removeKey("OnGround");
                            sourceNbt.removeKey("FallDistance");
                            sourceNbt.removeKey("PortalCooldown");
                            nbt.mergeCompound(sourceNbt);
                        });
            } catch (Exception _) {
                /* NBT injection failed — spawn bare entity */ }
        }
        // Re-bind ownership
        if (entity instanceof org.bukkit.entity.Tameable tame) {
            tame.setTamed(true);
            tame.setOwner(player);
        }
        if (entity instanceof org.bukkit.entity.Sittable sittable) {
            sittable.setSitting(snap.isSitting);
        }
        if (snap.customName != null) {
            entity.setCustomName(snap.customName);
            entity.setCustomNameVisible(true);
        }

        // Attach to shoulder if it was on shoulder
        try {
            if (snap.getIsOnShoulderLeft() != null && snap.getIsOnShoulderLeft()) {
                player.setShoulderEntityLeft(entity);
            } else if (snap.getIsOnShoulderRight() != null && snap.getIsOnShoulderRight()) {
                player.setShoulderEntityRight(entity);
            }
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Failed to set shoulder entity for {0}: {1}",
                    new Object[] { player.getName(), e.getMessage() });
        }
    }

    public PlayerData loadPlayerData(UUID uuid) {
        return loadPlayerData(uuid, null);
    }

    public PlayerData loadPlayerData(UUID uuid, String name) {
        try {
            return databaseManager.loadPlayerDataComponents(plugin, uuid, name);
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to load player data for {0}: {1}",
                    new Object[] { uuid, e.getMessage() });
        }
        return null;
    }

    public PlayerData loadPlayerData(UUID uuid, String name, String gameMode) {
        try {
            return databaseManager.loadPlayerDataComponents(plugin, uuid, name, gameMode);
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, "Failed to load player data for {0}: {1}",
                    new Object[] { uuid, e.getMessage() });
        }
        return null;
    }

    public void setPlayerBeingEdited(UUID uuid, boolean isBeingEdited) {
        if (uuid == null)
            return;
        if (isBeingEdited) {
            editedPlayers.put(uuid, true);
        } else {
            editedPlayers.remove(uuid);
        }
    }

    public boolean isPlayerBeingEdited(UUID uuid) {
        return uuid != null && editedPlayers.containsKey(uuid);
    }

    public boolean isPlayerLocked(UUID uuid) {
        return uuid != null && (switchingPlayers.containsKey(uuid) || savingPlayers.containsKey(uuid)
                || editedPlayers.containsKey(uuid));
    }

    private void safelyCloseInventory(Player player) {
        if (player == null)
            return;
        try {
            com.digitalserverhost.plugins.utils.SchedulerUtils.runOnEntity(plugin, player, player::closeInventory);
        } catch (Exception e) {
            if (plugin.isDebugMode()) {
                plugin.getLogger().log(Level.WARNING, "Failed to close inventory for {0}: {1}",
                        new Object[] { player.getName(), e.getMessage() });
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClick(org.bukkit.event.inventory.InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && isPlayerLocked(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryDrag(org.bukkit.event.inventory.InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && isPlayerLocked(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerDropItem(org.bukkit.event.player.PlayerDropItemEvent event) {
        if (isPlayerLocked(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityPickupItem(org.bukkit.event.entity.EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && isPlayerLocked(player.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerInteract(org.bukkit.event.player.PlayerInteractEvent event) {
        if (isPlayerLocked(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
            event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
            event.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerInteractEntity(org.bukkit.event.player.PlayerInteractEntityEvent event) {
        if (isPlayerLocked(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }
}

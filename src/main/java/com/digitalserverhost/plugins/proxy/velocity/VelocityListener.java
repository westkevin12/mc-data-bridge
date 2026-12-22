package com.digitalserverhost.plugins.proxy.velocity;

import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.KickedFromServerEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;

public class VelocityListener {

    private final VelocityMCDataBridge plugin;

    public VelocityListener(VelocityMCDataBridge plugin) {
        this.plugin = plugin;
    }

    @Subscribe(order = PostOrder.LAST)
    public void onServerPreConnect(ServerPreConnectEvent event) {
        if (!event.getResult().isAllowed()) {
            return;
        }
        Player player = event.getPlayer();
        player.getCurrentServer().ifPresent(currentServer ->
            event.getResult().getServer().ifPresent(targetServer -> {
                if (targetServer.getServerInfo().equals(currentServer.getServerInfo())) {
                    return;
                }
                plugin.getLogger().info("Player " + player.getUsername() + " is switching from "
                        + currentServer.getServerInfo().getName() + " to "
                        + targetServer.getServerInfo().getName() + ". Requesting data save.");
                sendSubchannelMessage(currentServer, "SaveAndRelease", player);
            })
        );
    }

    @Subscribe(order = PostOrder.LAST)
    public void onKickedFromServer(KickedFromServerEvent event) {
        Player player = event.getPlayer();
        player.getCurrentServer().ifPresent(currentServer -> {
            // Only roll back if the kick came from a different target server and the player stays on their origin server
            if (event.getServer().getServerInfo().equals(currentServer.getServerInfo())) {
                return;
            }
            boolean stayingOnOrigin = event.getResult() instanceof KickedFromServerEvent.Notify
                    || (event.getResult() instanceof KickedFromServerEvent.RedirectPlayer redirect
                            && redirect.getServer().getServerInfo().equals(currentServer.getServerInfo()));
            if (stayingOnOrigin) {
                plugin.getLogger().info("Server switch to " + event.getServer().getServerInfo().getName()
                        + " failed for " + player.getUsername() + "; requesting lock rollback on "
                        + currentServer.getServerInfo().getName() + ".");
                sendSubchannelMessage(currentServer, "CancelSwitch", player);
            }
        });
    }

    private void sendSubchannelMessage(ServerConnection server, String subchannel, Player player) {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeUTF(subchannel);
        out.writeUTF(java.util.Objects.requireNonNull(player.getUniqueId().toString(), "UUID string cannot be null"));
        server.sendPluginMessage(plugin.getChannel(), out.toByteArray());
    }
}

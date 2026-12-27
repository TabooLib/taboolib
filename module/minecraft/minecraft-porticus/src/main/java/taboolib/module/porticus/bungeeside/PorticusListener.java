package taboolib.module.porticus.bungeeside;

import net.md_5.bungee.BungeeCord;
import net.md_5.bungee.api.ProxyServer;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.event.PluginMessageEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.api.scheduler.ScheduledTask;
import net.md_5.bungee.event.EventHandler;
import org.jetbrains.annotations.NotNull;
import taboolib.common.TabooLib;
import taboolib.common.runtime.PluginContext;
import taboolib.common.runtime.ScopedContext;
import taboolib.module.porticus.Porticus;
import taboolib.module.porticus.PorticusMission;
import taboolib.module.porticus.common.Message;
import taboolib.module.porticus.common.MessageReader;

import java.io.IOException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * @author Bkm016
 * @since 2018-04-16
 */
@SuppressWarnings("DuplicatedCode")
public class PorticusListener implements Listener {

    private final PluginContext ownerCtx;
    private final String channelId;
    private final CopyOnWriteArrayList<PorticusMission> missions;
    private final MessageReader reader = new MessageReader();

    public PorticusListener() {
        this(TabooLib.activeContext());
    }

    public PorticusListener(@NotNull PluginContext ownerCtx) {
        this.ownerCtx = ownerCtx;
        this.channelId = Porticus.channelIdFor(ownerCtx);
        this.missions = Porticus.missionsFor(ownerCtx);
        Plugin plugin = (Plugin) ownerCtx.getNativePlugin();
        if (Porticus.acquireBungeeChannel(channelId)) {
            ProxyServer.getInstance().registerChannel(channelId);
        }
        ProxyServer.getInstance().getPluginManager().registerListener(plugin, this);
        ScheduledTask task = BungeeCord.getInstance().getScheduler().schedule(plugin, () -> {
            if (ownerCtx.isClosed()) {
                return;
            }
            ScopedContext.runWith(ownerCtx, () -> {
                for (PorticusMission mission : missions) {
                    if (mission.isTimeout()) {
                        if (mission.getTimeoutRunnable() != null) {
                            try {
                                mission.getTimeoutRunnable().run();
                            } catch (Throwable t) {
                                t.printStackTrace();
                            }
                        }
                        missions.remove(mission);
                    }
                }
            });
        }, 1, 1, TimeUnit.SECONDS);
        ownerCtx.registerCloseable(() -> {
            task.cancel();
            ProxyServer.getInstance().getPluginManager().unregisterListener(this);
            if (Porticus.releaseBungeeChannel(channelId)) {
                ProxyServer.getInstance().unregisterChannel(channelId);
            }
            missions.clear();
            reader.clear();
        });
    }

    @EventHandler
    public void e(PorticusBungeeEvent e) {
        if (e.isCancelled() || ownerCtx.isClosed()) {
            return;
        }
        if (e.getOwnerCtx() != null && e.getOwnerCtx() != ownerCtx) {
            return;
        }
        if (e.getChannelId() != null && !e.getChannelId().equalsIgnoreCase(channelId)) {
            return;
        }
        ScopedContext.runWith(ownerCtx, () -> {
            if (e.getArgs().length > 0 && e.get(0).equals("porticus")) {
                switch (e.getOrElse(1, "")) {
                    case "connect": {
                        String playerName = e.getOrNull(2);
                        String serverName = e.getOrNull(3);
                        if (playerName != null && serverName != null) {
                            ProxiedPlayer proxiedPlayer = ProxyServer.getInstance().getPlayer(playerName);
                            ServerInfo serverInfo = ProxyServer.getInstance().getServerInfo(serverName);
                            if (proxiedPlayer != null && serverInfo != null) {
                                proxiedPlayer.connect(serverInfo);
                            }
                        }
                        break;
                    }
                    case "whois": {
                        String playerName = e.getOrNull(2);
                        if (playerName != null) {
                            ProxiedPlayer proxiedPlayer = ProxyServer.getInstance().getPlayer(playerName);
                            if (proxiedPlayer != null && proxiedPlayer.getServer() != null) {
                                e.response(proxiedPlayer.getServer().getInfo().getName());
                            }
                        }
                        break;
                    }
                    default:
                        break;
                }
            } else {
                for (PorticusMission mission : missions) {
                    if (mission.getUID().equals(e.getUID())) {
                        if (mission.getResponseConsumer() != null) {
                            try {
                                mission.getResponseConsumer().accept(e.getArgs());
                            } catch (Throwable t) {
                                t.printStackTrace();
                            }
                        }
                        missions.remove(mission);
                    }
                }
            }
        });
    }

    @EventHandler
    public void e(PluginMessageEvent e) {
        if (e.isCancelled() || ownerCtx.isClosed()) {
            return;
        }
        if (e.getSender() instanceof Server && e.getTag().equalsIgnoreCase(channelId)) {
            ScopedContext.runWith(ownerCtx, () -> {
                try {
                    Message message = reader.readPacket(e.getData());
                    if (message.isCompleted() && !message.getMessages().isEmpty()) {
                        PorticusBungeeEvent.call(ownerCtx, channelId, (Server) e.getSender(), message.getMessages().get(0).getUID(), message.build());
                    }
                } catch (IOException ex) {
                    ex.printStackTrace();
                }
            });
        }
    }
}

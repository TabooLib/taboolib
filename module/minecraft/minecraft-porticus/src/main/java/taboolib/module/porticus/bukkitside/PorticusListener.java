package taboolib.module.porticus.bukkitside;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.scheduler.BukkitTask;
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

/**
 * @author 坏黑
 * @since 2020-10-15
 */
@SuppressWarnings("DuplicatedCode")
public class PorticusListener implements Listener, PluginMessageListener {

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
        Bukkit.getPluginManager().registerEvents(this, plugin);
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin, channelId, this);
        Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, channelId);
        BukkitTask task = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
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
        }, 0, 20);
        ownerCtx.registerCloseable(() -> {
            task.cancel();
            HandlerList.unregisterAll(this);
            Bukkit.getMessenger().unregisterIncomingPluginChannel(plugin, channelId, this);
            Bukkit.getMessenger().unregisterOutgoingPluginChannel(plugin, channelId);
            missions.clear();
            reader.clear();
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void e(PorticusBukkitEvent e) {
        if (ownerCtx.isClosed()) {
            return;
        }
        if (e.getOwnerCtx() != null && e.getOwnerCtx() != ownerCtx) {
            return;
        }
        if (e.getChannelId() != null && !e.getChannelId().equalsIgnoreCase(channelId)) {
            return;
        }
        ScopedContext.runWith(ownerCtx, () -> {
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
        });
    }

    @Override
    public void onPluginMessageReceived(@NotNull String channel, @NotNull Player player, @NotNull byte[] bytes) {
        if (!ownerCtx.isClosed() && channel.equalsIgnoreCase(channelId)) {
            ScopedContext.runWith(ownerCtx, () -> {
                try {
                    Message message = reader.readPacket(bytes);
                    if (message.isCompleted() && !message.getMessages().isEmpty()) {
                        PorticusBukkitEvent.call(ownerCtx, channelId, player, message.getMessages().get(0).getUID(), message.build());
                    }
                } catch (IOException ex) {
                    ex.printStackTrace();
                }
            });
        }
    }
}

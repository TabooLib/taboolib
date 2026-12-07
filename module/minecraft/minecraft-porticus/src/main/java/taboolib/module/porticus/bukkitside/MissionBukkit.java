package taboolib.module.porticus.bukkitside;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import taboolib.common.TabooLib;
import taboolib.common.runtime.PluginContext;
import taboolib.module.porticus.Porticus;
import taboolib.module.porticus.PorticusMission;
import taboolib.module.porticus.common.MessageBuilder;

import java.io.IOException;
import java.util.UUID;

/**
 * Porticus
 * taboolib.module.porticus.bukkitside.MissionBukkit
 *
 * @author bkm016
 * @since 2020/10/15 10:03 下午
 */
public class MissionBukkit extends PorticusMission {

    public MissionBukkit() {
        this(TabooLib.activeContext());
    }

    public MissionBukkit(UUID uid) {
        this(TabooLib.activeContext(), uid);
    }

    public MissionBukkit(@NotNull PluginContext ownerCtx) {
        super(ownerCtx);
    }

    public MissionBukkit(@NotNull PluginContext ownerCtx, UUID uid) {
        super(ownerCtx, uid);
    }

    @Override
    public void run(@NotNull Object target) {
        if (ownerCtx != null && ownerCtx.isClosed()) {
            return;
        }
        super.run(target);
        if (target instanceof Player) {
            sendBukkitMessage((Player) target, command);
        } else {
            throw new IllegalStateException("target must be Player");
        }
    }

    public void sendBukkitMessage(Player player, String[] command) {
        if (ownerCtx == null || ownerCtx.isClosed()) {
            return;
        }
        Plugin plugin = (Plugin) ownerCtx.getNativePlugin();
        if (plugin == null || !plugin.isEnabled()) {
            return;
        }
        String channelId = Porticus.channelIdFor(ownerCtx);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            if (ownerCtx.isClosed() || !plugin.isEnabled()) {
                return;
            }
            try {
                for (byte[] bytes : MessageBuilder.create(command)) {
                    player.sendPluginMessage(plugin, channelId, bytes);
                }
            } catch (IOException e) {
                e.printStackTrace();
            }
        });
    }
}

package taboolib.module.porticus.bungeeside;

import net.md_5.bungee.BungeeCord;
import net.md_5.bungee.api.config.ServerInfo;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.plugin.Plugin;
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
 * taboolib.module.porticus.bungeeside.MissionBungee
 *
 * @author bkm016
 * @since 2020/10/15 10:06 下午
 */
public class MissionBungee extends PorticusMission {

    public MissionBungee() {
        this(TabooLib.activeContext());
    }

    public MissionBungee(UUID uid) {
        this(TabooLib.activeContext(), uid);
    }

    public MissionBungee(@NotNull PluginContext ownerCtx) {
        super(ownerCtx);
    }

    public MissionBungee(@NotNull PluginContext ownerCtx, UUID uid) {
        super(ownerCtx, uid);
    }

    @Override
    public void run(@NotNull Object target) {
        if (ownerCtx != null && ownerCtx.isClosed()) {
            return;
        }
        super.run(target);
        if (target instanceof Server) {
            sendBungeeMessage(ownerCtx, ((Server) target).getInfo(), command);
        } else if (target instanceof ServerInfo) {
            sendBungeeMessage(ownerCtx, (ServerInfo) target, command);
        } else if (target instanceof ProxiedPlayer) {
            sendBungeeMessage(ownerCtx, ((ProxiedPlayer) target).getServer().getInfo(), command);
        } else {
            throw new IllegalStateException("target must be Server or ProxiedPlayer");
        }
    }

    public static void sendBungeeMessage(ProxiedPlayer player, String... args) {
        sendBungeeMessage(player.getServer(), args);
    }

    public static void sendBungeeMessage(Server server, String... args) {
        sendBungeeMessage(server.getInfo(), args);
    }

    public static void sendBungeeMessage(ServerInfo server, String... args) {
        sendBungeeMessage(TabooLib.activeContext(), server, args);
    }

    private static void sendBungeeMessage(PluginContext ctx, ServerInfo server, String... args) {
        if (ctx == null || ctx.isClosed()) {
            return;
        }
        Plugin plugin = (Plugin) ctx.getNativePlugin();
        if (plugin == null) {
            return;
        }
        String channelId = Porticus.channelIdFor(ctx);
        BungeeCord.getInstance().getScheduler().runAsync(plugin, () -> {
            if (ctx.isClosed()) {
                return;
            }
            try {
                for (byte[] bytes : MessageBuilder.create(args)) {
                    server.sendData(channelId, bytes);
                }
            } catch (IOException e) {
                e.printStackTrace();
            }
        });
    }
}

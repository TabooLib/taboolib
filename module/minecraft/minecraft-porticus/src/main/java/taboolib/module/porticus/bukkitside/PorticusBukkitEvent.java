package taboolib.module.porticus.bukkitside;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import taboolib.common.TabooLib;
import taboolib.common.runtime.PluginContext;
import taboolib.module.porticus.API;
import taboolib.module.porticus.Porticus;
import taboolib.module.porticus.common.Response;

import java.util.UUID;

/**
 * @author 坏黑
 * @since 2018-04-16
 */
public class PorticusBukkitEvent extends Event implements Response {

    protected static final HandlerList handlers = new HandlerList();

    @Nullable
    private final PluginContext ownerCtx;
    @Nullable
    private final String channelId;
    private final Player sender;
    private final String[] args;
    private final UUID uid;

    public static void call(Player sender, UUID uid, String[] args) {
        PluginContext ctx = TabooLib.activeContextOrNull();
        call(ctx, ctx != null ? Porticus.channelIdFor(ctx) : null, sender, uid, args);
    }

    public static void call(@Nullable PluginContext ownerCtx, @Nullable String channelId, Player sender, UUID uid, String[] args) {
        Bukkit.getPluginManager().callEvent(new PorticusBukkitEvent(ownerCtx, channelId, sender, uid, args));
    }

    PorticusBukkitEvent(Player sender, UUID uid, String[] args) {
        this(null, null, sender, uid, args);
    }

    PorticusBukkitEvent(@Nullable PluginContext ownerCtx, @Nullable String channelId, Player sender, UUID uid, String[] args) {
        this.ownerCtx = ownerCtx;
        this.channelId = channelId;
        this.sender = sender;
        this.args = args;
        this.uid = uid;
    }

    @Override
    public void response(String... args) {
        API api = ownerCtx != null ? Porticus.apiFor(ownerCtx) : Porticus.getAPI();
        if (api != null) {
            api.createMission(uid).command(args).run(sender);
        }
    }

    @Nullable
    public PluginContext getOwnerCtx() {
        return ownerCtx;
    }

    @Nullable
    public String getChannelId() {
        return channelId;
    }

    @NotNull
    public String get(int index) {
        return this.args[index];
    }

    @NotNull
    public String getOrElse(int index, String orElse) {
        return index < this.args.length ? this.args[index] : orElse;
    }

    @Nullable
    public String getOrNull(int index) {
        return index < this.args.length ? this.args[index] : null;
    }

    public Player getSender() {
        return this.sender;
    }

    public String[] getArgs() {
        return this.args;
    }

    public UUID getUID() {
        return this.uid;
    }

    @NotNull
    @Override
    public HandlerList getHandlers() {
        return handlers;
    }

    protected static HandlerList getHandlerList() {
        return handlers;
    }
}

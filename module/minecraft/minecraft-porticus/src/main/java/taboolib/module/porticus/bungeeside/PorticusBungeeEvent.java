package taboolib.module.porticus.bungeeside;

import net.md_5.bungee.BungeeCord;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.plugin.Cancellable;
import net.md_5.bungee.api.plugin.Event;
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
public class PorticusBungeeEvent extends Event implements Cancellable, Response {

	@Nullable
	private final PluginContext ownerCtx;
	@Nullable
	private final String channelId;
	private final Server sender;
	private final String[] args;
	private final UUID uid;
	private boolean cancel;

	public static void call(Server sender, UUID uid, String[] args) {
		PluginContext ctx = TabooLib.activeContextOrNull();
		call(ctx, ctx != null ? Porticus.channelIdFor(ctx) : null, sender, uid, args);
	}

	public static void call(@Nullable PluginContext ownerCtx, @Nullable String channelId, Server sender, UUID uid, String[] args) {
		BungeeCord.getInstance().getPluginManager().callEvent(new PorticusBungeeEvent(ownerCtx, channelId, sender, uid, args));
	}

	PorticusBungeeEvent(Server sender, UUID uid, String[] args) {
		this(null, null, sender, uid, args);
	}

	PorticusBungeeEvent(@Nullable PluginContext ownerCtx, @Nullable String channelId, Server sender, UUID uid, String[] args) {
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

	@Override
	public boolean isCancelled() {
		return this.cancel;
	}
	
	@Override
	public void setCancelled(boolean cancel) {
		this.cancel = cancel;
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

	public Server getSender() {
		return sender;
	}

	public String[] getArgs() {
		return this.args;
	}

	public UUID getUID() {
		return this.uid;
	}
}

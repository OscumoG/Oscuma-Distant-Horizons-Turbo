package oscuma.dhturbo;

import no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin;
import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;

/** Delegated /dhs turbo commands. Centre coordinates are blocks; only the radius is in chunks. */
public final class TurboWarmupCommand {
    private static final String PURPLE = ChatColor.DARK_PURPLE.toString();
    private static final String YELLOW = ChatColor.YELLOW.toString();
    private final DhSupportBukkitPlugin plugin;
    private final TurboPrefetcher prefetcher;

    public TurboWarmupCommand(DhSupportBukkitPlugin plugin, TurboPrefetcher prefetcher) {
        this.plugin = plugin; this.prefetcher = prefetcher;
    }

    /** args excludes both the command name and the initial "turbo" subcommand. */
    public boolean execute(CommandSender sender, String[] args) {
        if (!sender.hasPermission("distant_horizons.admin")) {
            reply(sender, PURPLE + "No tienes permiso para administrar Turbo."); return true;
        }
        if (prefetcher == null) {
            reply(sender, PURPLE + "Turbo no está disponible. Revisa turbo_enabled y los mundos configurados."); return true;
        }
        if (args.length == 0) { usage(sender); return true; }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "status" -> {
                if (args.length != 1) { usage(sender); break; }
                showStatus(sender, prefetcher.status());
            }
            case "stop" -> {
                if (args.length != 1) { usage(sender); break; }
                prefetcher.stop().whenComplete((status, error) -> {
                    if (error != null) failure(sender, error);
                    else reply(sender, PURPLE + "Preparación detenida. " + YELLOW + status.inFlight()
                        + PURPLE + " solicitudes ya aceptadas pueden terminar y guardar sus LODs.");
                });
            }
            case "resume" -> {
                if (args.length != 1) { usage(sender); break; }
                prefetcher.resume().whenComplete((status, error) -> {
                    if (error != null) failure(sender, error);
                    else reply(sender, PURPLE + "Anticipación por movimiento " + YELLOW
                        + (status.automaticEnabled() ? "reanudada" : "desactivada en la configuración")
                        + PURPLE + ". Para preparar otra área usa /dhs turbo pregen.");
                });
            }
            case "pregen" -> pregen(sender, args);
            default -> usage(sender);
        }
        return true;
    }

    private void pregen(CommandSender sender, String[] args) {
        if (args.length < 5 || args.length > 6) { usage(sender); return; }
        final int x, z, radius, detail;
        try {
            x = Integer.parseInt(args[2]); z = Integer.parseInt(args[3]); radius = Integer.parseInt(args[4]);
            detail = args.length == 5 || args[5].equalsIgnoreCase("progressive") ? 0 : Integer.parseInt(args[5]);
            // Validate before scheduling any Bukkit work. This only allocates three small bounds records.
            new TurboPrefetchPlanner.Plan(x, z, radius, detail);
        } catch (NumberFormatException invalid) {
            reply(sender, PURPLE + "Usa coordenadas enteras en bloques, radio de 1 a 1024 chunks y detalle 6, 7, 8 o progressive.");
            return;
        } catch (IllegalArgumentException invalid) {
            reply(sender, PURPLE + invalid.getMessage()); return;
        }
        try {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, () -> {
                var world = plugin.getWorld(args[1]);
                if (world == null) { reply(sender, PURPLE + "Mundo no encontrado: " + YELLOW + args[1]); return; }
                prefetcher.start(world.getUID(), world.getName(), x, z, radius, detail).whenComplete((status, error) -> {
                    if (error != null) { failure(sender, error); return; }
                    reply(sender, PURPLE + "Preparación iniciada en " + YELLOW + status.worldName() + PURPLE + ", centro "
                        + YELLOW + x + ", " + z + " bloques" + PURPLE + ", radio " + YELLOW + radius + " chunks"
                        + PURPLE + ", " + YELLOW + status.total() + " secciones" + PURPLE + ".");
                    reply(sender, PURPLE + "Orden: " + YELLOW + (detail == 0 ? "8 → 7 → 6" : Integer.toString(detail))
                        + PURPLE + ". Consulta /dhs turbo status; pausa con /dhs turbo stop.");
                    reply(sender, PURPLE + "Se preparan LODs; el plan no se reanuda tras reiniciar o recargar. Los LODs guardados se conservan.");
                });
            });
        } catch (IllegalStateException stopped) { failure(sender, stopped); }
    }

    private void showStatus(CommandSender sender, TurboPrefetcher.Status status) {
        reply(sender, PURPLE + "Turbo: " + YELLOW + status.state() + PURPLE + ". Anticipación: " + YELLOW
            + (status.suspended() ? "detenida" : status.automaticEnabled() ? "activa" : "desactivada")
            + PURPLE + "; en curso: " + YELLOW + status.inFlight() + PURPLE + "; anticipadas listas: " + YELLOW + status.automaticCompleted() + PURPLE + ".");
        if (status.worldName().isEmpty()) return;
        double percent = status.total() == 0 ? 100 : 100.0 * (status.completed() + status.skipped() + status.failed()) / status.total();
        reply(sender, PURPLE + "Plan " + YELLOW + status.worldName() + PURPLE + " · centro " + YELLOW
            + status.centerX() + ", " + status.centerZ() + " bloques" + PURPLE + " · radio " + YELLOW + status.radiusChunks()
            + " chunks" + PURPLE + " · detalle actual " + YELLOW + status.detail() + PURPLE + ".");
        reply(sender, PURPLE + String.format(Locale.ROOT, "Avance: %.1f%%", percent) + " · " + YELLOW + status.completed()
            + PURPLE + " listas · " + YELLOW + status.skipped() + PURPLE + " omitidas · " + YELLOW + status.failed()
            + PURPLE + " errores · " + YELLOW + status.remaining() + PURPLE + " pendientes de " + YELLOW + status.total() + PURPLE + ".");
        if (status.retried() > 0) reply(sender, PURPLE + "Reintentos por cambios de terreno/capacidad: " + YELLOW + status.retried() + PURPLE + ".");
    }

    private void usage(CommandSender sender) {
        reply(sender, PURPLE + "Uso: " + YELLOW + "/dhs turbo pregen <mundo> <xBloques> <zBloques> <radioChunks> [6|7|8|progressive]");
        reply(sender, PURPLE + "Radio: " + YELLOW + "1–1024 chunks" + PURPLE + "; orden por defecto: " + YELLOW + "8 → 7 → 6"
            + PURPLE + ". Centro X/Z en bloques; se cubre un cuadrado alrededor del centro.");
        reply(sender, YELLOW + "/dhs turbo status" + PURPLE + " · " + YELLOW + "/dhs turbo stop" + PURPLE + " · " + YELLOW + "/dhs turbo resume");
    }

    private void failure(CommandSender sender, Throwable failure) {
        Throwable cause = TurboPrefetcher.unwrap(failure);
        String message = cause instanceof IllegalArgumentException ? cause.getMessage()
            : cause instanceof CancellationException ? "Turbo se está cerrando o recargando."
            : cause instanceof RejectedExecutionException ? "La preparación está ocupada; vuelve a intentarlo."
            : "No se pudo iniciar la preparación: " + cause.getClass().getSimpleName() + ". Revisa el registro.";
        reply(sender, PURPLE + message);
    }

    private void reply(CommandSender sender, String message) {
        if (sender instanceof Player player) {
            try { player.getScheduler().run(plugin, ignored -> player.sendMessage(message), null); }
            catch (IllegalStateException disconnected) { /* Reload/disconnect: never touch a retired player. */ }
        } else sender.sendMessage(message);
    }
}

/*
 * DH Support, server-side support for Distant Horizons.
 * Copyright (C) 2024 Jim C K Flaten
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package no.jckf.dhsupport.core.handler;

import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.configuration.Configuration;
import no.jckf.dhsupport.core.configuration.DhsConfig;
import no.jckf.dhsupport.core.enums.GeneratorPlan;
import oscuma.dhturbo.TurboSectionService;
import no.jckf.dhsupport.core.message.plugin.LevelInitMessage;
import no.jckf.dhsupport.core.message.plugin.LevelInitRequestMessage;
import no.jckf.dhsupport.core.message.plugin.RemotePlayerConfigMessage;
import no.jckf.dhsupport.core.world.WorldInterface;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class PlayerConfigHandler
{
    public final static String USAGE_PERMISSION = "distant_horizons.worlds.%s";

    protected DhSupport dhSupport;

    protected PluginMessageHandler pluginMessageHandler;

    public PlayerConfigHandler(DhSupport dhSupport, PluginMessageHandler pluginMessageHandler)
    {
        this.dhSupport = dhSupport;
        this.pluginMessageHandler = pluginMessageHandler;
    }

    public void register()
    {
        this.pluginMessageHandler.getEventBus().registerHandler(LevelInitRequestMessage.class, (initRequestMessage) -> {
            // TODO: Some sort of Player wrapper or interface object. Bukkit classes should not be imported here.
            Player player = Bukkit.getPlayer(initRequestMessage.getSender());

            if (player == null) {
                return;
            }

            NamespacedKey worldKey = NamespacedKey.fromString(initRequestMessage.getWorldKey());

            // TODO: This too 👎
            UUID worldUuid = null;

            for (World world : Bukkit.getServer().getWorlds()) {
                if (world.getKey().equals(worldKey)) {
                    worldUuid = world.getUID();
                    break;
                }
            }

            if (worldUuid == null) {
                this.dhSupport.warning("Player " + player.getName() + " requested init for unknown world " + worldKey + ".");
                return;
            }

            WorldInterface world = this.dhSupport.getWorldInterface(worldUuid);

            // Clients would refuse this level init. A warning was logged when the world was loaded.
            if (!LevelInitMessage.isValidLevelKey(world.getLevelKey())) {
                this.dhSupport.debug("Not sending level init for world " + world.getName() + " to " + player.getName() + ", as its level key is invalid.");
                return;
            }

            LevelInitMessage levelInitResponse = new LevelInitMessage();
            levelInitResponse.setNamespacedKey(worldKey.toString());
            levelInitResponse.setServerKey(LevelInitMessage.isValidServerKey(world.getServerKey()) ? world.getServerKey() : "");
            levelInitResponse.setLevelKey(world.getLevelKey());
            levelInitResponse.setTime(System.currentTimeMillis());
            this.pluginMessageHandler.sendPluginMessage(initRequestMessage.getSender(), levelInitResponse);
            // The client uses a session-wide generation plan. Refresh it on dimension changes,
            // but never let a request for another world change the current world's limits.
            if (player.getWorld().getUID().equals(worldUuid)) {
                this.sendConfig(player.getUniqueId(), world,
                    this.dhSupport.getPlayerConfiguration(player.getUniqueId(), worldUuid));
            }
        });

        this.pluginMessageHandler.getEventBus().registerHandler(RemotePlayerConfigMessage.class, (configMessage) -> {
            // TODO: Some sort of Player wrapper or interface object. Bukkit classes should not be imported here.
            Player player = Bukkit.getPlayer(configMessage.getSender());

            if (player == null) {
                return;
            }

            Map<UUID, Configuration> playerConfigurations = new HashMap<>();

            for (WorldInterface world : this.dhSupport.getWorldInterfaces().values()) {
                String permission = USAGE_PERMISSION.formatted(world.getName());
                boolean dhUseIsAllowed = !player.isPermissionSet(permission) || player.hasPermission(permission);

                Configuration dhsConfig = world.getConfig();

                Configuration clientConfig = configMessage.toConfiguration();

                // This is not very flexible, but will do for now.
                for (String key : RemotePlayerConfigMessage.KEYS) {
                    //this.dhSupport.getLogger().info("Config key " + key + ":");

                    Object dhsValue = dhsConfig.get(key);
                    Object clientValue = clientConfig.get(key);
                    Object keepValue = null;

                    if (key.equals(DhsConfig.DISTANT_GENERATION_ENABLED)) {
                        if (dhUseIsAllowed) {
                            if (!(boolean) clientValue) {
                                player.sendMessage(ChatColor.GOLD + "This server supports Distant Horizons, but you have disabled Distant Generation in your DH settings.");
                            }
                        } else {
                            this.dhSupport.info("Player " + player.getName() + " has been denied the use of Distant Horizons through permissions.");

                            keepValue = false;
                        }
                    }

                    if (key.equals(DhsConfig.REAL_TIME_UPDATES_ENABLED) && !dhUseIsAllowed) {
                        keepValue = false;
                    }

                    // If no value was found under the new key, read the old key to see if the server's config file is for an older plugin version.
                    if (key.equals(DhsConfig.CLIENT_LOD_REQUEST_CONCURRENCY_LIMIT) && dhsValue == null) {
                        dhsValue = dhsConfig.get(DhsConfig.FULL_DATA_REQUEST_CONCURRENCY_LIMIT);
                    }

                    // The border is a server property, not a negotiated client limit.
                    if (key.equals(DhsConfig.BORDER_CENTER_X) || key.equals(DhsConfig.BORDER_CENTER_Z)
                            || key.equals(DhsConfig.BORDER_RADIUS)) {
                        keepValue = switch (key) {
                            case "border_center_x" -> world.getWorldBorderX();
                            case "border_center_z" -> world.getWorldBorderZ();
                            default -> world.getWorldBorderRadius();
                        };
                        if (keepValue == null) clientConfig.unset(key);
                        else clientConfig.set(key, keepValue);
                        continue;
                    }

                    if (keepValue == null) {
                        if (dhsValue instanceof Boolean dhsBool && clientValue instanceof Boolean clientBool) {
                            keepValue = dhsBool && clientBool;

                            //this.dhSupport.getLogger().info("    Server " + (dhsBool ? "Y" : "N") + " or client " + (clientBool ? "Y" : "N") + " = " + ((boolean) keepValue ? "Y" : "N"));
                        } else if (dhsValue instanceof Integer dhsInt && clientValue instanceof Integer clientInt) {
                            keepValue = dhsInt < clientInt ? dhsInt : clientInt;

                            //this.dhSupport.getLogger().info("    Server " + dhsInt + " or client " + clientInt + " = " + keepValue);
                        } else {
                            //this.dhSupport.getLogger().info("    Uhh... 😵‍💫");
                        }
                    }

                    clientConfig.set(key, keepValue == null ? -1 : keepValue);
                }

                playerConfigurations.put(world.getId(), clientConfig);
            }

            this.dhSupport.setPlayerConfiguration(configMessage.getSender(), playerConfigurations);

            UUID currentWorld = player.getWorld().getUID();
            this.sendConfig(configMessage.getSender(), this.dhSupport.getWorldInterface(currentWorld),
                playerConfigurations.get(currentWorld));
        });
    }

    private void sendConfig(UUID player, WorldInterface world, Configuration config)
    {
        if (world == null || config == null) return;
        RemotePlayerConfigMessage response = new RemotePlayerConfigMessage();
        response.fromConfiguration(config);
        // Legacy V1 data is read at SURFACE by DH 3.4. Do not advertise a CHUNKS pass
        // that would cause an unmodified client to keep requesting the same prediction.
        if (response.getDistantGenerationEnabled() && world.getConfig().getBool(TurboSectionService.ENABLED, false))
            response.setGeneratorPlan(GeneratorPlan.SURFACE_ONLY);
        this.pluginMessageHandler.sendPluginMessage(player, response);
    }
}

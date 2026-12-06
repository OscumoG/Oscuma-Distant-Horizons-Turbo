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
import no.jckf.dhsupport.core.Utils;
import no.jckf.dhsupport.core.bytestream.Decoder;
import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.event.EventBus;
import no.jckf.dhsupport.core.message.MessageTypeRegistry;
import no.jckf.dhsupport.core.message.plugin.*;
import org.jetbrains.annotations.NotNull;

import javax.annotation.Nullable;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class PluginMessageHandler
{
    protected DhSupport dhSupport;

    private MessageTypeRegistry messageTypeRegistry;

    public final String pluginChannel = "distant_horizons:msg";

    // DH 3.4.0, core 121e6ca29bd771fe03a603d120b74b68c3f20ba9 (ModInfo.PROTOCOL_VERSION).
    // Its codecs retain the V1/XZ DTO reader, so existing stored LODs remain usable.
    public final short protocolVersion = 17;

    private EventBus<PluginMessage> eventBus;

    // DH shares its payload receiver across dimensions and configuration updates. A per-world
    // Configuration counter can be reset while earlier payloads are still being transferred.
    private final AtomicInteger nextBufferId = new AtomicInteger();

    // Players whose DH connection has been closed. Their messages are ignored until they reconnect.
    protected Set<UUID> closedConnections = ConcurrentHashMap.newKeySet();

    public PluginMessageHandler(DhSupport dhSupport)
    {
        this.dhSupport = dhSupport;

        this.eventBus = new EventBus<>();

        // Define plugin channel message types.
        this.messageTypeRegistry = new MessageTypeRegistry();
        this.messageTypeRegistry.registerMessageType(0, null);
        this.messageTypeRegistry.registerMessageType(1, CloseReasonMessage.class);
        this.messageTypeRegistry.registerMessageType(2, LevelInitMessage.class);
        this.messageTypeRegistry.registerMessageType(3, LevelInitRequestMessage.class);
        this.messageTypeRegistry.registerMessageType(4, RemotePlayerConfigMessage.class);
        this.messageTypeRegistry.registerMessageType(5, CancelMessage.class);
        this.messageTypeRegistry.registerMessageType(6, ExceptionMessage.class);
        this.messageTypeRegistry.registerMessageType(7, FullDataSourceRequestMessage.class);
        this.messageTypeRegistry.registerMessageType(8, FullDataSourceResponseMessage.class);
        this.messageTypeRegistry.registerMessageType(9, FullDataPartialUpdateMessage.class);
        this.messageTypeRegistry.registerMessageType(10, FullDataChunkMessage.class);
    }

    public void onEnable()
    {

    }

    public void onDisable()
    {

    }

    public void onPlayerDisconnect(UUID playerId)
    {
        this.closedConnections.remove(playerId);
    }

    /** Allocate a wire payload ID shared by downloads and real-time updates. */
    public int nextBufferId()
    {
        return this.nextBufferId.getAndIncrement();
    }

    @Nullable
    public EventBus<PluginMessage> getEventBus()
    {
        return this.eventBus;
    }

    public void onPluginMessageReceived(@NotNull String channel, @NotNull UUID senderUuid, byte[] data)
    {
        if (this.closedConnections.contains(senderUuid)) {
            return;
        }

        PluginMessage message;

        try {
            message = this.readPluginMessage(senderUuid, data);
        } catch (Exception exception) {
            this.dhSupport.warning("Error while parsing incoming plugin message: " + exception.getClass() + " - " + exception.getMessage());
            this.dhSupport.warning("Data was: " + Utils.bytesToHex(data));
            return;
        }

        if (message == null) {
            return;
        }

        if (message instanceof CloseReasonMessage) {
            this.closedConnections.add(senderUuid);

            throw new ConnectionClosedException(((CloseReasonMessage) message).getReason());
        }

        message.setSender(senderUuid);

        this.eventBus.dispatch(message);
    }

    protected PluginMessage readPluginMessage(UUID senderUuid, byte[] data)
    {
        //this.dhSupport.info("Plugin message received. Length: " + data.length);

        Decoder decoder = new Decoder(data);

        // Read the client's protocol version.
        short protocolVersion = decoder.readShort();

        if (protocolVersion != this.protocolVersion) {
            CloseReasonMessage closeReasonMessage = new CloseReasonMessage();

            if (protocolVersion > this.protocolVersion) {
                closeReasonMessage.setReason("This server's DH plugin is outdated. You will not receive any LOD data.");
            } else {
                closeReasonMessage.setReason("Your client's version of DH is outdated. You will not receive any LOD data.");
            }

            this.sendPluginMessage(senderUuid, closeReasonMessage);
            return closeReasonMessage;
        }

        // Read the message type ID.
        short messageTypeId = decoder.readShort();

        Class<? extends PluginMessage> messageClass = (Class<? extends PluginMessage>) this.messageTypeRegistry.getMessageClass(messageTypeId);

        //this.dhSupport.info("Looks like a " + messageClass.getSimpleName());

        PluginMessage message;

        try {
            message = messageClass.getConstructor().newInstance();

            if (message instanceof TrackablePluginMessage) {
                ((TrackablePluginMessage) message).setTracker(decoder.readInt());
            }

            message.decode(decoder);
        } catch (Exception exception) {
            this.dhSupport.warning("Failed to init message class: " + exception.getClass() + " - " + exception.getMessage());
            return null;
        }

        return message;
    }

    public void sendPluginMessage(UUID recipientUuid, PluginMessage message)
    {
        int messageTypeId = this.messageTypeRegistry.getMessageTypeId(message.getClass());

        if (messageTypeId == -1) {
            this.dhSupport.warning("Trying to send unknown message type: " + message.getClass());
            return;
        }

        Encoder encoder = new Encoder(message.bufferSize());

        encoder.writeShort(this.protocolVersion);
        encoder.writeShort(messageTypeId);

        if (message instanceof TrackablePluginMessage) {
            encoder.writeInt(((TrackablePluginMessage) message).getTracker());
        }

        try {
            message.encode(encoder);
        } catch (Exception exception) {
            this.dhSupport.warning("Failed to encode " + message.getClass().getSimpleName());
            exception.printStackTrace();
            return;
        }

        byte[] fullMessage = encoder.toByteArray();

        //this.dhSupport.info("Sending: " + Utils.bytesToHex(fullMessage));

        this.dhSupport.getPluginMessageSender().sendPluginMessage(recipientUuid, this.pluginChannel, fullMessage);
    }
}

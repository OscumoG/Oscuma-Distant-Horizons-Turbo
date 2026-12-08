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
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import no.jckf.dhsupport.core.message.plugin.ExceptionMessage;
import no.jckf.dhsupport.core.message.plugin.FullDataChunkMessage;
import no.jckf.dhsupport.core.message.plugin.FullDataSourceRequestMessage;
import no.jckf.dhsupport.core.message.plugin.FullDataSourceResponseMessage;
import no.jckf.dhsupport.core.world.WorldInterface;
import oscuma.dhturbo.TurboSectionService;
import oscuma.dhturbo.ProtectedChunkException;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

public class LodHandler
{
    public static int CHUNK_SIZE = 1024 * 16; // TODO: Configurable?

    protected DhSupport dhSupport;

    protected PluginMessageHandler pluginMessageHandler;

    protected AtomicInteger requestsInFlight = new AtomicInteger(0);

    public LodHandler(DhSupport dhSupport, PluginMessageHandler pluginMessageHandler)
    {
        this.dhSupport = dhSupport;
        this.pluginMessageHandler = pluginMessageHandler;
    }

    /** Classify expected refusals explicitly; never swallow unrelated failures. */
    static int failureType(Throwable error) {
        Throwable cause=ProtectedChunkException.unwrap(error);
        if(cause instanceof TurboSectionService.SplitRequired)return ExceptionMessage.TYPE_SECTION_REQUIRES_SPLITTING;
        if(cause instanceof java.util.concurrent.RejectedExecutionException||cause instanceof java.util.concurrent.CancellationException)
            return ExceptionMessage.TYPE_RATE_LIMITED;
        return ExceptionMessage.TYPE_REQUEST_REJECTED;
    }

    static boolean expectedFailure(Throwable error) {
        Throwable cause=ProtectedChunkException.unwrap(error);
        return cause instanceof ProtectedChunkException||cause instanceof TurboSectionService.SplitRequired||cause instanceof TurboSectionService.OutsideWorldBorder
            ||cause instanceof java.util.concurrent.RejectedExecutionException||cause instanceof java.util.concurrent.CancellationException;
    }

    public void register()
    {
        this.pluginMessageHandler.getEventBus().registerHandler(FullDataSourceRequestMessage.class, (requestMessage) -> {
            //this.dhSupport.info("LOD request for " + requestMessage.getPosition().getX() + " " + requestMessage.getPosition().getZ());

            Configuration dhsConfig = this.dhSupport.getConfig();

            WorldInterface world = this.dhSupport.getWorldInterfaceByLevelKey(requestMessage.getWorldName());

            if (world == null) {
                ExceptionMessage exceptionMessage = new ExceptionMessage();
                exceptionMessage.isResponseTo(requestMessage);
                exceptionMessage.setTypeId(ExceptionMessage.TYPE_REQUEST_REJECTED);
                exceptionMessage.setMessage("Unknown level " + requestMessage.getWorldName());
                this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), exceptionMessage);
                return;
            }

            UUID worldUuid = world.getId();

            Configuration config = world.getConfig();
            int detail=requestMessage.getPosition().getDetailLevel();
            boolean coarse=detail>6&&detail<=8&&config.getBool(TurboSectionService.ENABLED,false)
                &&config.getBool("turbo_coarse_lods",true);
            if(detail!=6&&!coarse){
                ExceptionMessage exceptionMessage=new ExceptionMessage();
                exceptionMessage.isResponseTo(requestMessage);
                exceptionMessage.setTypeId(ExceptionMessage.TYPE_SECTION_REQUIRES_SPLITTING);
                exceptionMessage.setMessage("Request child sections");
                this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(),exceptionMessage);
                return;
            }
            Configuration playerConfig = this.dhSupport.getPlayerConfiguration(requestMessage.getSender(), worldUuid);

            if (playerConfig == null) {
                ExceptionMessage exceptionMessage = new ExceptionMessage();
                exceptionMessage.isResponseTo(requestMessage);
                exceptionMessage.setTypeId(ExceptionMessage.TYPE_RATE_LIMITED);
                exceptionMessage.setMessage("Session configuration not ready");
                this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), exceptionMessage);
                return;
            }

            if (!config.getBool(DhsConfig.DISTANT_GENERATION_ENABLED, false) || !playerConfig.getBool(DhsConfig.DISTANT_GENERATION_ENABLED, false)) {
                ExceptionMessage exceptionMessage = new ExceptionMessage();
                exceptionMessage.isResponseTo(requestMessage);
                exceptionMessage.setTypeId(ExceptionMessage.TYPE_SECTION_REQUIRES_SPLITTING);
                exceptionMessage.setMessage("Server has disabled distant generation");
                this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), exceptionMessage);
                return;
            }

            SectionPosition position = requestMessage.getPosition();

            String builderType = config.getString(DhsConfig.BUILDER_TYPE);

            if (builderType.equalsIgnoreCase("none") && (coarse || !this.dhSupport.getLodRepository().lodExists(worldUuid, position.getX(), position.getZ()))) {
                ExceptionMessage exceptionMessage = new ExceptionMessage();
                exceptionMessage.isResponseTo(requestMessage);
                exceptionMessage.setTypeId(coarse?ExceptionMessage.TYPE_SECTION_REQUIRES_SPLITTING:ExceptionMessage.TYPE_REQUEST_REJECTED);
                exceptionMessage.setMessage("Server has disabled LOD builder");
                this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), exceptionMessage);
                return;
            }

            if (this.dhSupport.isPaused() && (coarse || !this.dhSupport.getLodRepository().lodExists(worldUuid, position.getX(), position.getZ()))) {
                ExceptionMessage exceptionMessage = new ExceptionMessage();
                exceptionMessage.isResponseTo(requestMessage);
                exceptionMessage.setTypeId(ExceptionMessage.TYPE_REQUEST_REJECTED);
                exceptionMessage.setMessage("Server has paused Distant Horizons");
                this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), exceptionMessage);
                return;
            }

            int clientRateLimit = playerConfig.getInt(DhsConfig.CLIENT_LOD_REQUEST_CONCURRENCY_LIMIT, 0);
            int serverRateLimit = dhsConfig.getInt(DhsConfig.SERVER_LOD_REQUEST_CONCURRENCY_LIMIT, 0);

            // The client runs its sync-on-load and generation queues independently, each against its own limit.
            boolean isSyncRequest = requestMessage.getTimestamp() != null;

            if (isSyncRequest) {
                clientRateLimit = playerConfig.getInt(DhsConfig.LOGIN_DATA_SYNC_RC_LIMIT, 0);
            }

            String activeRequestCounter = isSyncRequest ? "active-sync-requests" : "active-requests";

            boolean exceedsClientRateLimit = playerConfig.increment(activeRequestCounter) > clientRateLimit;
            boolean exceedsServerRateLimit = serverRateLimit > 0 && this.requestsInFlight.incrementAndGet() > serverRateLimit;

            if (exceedsClientRateLimit || exceedsServerRateLimit) {
                if (serverRateLimit > 0) {
                    this.requestsInFlight.decrementAndGet();
                }

                playerConfig.decrement(activeRequestCounter);

                ExceptionMessage exceptionMessage = new ExceptionMessage();
                exceptionMessage.isResponseTo(requestMessage);
                exceptionMessage.setTypeId(ExceptionMessage.TYPE_RATE_LIMITED);
                exceptionMessage.setMessage("Rate limited by the server");
                this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), exceptionMessage);
                return;
            }

            this.dhSupport.getLod(worldUuid, position)
                .whenComplete((lodModel, exception) -> {
                    if (serverRateLimit > 0) {
                        this.requestsInFlight.decrementAndGet();
                    }

                    playerConfig.decrement(activeRequestCounter);
                })
                .thenAccept((lodModel) -> {
                    if (lodModel == null) {
                        ExceptionMessage exceptionMessage = new ExceptionMessage();
                        exceptionMessage.isResponseTo(requestMessage);
                        exceptionMessage.setTypeId(ExceptionMessage.TYPE_REQUEST_REJECTED);
                        exceptionMessage.setMessage("No LOD available");
                        this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), exceptionMessage);
                        return;
                    }

                    if(!this.dhSupport.isCurrentTurboLod(lodModel))
                        throw new java.util.concurrent.CancellationException("Turbo section invalidated before delivery");

                    FullDataSourceResponseMessage responseMessage = new FullDataSourceResponseMessage();
                    responseMessage.isResponseTo(requestMessage);

                    boolean sendData = requestMessage.getTimestamp() == null || (requestMessage.getTimestamp() / 1000) < lodModel.getTimestamp();

                    if (sendData) {
                        playerConfig.increment("buffer-id"); // Per-world sent-LOD metric only.
                        int myBufferId = this.pluginMessageHandler.nextBufferId();

                        responseMessage.setBufferId(myBufferId);
                        responseMessage.setBeacons(lodModel.getBeacons());

                        byte[] data = lodModel.getData();

                        int chunkCount = (int) Math.ceil((double) data.length / CHUNK_SIZE);

                        for (int chunkNo = 0; chunkNo < chunkCount; chunkNo++) {
                            FullDataChunkMessage chunkResponse = new FullDataChunkMessage();
                            chunkResponse.setBufferId(myBufferId);
                            chunkResponse.setIsFirst(chunkNo == 0);
                            chunkResponse.setData(
                                data,
                                CHUNK_SIZE * chunkNo,
                                Math.min(CHUNK_SIZE, data.length - CHUNK_SIZE * chunkNo)
                            );

                            this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), chunkResponse);
                        }

                        //this.dhSupport.info("LOD in " + chunkCount + " parts sent for " + requestMessage.getPosition().getX() + " " + requestMessage.getPosition().getZ());
                    }

                    this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), responseMessage);
                })
                .exceptionally((exception) -> {
                    Throwable cause=ProtectedChunkException.unwrap(exception);
                    int type=failureType(cause);
                    if(!expectedFailure(cause))cause.printStackTrace();

                    ExceptionMessage exceptionMessage = new ExceptionMessage();
                    exceptionMessage.isResponseTo(requestMessage);
                    exceptionMessage.setTypeId(type);
                    exceptionMessage.setMessage(cause instanceof ProtectedChunkException||cause instanceof TurboSectionService.SplitRequired||cause instanceof TurboSectionService.OutsideWorldBorder
                        ?cause.getMessage():type==ExceptionMessage.TYPE_RATE_LIMITED?"Turbo temporarily busy; retry later":"Internal error");
                    this.pluginMessageHandler.sendPluginMessage(requestMessage.getSender(), exceptionMessage);

                    return null;
                });
        });
    }
}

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

package no.jckf.dhsupport.core.database.models;

import java.util.UUID;

public class LodModel extends Model
{
    public static int VERSION = 3;

    public static LodModel create()
    {
        return new LodModel();
    }

    protected UUID worldId;

    protected int x;

    protected int z;

    protected byte[] data;

    protected byte[] beacons;

    protected int timestamp;

    protected int version;

    // Transient transport metadata; the legacy SQL table remains detail-6 only.
    protected int detailLevel = 6;
    // Transport ownership for invalidation/push checks. Durable provenance is stored separately
    // in turbo_lods; fully real leaf bytes can also be committed to the legacy lods table.
    private boolean turboTransient;
    public LodModel setTurboTransient(boolean value){this.turboTransient=value;return this;}
    public boolean isTurboTransient(){return this.turboTransient;}
    private boolean turboFullyReal;
    public LodModel setTurboFullyReal(boolean value){this.turboFullyReal=value;return this;}
    public boolean isTurboFullyReal(){return this.turboTransient&&this.turboFullyReal&&this.detailLevel==6;}

    public LodModel setDetailLevel(int detailLevel) { this.detailLevel=detailLevel; return this; }
    public int getDetailLevel() { return this.detailLevel; }

    public LodModel setWorldId(UUID worldId)
    {
        this.worldId = worldId;

        return this;
    }

    public UUID getWorldId()
    {
        return this.worldId;
    }

    public LodModel setX(int x)
    {
        this.x = x;

        return this;
    }

    public int getX()
    {
        return this.x;
    }

    public LodModel setZ(int z)
    {
        this.z = z;

        return this;
    }

    public int getZ()
    {
        return this.z;
    }

    public LodModel setData(byte[] data)
    {
        this.data = data;

        return this;
    }

    public byte[] getData()
    {
        return this.data;
    }

    public LodModel setBeacons(byte[] beacons)
    {
        this.beacons = beacons;

        return this;
    }

    public byte[] getBeacons()
    {
        return this.beacons;
    }

    public LodModel setTimestamp(int timestamp)
    {
        this.timestamp = timestamp;

        return this;
    }

    public int getTimestamp()
    {
        return this.timestamp;
    }

    public LodModel setVersion(int version)
    {
        this.version = version;

        return this;
    }

    public int getVersion()
    {
        return this.version;
    }

    public String toString()
    {
        return this.getWorldId() + "@" + this.getX() + "x" + this.getZ();
    }
}

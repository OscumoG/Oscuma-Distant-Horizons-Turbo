package oscuma.dhturbo;

/** Pure border arithmetic shared by configured and owner-thread Bukkit snapshots. */
public final class TurboWorldBorder {
    public static boolean allows(Integer centerX,Integer centerZ,Integer radius,int x,int z,int width,boolean whole){
        if(width<1)throw new IllegalArgumentException("Invalid section width");
        if(centerX==null||centerZ==null||radius==null)return true;
        if(radius<0)return false;
        long minX=(long)centerX-radius,maxX=(long)centerX+radius;
        long minZ=(long)centerZ-radius,maxZ=(long)centerZ+radius;
        long endX=(long)x+width-1,endZ=(long)z+width-1;
        return whole?x>=minX&&z>=minZ&&endX<=maxX&&endZ<=maxZ:
            x<=maxX&&endX>=minX&&z<=maxZ&&endZ>=minZ;
    }
    private TurboWorldBorder(){}
}

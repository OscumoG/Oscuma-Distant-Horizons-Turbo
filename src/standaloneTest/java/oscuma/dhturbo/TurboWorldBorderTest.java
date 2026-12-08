package oscuma.dhturbo;

public final class TurboWorldBorderTest {
    public static void main(String[] args){
        require(TurboWorldBorder.allows(null,0,1,-100,-100,64,false),"unspecified border");
        require(TurboWorldBorder.allows(-17,31,64,-81,-33,64,true),"negative center and inclusive minimum");
        require(TurboWorldBorder.allows(-17,31,64,-16,32,64,true),"inclusive maximum");
        require(!TurboWorldBorder.allows(-17,31,64,-15,32,64,true),"whole coarse section must fit");
        require(TurboWorldBorder.allows(0,0,64,64,64,64,false),"leaf may intersect on one corner");
        require(!TurboWorldBorder.allows(0,0,64,65,64,64,false),"outside leaf rejected");
        require(!TurboWorldBorder.allows(Integer.MAX_VALUE,Integer.MAX_VALUE,64,Integer.MAX_VALUE,Integer.MAX_VALUE,256,true),"overflow check");
        require(!TurboWorldBorder.allows(0,0,-1,0,0,64,false),"negative radius");
        System.out.println("PASS: configured/vanilla border arithmetic, negative coordinates, containment and overflow");
    }
    private static void require(boolean condition,String message){if(!condition)throw new AssertionError(message);}
}

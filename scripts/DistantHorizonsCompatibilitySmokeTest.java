import net.vulkanmod.compat.dh.DistantHorizonsVersionSupport;
import net.vulkanmod.compat.external.LodRenderContract;
import net.vulkanmod.compat.voxy.VoxyVersionSupport;

public final class DistantHorizonsCompatibilitySmokeTest {
    private static int checks;

    public static void main(String[] args) {
        check(DistantHorizonsVersionSupport.supported("2.4.2-b-1.21.1"), "2.4.2-b supported");
        check(DistantHorizonsVersionSupport.supported("3.3.2-1.21.1-fabric-neoforge"), "3.3.2 supported");
        check(!DistantHorizonsVersionSupport.hasStructuralMismatch("3.3.2-1.21.1-fabric-neoforge"), "3.3.2 matches 16-byte layout");
        check(!DistantHorizonsVersionSupport.hasStructuralMismatch("2.4.2-b-1.21.1"), "2.4.2-b no structural mismatch");
        check(!DistantHorizonsVersionSupport.supported("2.1"), "stale 2.1 rejected");
        check(DistantHorizonsVersionSupport.supported("3.3.3-1.21.1-fabric-neoforge"), "3.3.3 supported");
        check(!DistantHorizonsVersionSupport.hasStructuralMismatch("3.3.3-1.21.1-fabric-neoforge"), "3.3.3 matches 16-byte layout");
        check(!DistantHorizonsVersionSupport.supported(null), "missing version rejected");
        check(LodRenderContract.supportedMode(LodRenderContract.TRIANGLES), "shared draw contract preserved");
        check(LodRenderContract.supportedIndexType(LodRenderContract.UNSIGNED_INT), "shared index contract preserved");
        check(!VoxyVersionSupport.supported("3.3.3-1.21.1"), "DH versions stay out of Voxy whitelist");
        System.out.println("DistantHorizonsCompatibilitySmokeTest: " + checks + " checks passed");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        checks++;
    }
}

import net.vulkanmod.compat.external.LodRenderContract;
import net.vulkanmod.compat.voxy.VoxyVersionSupport;

public final class VoxyCompatibilitySmokeTest {
    private static int checks;

    public static void main(String[] args) {
        check(LodRenderContract.supportedMode(LodRenderContract.TRIANGLES), "GL_TRIANGLES accepted");
        check(!LodRenderContract.supportedMode(1), "GL_LINES rejected");
        check(LodRenderContract.supportedIndexType(LodRenderContract.UNSIGNED_SHORT), "USHORT accepted");
        check(LodRenderContract.supportedIndexType(LodRenderContract.UNSIGNED_INT), "UINT accepted");
        check(!LodRenderContract.supportedIndexType(0x1406), "GL_FLOAT rejected");
        check(LodRenderContract.indexSizeBytes(LodRenderContract.UNSIGNED_SHORT) == 2, "USHORT is 2 bytes");
        check(LodRenderContract.indexSizeBytes(LodRenderContract.UNSIGNED_INT) == 4, "UINT is 4 bytes");
        check(LodRenderContract.indexSizeBytes(0x1406) == 0, "unknown index size is zero");
        check(LodRenderContract.vertexCount(32) == 2, "32 bytes is two vertices");
        check(LodRenderContract.vertexCount(15) == 0, "short buffer rejects draw");
        check(LodRenderContract.REQUIRED_UNIFORMS.contains("uCombinedMatrix"), "matrix uniform required");
        check(LodRenderContract.REQUIRED_UNIFORMS.contains("uModelOffset"), "offset uniform required");
        check(VoxyVersionSupport.supported("0.2.9-alpha"), "0.2.9-alpha supported");
        check(VoxyVersionSupport.supported("0.2.16-beta"), "0.2.16-beta supported");
        check(VoxyVersionSupport.supported("0.2.19+mc1.21.1"), "0.2.19 supported");
        check(!VoxyVersionSupport.supported("0.3.0"), "future major rejected");
        check(!VoxyVersionSupport.supported(null), "missing version rejected");
        System.out.println("VoxyCompatibilitySmokeTest: " + checks + " checks passed");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        checks++;
    }
}

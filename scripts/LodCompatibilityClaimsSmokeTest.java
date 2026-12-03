import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

public final class LodCompatibilityClaimsSmokeTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        String versions = read("common/src/main/resources/assets/vulkanmod/compat/verified_mod_versions.properties");
        check(!Pattern.compile("(?m)^distanthorizons\\s*=").matcher(versions).find(),
                "DH is not verified by version alone");
        check(!Pattern.compile("(?m)^voxy\\s*=").matcher(versions).find(),
                "Voxy is not verified by version alone");

        String registry = read("common/src/main/java/net/vulkanmod/compat/CompatAdapterRegistry.java");
        check(!registry.contains("CompatMode.BRIDGED"), "registry does not promote LOD adapters to BRIDGED");

        String diagnostics = read("common/src/main/java/net/vulkanmod/compat/diagnostics/CompatDiagnosticsService.java");
        check(!diagnostics.contains("CompatMode.BRIDGED") && !diagnostics.contains("dhBridge"),
                "diagnostics does not drop INCOMPATIBLE on opt-in");

        for (String adapter : new String[] {
                "voxy/VoxyCompatibilityAdapter.java", "dh/DistantHorizonsCompatibilityAdapter.java"}) {
            String source = read("common/src/main/java/net/vulkanmod/compat/" + adapter);
            check(!source.contains("CompatMode.BRIDGED"), adapter + " never claims BRIDGED");
            check(source.contains("CompatMode.OBSERVE"), adapter + " arms only as OBSERVE");
        }

        String report = read("common/src/main/java/net/vulkanmod/compat/CompatReport.java");
        check(report.contains("LOD bridge armed (unverified)"), "report labels LOD state as unverified");
        System.out.println("LodCompatibilityClaimsSmokeTest: " + checks + " checks passed");
    }

    private static String read(String path) throws Exception {
        return Files.readString(Path.of(path));
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        checks++;
    }
}

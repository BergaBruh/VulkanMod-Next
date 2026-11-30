package net.vulkanmod.compat;

import net.vulkanmod.platform.PlatformServices;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

public class CompatDetector {
    private static final ConcurrentHashMap<String, Boolean> loadedCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> versionCache = new ConcurrentHashMap<>();

    public static boolean isModLoaded(String modId) {
        if (modId == null) return false;
        String key = modId.toLowerCase(Locale.ROOT);
        return loadedCache.computeIfAbsent(key, CompatDetector::checkModLoaded);
    }

    private static boolean checkModLoaded(String modId) {
        try {
            return PlatformServices.PLATFORM.isModLoaded(modId);
        } catch (Throwable t) {
            return false;
        }
    }

    public static String getModVersion(String modId) {
        if (modId == null) return "UNKNOWN";
        String key = modId.toLowerCase(Locale.ROOT);
        return versionCache.computeIfAbsent(key, CompatDetector::resolveModVersion);
    }

    private static String resolveModVersion(String modId) {
        try {
            String version = PlatformServices.PLATFORM.getModVersion(modId);
            return (version == null || version.isBlank()) ? "UNKNOWN" : version;
        } catch (Throwable t) {
            return "UNKNOWN";
        }
    }
}

package net.vulkanmod;

import net.vulkanmod.config.Config;
import net.vulkanmod.config.Platform;
import net.vulkanmod.config.UpdateChecker;
import net.vulkanmod.config.video.VideoModeManager;
import net.vulkanmod.compat.CompatBootstrap;
import net.vulkanmod.compat.CompatReport;
import net.vulkanmod.compat.RuntimeOptions;
import net.vulkanmod.compat.sable.flywheel.VulkanFlywheelBootstrap;
import net.vulkanmod.platform.PlatformServices;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Path;

public class Initializer {
	public static final Logger LOGGER = LogManager.getLogger("VulkanMod");

	private static String VERSION = "0.4.0-alpha+1.21.1";
	public static Config CONFIG;

	static {
		try {
			Path configPath = resolveConfigPath();
			Platform.init(Config.readWaylandPreference(configPath));
			VideoModeManager.init();
			CONFIG = loadConfig(configPath);
		} catch (Exception e) {
			CONFIG = new Config();
		}
	}

	private static Path resolveConfigPath() {
		try {
			Path dir = PlatformServices.PLATFORM.getConfigDir();
			if (dir != null) {
				return dir.resolve("vulkanmod_settings.json");
			}
		} catch (Throwable ignored) {
		}
		return Path.of("config", "vulkanmod_settings.json");
	}

	public static void init(String version) {
		if (version != null && !version.isBlank()) {
			VERSION = version;
		}
		VulkanFlywheelBootstrap.registerIfPresent();
	}

	public static void onClientSetup() {
		LOGGER.info("== VulkanMod ==");
		UpdateChecker.checkForUpdates();
	}

	public static void onClientSetupWork() {
		CompatBootstrap.init();
		if (RuntimeOptions.diagnosticsEnabled()) {
			CompatReport.logReport();
		}
		CompatReport.logRuntimeHints();
	}

	private static Config loadConfig(Path path) {
		Config config = Config.load(path);

		if(config == null) {
			config = new Config();
			config.write();
		}

		return config;
	}

	public static String getVersion() {
		return VERSION;
	}
}

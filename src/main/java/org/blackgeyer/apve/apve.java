package org.blackgeyer.apve;

import com.github.retrooper.packetevents.PacketEvents;
import io.github.retrooper.packetevents.factory.spigot.SpigotPacketEventsBuilder;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.logging.FileHandler;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import org.blackgeyer.apve.etc.LocalizationManager;
import org.blackgeyer.apve.config.FoolProof;
import org.blackgeyer.apve.nci.NetworkChatInterceptor;
import org.blackgeyer.apve.command.*;
import org.blackgeyer.apve.nci.PunishmentManager;
import org.blackgeyer.apve.etc.NotificationManager;
import org.blackgeyer.apve.engine.ScheduleManager;
import org.blackgeyer.apve.engine.TextNormalizer;

// hi

public class apve extends JavaPlugin implements Listener {

    private NotificationManager notificationManager;
    private Logger suspiciousLogger;
    private Logger maliciousLogger;
    private PunishmentManager punishmentManager;

    public enum ReloadStatus {
    SUCCESSFUL,
    WITH_ERRORS,
    FAIL
    }


    @Override
    public void onLoad() {
        PacketEvents.setAPI(SpigotPacketEventsBuilder.build(this));
        PacketEvents.getAPI().getSettings()
                .reEncodeByDefault(true)
                .checkForUpdates(false);
        PacketEvents.getAPI().load();
    }

    @Override
    public void onEnable() {
        getLogger().info("Reloading configuration...");
        saveDefaultConfig();
        saveDefaultAdWords();
        saveDefaultNormalizationTable();

        LocalizationManager localizationManager = new LocalizationManager(this);
        localizationManager.applyLocalization();

        YamlConfiguration yamlConfig = (YamlConfiguration) getConfig();

        FoolProof foolProof = new FoolProof(yamlConfig, getDataFolder());
        FoolProof.ValidationResult result = foolProof.validateAll();

        List<String> totalWarnings = result.warnings();

        boolean auditmode = getConfig().getBoolean("audit-mode");

        if (!totalWarnings.isEmpty()) {
            getLogger().warning("Configuration Warnings Found:");
            for (String warn : totalWarnings) {
                getLogger().warning(" [!] " + warn);
            }
        }

        if (result.hasErrors()) {
            int maxSeverity = result.maxSeverity();

            if (maxSeverity < 4) {
                YamlConfiguration defConfig = getDefaultConfig();
                getLogger().warning(String.format("CONFIGURATION ERRORS DETECTED (Severity %d/4):", maxSeverity));

                for (FoolProof.ConfigError err : result.errors()) {
                    if (err.severity() == 3 && err.path() != null && defConfig != null && defConfig.contains(err.path())) {
                        getConfig().set(err.path(), defConfig.get(err.path()));
                        getLogger().warning(String.format(" [Level %d] %s (Auto-fixed to default)", err.severity(), err.message()));
                    } else {
                        getLogger().warning(String.format(" [Level %d] %s", err.severity(), err.message()));
                    }
                }
                getLogger().warning("Plugin will continue working, but proper plugin operation is not guaranteed. The plugin may use default values for safety. Use at your own risk!");
            } else {
                getLogger().severe(String.format("CRITICAL CONFIGURATION ERRORS DETECTED (Severity %d/4)!", maxSeverity));
                for (FoolProof.ConfigError err : result.errors()) {
                    if (err.severity() >= 4) {
                        getLogger().severe(String.format(" [CRITICAL - Level %d] %s", err.severity(), err.message()));
                    } else {
                        getLogger().warning(String.format(" [MINOR - Level %d] %s", err.severity(), err.message()));
                    }
                }
                getLogger().severe("Plugin disabled due to critical configuration errors.");
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
        }
        TextNormalizer.setTable(result.normalizationTable());

        ScheduleManager.init(this);
        setupSuspiciousLogger();
        setupMaliciousLogger();

        this.notificationManager = new NotificationManager(this);
        this.punishmentManager = new PunishmentManager(this);
        getServer().getPluginManager().registerEvents(this, this);

        NetworkChatInterceptor.register(this, notificationManager, punishmentManager, suspiciousLogger, maliciousLogger, result);

        PacketEvents.getAPI().init();

        CommandManager commandManager = new CommandManager(this);
        getCommand("apve").setExecutor(commandManager);
        getCommand("apve").setTabCompleter(commandManager);

        getLogger().info("Autonomous Potential Violation Eradicator [A.P.V.E] plugin has been successfully activated!");
        if (auditmode) {
            getLogger().warning("A.P.V.E Started with enabled audit-mode, actions to the violators will not apply.");
        }
    }

    public NotificationManager getNotificationManager() {
        return notificationManager;
    }

    @Override
    public void onDisable() {
        if (PacketEvents.getAPI() != null && PacketEvents.getAPI().isInitialized()) {
            PacketEvents.getAPI().terminate();
        }
        getLogger().info("Autonomous Potential Violation Eradicator plugin deactivated.");
    }


    public synchronized ReloadStatus performReload() {
        reloadConfig();
        saveDefaultNormalizationTable();

        LocalizationManager localizationManager = new LocalizationManager(this);
        localizationManager.applyLocalization();

        YamlConfiguration yamlConfig = (YamlConfiguration) getConfig();

        FoolProof foolProof = new FoolProof(yamlConfig, getDataFolder());
        FoolProof.ValidationResult result = foolProof.validateAll();

        List<String> totalWarnings = result.warnings();

        if (!totalWarnings.isEmpty()) {
            getLogger().warning("Configuration Warnings Found:");
            for (String warn : totalWarnings) {
                getLogger().warning(" [!] " + warn);
            }
        }

        if (result.hasErrors()) {
            int maxSeverity = result.maxSeverity();

            if (maxSeverity >= 4) {
                getLogger().severe(String.format("CRITICAL CONFIGURATION ERRORS ON RELOAD (Severity %d/4)!", maxSeverity));
                for (FoolProof.ConfigError err : result.errors()) {
                    if (err.severity() >= 4) {
                        getLogger().severe(String.format(" [CRITICAL - Level %d] %s", err.severity(), err.message()));
                    }
                }
                ScheduleManager.get().runGlobalLater(() -> {
                getServer().getPluginManager().disablePlugin(this);
            }, 1L);
                return ReloadStatus.FAIL;
            } else {
                YamlConfiguration defConfig = getDefaultConfig();
                getLogger().warning(String.format("Configuration errors found on reload (Severity %d/4). The plugin may use default values for safety. Use at your own risk!", maxSeverity));

                for (FoolProof.ConfigError err : result.errors()) {
                    if (err.severity() == 3 && err.path() != null && defConfig != null && defConfig.contains(err.path())) {
                        getConfig().set(err.path(), defConfig.get(err.path()));
                        getLogger().warning(String.format(" [Level %d] %s (May auto-fixed to default)", err.severity(), err.message()));
                    } else {
                        getLogger().warning(String.format(" [Level %d] %s", err.severity(), err.message()));
                    }
                }
                return ReloadStatus.WITH_ERRORS;
            }
        }

        TextNormalizer.setTable(result.normalizationTable());

        NetworkChatInterceptor.loadConfig(getConfig(), result);

        if (notificationManager != null) {
            notificationManager.loadMessages();
        }

        if (punishmentManager != null) {
            punishmentManager.reload();
        }
        return ReloadStatus.SUCCESSFUL;
    }


    private YamlConfiguration getDefaultConfig() {
        try (InputStream defaultStream = getResource("config.yml")) {
            if (defaultStream != null) {
                return YamlConfiguration.loadConfiguration(new InputStreamReader(defaultStream, StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            getLogger().warning("Could not load internal config.yml for fallback.");
        }
        return null;
    }

    private void setupSuspiciousLogger() {
        suspiciousLogger = Logger.getLogger("SuspiciousChat");
        try {
            File logDir = new File(getDataFolder(), "logs");
            if (!logDir.exists()) logDir.mkdirs();
            FileHandler fh = new FileHandler(getDataFolder() + "/logs/suspicious.log", true);
            fh.setFormatter(new SimpleFormatter());
            suspiciousLogger.addHandler(fh);
            suspiciousLogger.setUseParentHandlers(false);
        } catch (IOException e) {
            getLogger().severe("Failed to create suspicious.log file: " + e.getMessage());
        }
    }

    public Logger getSuspiciousLogger() {
        return suspiciousLogger;
    }

    private void setupMaliciousLogger() {
        maliciousLogger = Logger.getLogger("MaliciousChat");
        try {
            File logDir = new File(getDataFolder(), "logs");
            if (!logDir.exists()) logDir.mkdirs();
            FileHandler fh = new FileHandler(getDataFolder() + "/logs/malicious.log", true);
            fh.setFormatter(new SimpleFormatter());
            maliciousLogger.addHandler(fh);
            maliciousLogger.setUseParentHandlers(false);
        } catch (IOException e) {
            getLogger().severe("Failed to create malicious.log file: " + e.getMessage());
        }
    }

    public Logger getMaliciousLogger() {
        return maliciousLogger;
    }
    
    private void saveDefaultNormalizationTable() {
        File file = new File(getDataFolder(), "normalizationTable.json");
        if (!file.exists()) {
            saveResource("normalizationTable.json", false);
        }
    }

    private void saveDefaultAdWords() {
    File file = new File(getDataFolder(), "ad-words.yml");
    if (!file.exists()) {
        saveResource("ad-words.yml", false);
    }
}
}
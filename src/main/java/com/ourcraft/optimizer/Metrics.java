package com.ourcraft.optimizer;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

import javax.net.ssl.HttpsURLConnection;

/**
 * bStats Metrics Lite implementation for OurcraftOptimizer
 *
 * Based on the official bStats-Metrics implementation.
 * https://github.com/Bastian/bStats-Metrics
 *
 * Custom chart types:
 *   - SimplePie: single string value
 *   - AdvancedPie: map of string -> integer
 *   - DrilldownPie: nested map
 *   - SimpleBarChart: integer value
 *   - AdvancedBarChart: map of string -> int[]
 *   - SingleLineChart: single integer value
 *   - MultiLineChart: map of string -> integer
 */
public class Metrics {

    private final Plugin plugin;
    private final MetricsBase metricsBase;

    /**
     * Creates a new Metrics instance.
     *
     * @param plugin   Your plugin instance.
     * @param pluginId The plugin id as assigned by bStats.
     */
    public Metrics(Plugin plugin, int pluginId) {
        this.plugin = plugin;
        // Get the config file
        File bStatsFolder = new File(plugin.getDataFolder().getParentFile(), "bStats");
        File configFile = new File(bStatsFolder, "config.yml");
        YamlConfiguration config = YamlConfiguration.loadConfiguration(configFile);
        if (!config.isSet("serverUuid")) {
            config.set("enabled", true);
            config.set("serverUuid", UUID.randomUUID().toString());
            config.set("logFailedRequests", false);
            config.set("logSentData", false);
            config.set("logResponseStatusText", false);
            // Save the config
            try {
                config.save(configFile);
            } catch (IOException ignored) {
            }
        }
        // Load the data
        boolean enabled = config.getBoolean("enabled", true);
        String serverUUID = config.getString("serverUuid");
        boolean logErrors = config.getBoolean("logFailedRequests", false);
        boolean logSentData = config.getBoolean("logSentData", false);
        boolean logResponseStatusText = config.getBoolean("logResponseStatusText", false);
        metricsBase = new MetricsBase(
            "bukkit",
            serverUUID,
            pluginId,
            enabled,
            this::getPluginVersion,
            logErrors,
            logSentData,
            logResponseStatusText,
            () -> {
                // Check if server online
                try {
                    Class<?> serverClass = Class.forName("org.bukkit.Bukkit");
                    Object server = serverClass.getMethod("getServer").invoke(null);
                    Object onlineMode = serverClass.getMethod("getOnlineMode").invoke(server);
                    return (boolean) onlineMode;
                } catch (Exception e) {
                    // Fallback: use Bukkit directly
                    return Bukkit.getOnlineMode();
                }
            },
            plugin.getDataFolder(),
            plugin.getLogger()::severe,
            plugin.getLogger()::info,
            plugin.getLogger()::info,
            Bukkit::getOnlinePlayers,
            () -> Bukkit.getOnlineMode() ? 0 : 1,
            () -> {
                // Server version
                String name = Bukkit.getVersion();
                int startIndex = name.indexOf("(MC: ");
                int endIndex = name.indexOf(")", startIndex);
                if (startIndex != -1 && endIndex != -1) {
                    return name.substring(startIndex + 5, endIndex);
                }
                return "unknown";
            },
            // Folia detection
            () -> {
                try {
                    Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
                    return true;
                } catch (ClassNotFoundException e) {
                    return false;
                }
            }
        );
    }

    private String getPluginVersion() {
        return plugin.getDescription().getVersion();
    }

    /**
     * Adds a custom chart.
     *
     * @param chart The chart to add.
     */
    public void addCustomChart(CustomChart chart) {
        metricsBase.addCustomChart(chart);
    }

    public void shutdown() {
        metricsBase.shutdown();
    }

    // ============================================================
    // Chart classes
    // ============================================================

    public static abstract class CustomChart {
        private final String chartId;

        protected CustomChart(String chartId) {
            if (chartId == null || chartId.isEmpty()) {
                throw new IllegalArgumentException("chartId must not be null or empty");
            }
            this.chartId = chartId;
        }

        public String getChartId() {
            return chartId;
        }

        protected abstract JsonObject getChartData() throws Exception;
    }

    public static class SimplePie extends CustomChart {
        private final Supplier<String> valueGetter;

        public SimplePie(String chartId, Supplier<String> valueGetter) {
            super(chartId);
            this.valueGetter = valueGetter;
        }

        @Override
        protected JsonObject getChartData() {
            String value = valueGetter.get();
            if (value == null || value.isEmpty()) {
                return null;
            }
            JsonObject data = new JsonObject();
            data.addProperty("value", value);
            return data;
        }
    }

    public static class AdvancedPie extends CustomChart {
        private final Supplier<Map<String, Integer>> valueGetter;

        public AdvancedPie(String chartId, Supplier<Map<String, Integer>> valueGetter) {
            super(chartId);
            this.valueGetter = valueGetter;
        }

        @Override
        protected JsonObject getChartData() {
            Map<String, Integer> map = valueGetter.get();
            if (map == null || map.isEmpty()) {
                return null;
            }
            JsonObject data = new JsonObject();
            JsonObject values = new JsonObject();
            for (Map.Entry<String, Integer> entry : map.entrySet()) {
                values.addProperty(entry.getKey(), entry.getValue());
            }
            data.add("values", values);
            return data;
        }
    }

    public static class SingleLineChart extends CustomChart {
        private final Supplier<Integer> valueGetter;

        public SingleLineChart(String chartId, Supplier<Integer> valueGetter) {
            super(chartId);
            this.valueGetter = valueGetter;
        }

        @Override
        protected JsonObject getChartData() {
            int value = valueGetter.get();
            if (value == 0) {
                return null;
            }
            JsonObject data = new JsonObject();
            data.addProperty("value", value);
            return data;
        }
    }

    // ============================================================
    // MetricsBase
    // ============================================================

    private static class MetricsBase {

        private static final String METRICS_VERSION = "3.0.2";
        private static final String REPORT_URL = "https://bStats.org/api/v2/data/%s";

        private final String platform;
        private final String serverUUID;
        private final int pluginId;
        private final boolean enabled;
        private final Supplier<String> pluginVersionSupplier;
        private final boolean logErrors;
        private final boolean logSentData;
        private final boolean logResponseStatusText;
        private final Supplier<Boolean> onlineModeSupplier;
        private final File dataFolder;
        private final Consumer<String> errorLogger;
        private final Consumer<String> infoLogger;
        private final Consumer<String> sentDataLogger;
        private final Supplier<Collection<? extends Player>> playerCollector;
        private final Supplier<Integer> offlinePlayerCountSupplier;
        private final Supplier<String> minecraftVersionSupplier;
        private final Supplier<Boolean> foliaSupplier;

        private final ScheduledExecutorService scheduler =
            new ScheduledThreadPoolExecutor(1, r -> {
                Thread thread = new Thread(r, "bStats-Metrics");
                thread.setDaemon(true);
                return thread;
            });

        private final Set<CustomChart> customCharts = new HashSet<>();

        private MetricsBase(
            String platform,
            String serverUUID,
            int pluginId,
            boolean enabled,
            Supplier<String> pluginVersionSupplier,
            boolean logErrors,
            boolean logSentData,
            boolean logResponseStatusText,
            Supplier<Boolean> onlineModeSupplier,
            File dataFolder,
            Consumer<String> errorLogger,
            Consumer<String> infoLogger,
            Consumer<String> sentDataLogger,
            Supplier<Collection<? extends Player>> playerCollector,
            Supplier<Integer> offlinePlayerCountSupplier,
            Supplier<String> minecraftVersionSupplier,
            Supplier<Boolean> foliaSupplier
        ) {
            this.platform = platform;
            this.serverUUID = serverUUID;
            this.pluginId = pluginId;
            this.enabled = enabled;
            this.pluginVersionSupplier = pluginVersionSupplier;
            this.logErrors = logErrors;
            this.logSentData = logSentData;
            this.logResponseStatusText = logResponseStatusText;
            this.onlineModeSupplier = onlineModeSupplier;
            this.dataFolder = dataFolder;
            this.errorLogger = errorLogger;
            this.infoLogger = infoLogger;
            this.sentDataLogger = sentDataLogger;
            this.playerCollector = playerCollector;
            this.offlinePlayerCountSupplier = offlinePlayerCountSupplier;
            this.minecraftVersionSupplier = minecraftVersionSupplier;
            this.foliaSupplier = foliaSupplier;

            if (enabled) {
                startSubmitting();
            }
        }

        public void addCustomChart(CustomChart chart) {
            customCharts.add(chart);
        }

        public void shutdown() {
            scheduler.shutdown();
        }

        private void startSubmitting() {
            // Submit data every 30 minutes
            scheduler.scheduleAtFixedRate(this::submitData, 1, 30, TimeUnit.MINUTES);
        }

        private void submitData() {
            try {
                JsonObject data = getServerData();
                data.add("plugins", getPluginData());
                sendData(data);
            } catch (Exception e) {
                if (logErrors) {
                    errorLogger.accept("Failed to submit bStats data: " + e.getMessage());
                }
            }
        }

        private JsonObject getServerData() {
            JsonObject data = new JsonObject();
            data.addProperty("serverUUID", serverUUID);
            data.addProperty("minecraftVersion", minecraftVersionSupplier.get());
            data.addProperty("onlineMode", onlineModeSupplier.get());
            data.addProperty("playerCount", playerCollector.get().size());
            data.addProperty("offlinePlayerCount", offlinePlayerCountSupplier.get());
            data.addProperty("folia", foliaSupplier.get());
            return data;
        }

        private JsonObject getPluginData() {
            JsonObject data = new JsonObject();
            data.addProperty("pluginName", "OurcraftOptimizer");
            data.addProperty("id", pluginId);
            data.addProperty("pluginVersion", pluginVersionSupplier.get());
            data.addProperty("metricsVersion", METRICS_VERSION);

            JsonObject customChartsData = new JsonObject();
            for (CustomChart chart : customCharts) {
                try {
                    JsonObject chartData = chart.getChartData();
                    if (chartData != null) {
                        customChartsData.add(chart.getChartId(), chartData);
                    }
                } catch (Throwable t) {
                    if (logErrors) {
                        errorLogger.accept("Failed to get data for chart " + chart.getChartId());
                    }
                }
            }
            data.add("customCharts", customChartsData);
            return data;
        }

        private void sendData(JsonObject data) throws IOException {
            if (logSentData) {
                sentDataLogger.accept("Sent bStats data: " + data);
            }
            String url = String.format(REPORT_URL, platform);
            HttpsURLConnection connection = (HttpsURLConnection) new URL(url).openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Content-Encoding", "gzip");
            connection.setDoOutput(true);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);

            try (DataOutputStream out = new DataOutputStream(connection.getOutputStream())) {
                try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
                    gzip.write(data.toString().getBytes(StandardCharsets.UTF_8));
                }
            }

            int responseCode = connection.getResponseCode();
            if (logResponseStatusText) {
                String responseMessage = connection.getResponseMessage();
                infoLogger.accept("bStats response: " + responseCode + " " + responseMessage);
            }
            connection.disconnect();
        }
    }

    // ============================================================
    // Minimal JSON implementation
    // ============================================================

    private static class JsonObject {
        private final java.util.LinkedHashMap<String, Object> members = new java.util.LinkedHashMap<>();

        void addProperty(String name, String value) {
            members.put(name, value);
        }

        void addProperty(String name, Number value) {
            members.put(name, value);
        }

        void addProperty(String name, Boolean value) {
            members.put(name, value);
        }

        void add(String name, JsonObject value) {
            members.put(name, value);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> entry : members.entrySet()) {
                if (!first) sb.append(",");
                first = false;
                sb.append("\"").append(escape(entry.getKey())).append("\":");
                sb.append(toJson(entry.getValue()));
            }
            sb.append("}");
            return sb.toString();
        }

        private static String toJson(Object value) {
            if (value == null) return "null";
            if (value instanceof String) return "\"" + escape((String) value) + "\"";
            if (value instanceof Number) return value.toString();
            if (value instanceof Boolean) return value.toString();
            if (value instanceof JsonObject) return value.toString();
            return "\"" + escape(value.toString()) + "\"";
        }

        private static String escape(String s) {
            StringBuilder sb = new StringBuilder();
            for (char c : s.toCharArray()) {
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
            return sb.toString();
        }
    }
}

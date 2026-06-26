package com.ourcraft.optimizer;

import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.Plugin;

import java.io.*;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.*;
import java.util.concurrent.*;
import java.util.jar.JarFile;
import java.util.jar.JarEntry;

/**
 * OurcraftOptimizer 主类
 *
 * 核心优化策略：
 *   1. OS 文件缓存预热：在 onLoad 阶段后台读取 libraries/ 和 plugins/ 下所有 jar，
 *      将文件内容加载到 OS 文件缓存，消除后续插件加载时的磁盘 I/O 等待。
 *      这是最有效、最安全的优化——对所有插件透明，不影响任何功能。
 *   2. JVM 类加载预热：预先加载常用库类（byte-buddy、JDBC 驱动、netty 等），
 *      触发 JVM 类加载基础设施和 JIT 编译预热。
 *   3. 插件类预读：遍历 Vegas / TradeMe 的 jar 条目，触发文件读取和字节码解析准备。
 *   4. 加载时间监控：通过 PluginEnableEvent 记录每个插件的近似加载时间。
 *   5. bStats 匿名统计：集成 bStats 收集匿名使用数据。
 *   6. Folia 兼容：通过 SchedulerUtil 抽象层支持 Folia 和 Paper。
 *
 * 命令：/oco profile|stats|warmup|reload|top|help
 *
 * 设计原则：完全透明，不影响插件原有功能，仅做"提前准备"。
 */
public class OurcraftOptimizer extends JavaPlugin implements Listener {

    private static OurcraftOptimizer instance;

    /** 每个插件 enable 完成的时间戳 */
    private final Map<String, Long> enableTime = new ConcurrentHashMap<>();
    /** 每个插件 enable 的近似加载时间（毫秒） */
    private final Map<String, Long> loadTimes = new ConcurrentHashMap<>();
    /** 预热日志 */
    private final List<String> warmupLog = new CopyOnWriteArrayList<>();

    private volatile boolean warmupDone = false;
    private long warmupDuration = 0;
    private int jarsWarmed = 0;
    private long bytesWarmed = 0;
    private int classesPreloaded = 0;

    private Metrics metrics;
    private long serverStartTime = 0;

    @Override
    public void onLoad() {
        instance = this;
        saveDefaultConfig();
        serverStartTime = System.currentTimeMillis();

        if (!getConfig().getBoolean("warmup-on-load", true)) {
            getLogger().info("预热已通过配置禁用");
            return;
        }

        // 后台预热线程：尽早启动，在其它插件 onLoad/onEnable 之前跑
        Thread warmupThread = new Thread(this::doWarmup, "OurcraftOptimizer-Warmup");
        warmupThread.setDaemon(true);
        warmupThread.setPriority(Thread.MIN_PRIORITY);
        warmupThread.start();
    }

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);

        PluginCommand cmd = getCommand("oco");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter((sender, command, alias, args) -> {
                if (args.length == 1) {
                    List<String> opts = Arrays.asList("profile", "stats", "warmup", "reload", "top", "help");
                    List<String> result = new ArrayList<>();
                    for (String s : opts) {
                        if (s.startsWith(args[0].toLowerCase())) result.add(s);
                    }
                    return result;
                }
                return Collections.emptyList();
            });
        }

        // 初始化 bStats
        if (getConfig().getBoolean("bstats", true)) {
            metrics = new Metrics(this, 32219);
            // 自定义图表：服务器平台
            metrics.addCustomChart(new Metrics.SimplePie("server_platform", () -> {
                if (SchedulerUtil.isFolia()) return "Folia";
                String name = getServer().getName();
                if (name.contains("Leaf")) return "Leaf";
                if (name.contains("Purpur")) return "Purpur";
                if (name.contains("Paper")) return "Paper";
                return "Other";
            }));
            // 自定义图表：Java版本
            metrics.addCustomChart(new Metrics.SimplePie("java_version", () -> {
                String version = System.getProperty("java.version", "unknown");
                if (version.startsWith("1.")) {
                    return "Java " + version.substring(2, 3);
                }
                int dash = version.indexOf('.');
                if (dash > 0) version = version.substring(0, dash);
                int space = version.indexOf(' ');
                if (space > 0) version = version.substring(0, space);
                return "Java " + version;
            }));
            // 自定义图表：预热状态
            metrics.addCustomChart(new Metrics.SingleLineChart("plugins_warmed", () -> jarsWarmed));
        }

        String platform = SchedulerUtil.isFolia() ? "Folia" : getServer().getName();
        getLogger().info("OurcraftOptimizer 已启用 | 平台: " + platform + " | 监控插件加载时间");
        getLogger().info("使用 /oco profile 查看加载时间排行，/oco top 查看最慢插件");
    }

    @Override
    public void onDisable() {
        if (metrics != null) {
            metrics.shutdown();
        }
        SchedulerUtil.cancelAll(this);
        getLogger().info("OurcraftOptimizer 已卸载");
    }

    /**
     * 后台预热核心逻辑。
     * 即使预热失败也不会影响服务器启动，只是回到原本的加载速度。
     */
    private void doWarmup() {
        long start = System.currentTimeMillis();
        warmupLog.add("开始预热...");

        // 1. OS 文件缓存预热——最关键的优化
        warmupFileCache();

        // 2. 把 libraries 目录加入 ClassLoader（尽力而为）
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        ClassLoader pluginLoader = getClass().getClassLoader();
        if (getConfig().getBoolean("add-libraries-to-classpath", true)) {
            addLibrariesToClasspath(contextLoader);
        }

        // 3. 预热常用库类
        warmupCommonLibraries(contextLoader, pluginLoader);

        // 4. 预加载 Vegas / TradeMe 的类
        if (getConfig().getBoolean("preload-vegas", true)) {
            preloadPluginClasses("Vegas", "org.shimado.vegas");
        }
        if (getConfig().getBoolean("preload-trademe", true)) {
            preloadPluginClasses("TradeMe", "me.Zrips.TradeMe");
        }

        warmupDuration = System.currentTimeMillis() - start;
        warmupDone = true;
        warmupLog.add("预热完成，耗时 " + warmupDuration + "ms");
        warmupLog.add("  预热文件: " + jarsWarmed + " 个 jar / " + (bytesWarmed / 1024 / 1024) + " MB");
        warmupLog.add("  预加载类: " + classesPreloaded + " 个");

        // 把预热日志输出到主线程（Folia 兼容）
        SchedulerUtil.runSync(this, () -> {
            for (String line : warmupLog) {
                getLogger().info(line);
            }
        });
    }

    /**
     * OS 文件缓存预热：读取 libraries/ 和 plugins/ 下所有 jar 文件，
     * 将内容刷入 OS 文件缓存。后续 SpigotLibraryLoader 和 PluginClassLoader
     * 读取这些 jar 时，直接从内存缓存获取，无需磁盘 I/O。
     */
    private void warmupFileCache() {
        warmupLog.add("  开始文件缓存预热...");
        int before = jarsWarmed;
        long bytesBefore = bytesWarmed;

        File libDir = new File("libraries");
        if (libDir.isDirectory()) {
            warmupJarsInDir(libDir);
        }

        File pluginsDir = new File("plugins");
        if (pluginsDir.isDirectory()) {
            File[] jars = pluginsDir.listFiles((dir, name) -> name.endsWith(".jar"));
            if (jars != null) {
                for (File jar : jars) {
                    readFileToCache(jar);
                }
            }
        }

        File versionsDir = new File("versions");
        if (versionsDir.isDirectory()) {
            warmupJarsInDir(versionsDir);
        }

        int warmed = jarsWarmed - before;
        long bytes = bytesWarmed - bytesBefore;
        warmupLog.add("  文件缓存预热完成: " + warmed + " 个 jar / " + (bytes / 1024 / 1024) + " MB");
    }

    private void warmupJarsInDir(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                warmupJarsInDir(f);
            } else if (f.getName().endsWith(".jar")) {
                readFileToCache(f);
            }
        }
    }

    /**
     * 读取文件内容到 OS 文件缓存。
     * 使用顺序读取方式，触发 OS 预读和缓存。
     */
    private void readFileToCache(File file) {
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[65536];
            while (fis.read(buf) > 0) {
                // 仅读取，丢弃数据，让 OS 缓存文件内容
            }
            jarsWarmed++;
            bytesWarmed += file.length();
        } catch (Throwable ignore) {
        }
    }

    /**
     * 预热常用库类。即使这些类在不同的 IsolatedClassLoader 中，
     * 预热也能触发 JVM 类加载基础设施的 JIT 编译，加速后续类加载。
     */
    private void warmupCommonLibraries(ClassLoader... loaders) {
        warmupLog.add("  开始库类预热...");

        Map<String, String[]> libs = new LinkedHashMap<>();
        if (getConfig().getBoolean("warmup-libraries.byte-buddy", true)) {
            libs.put("byte-buddy", new String[]{
                "net.bytebuddy.ByteBuddy",
                "net.bytebuddy.dynamic.DynamicType",
                "net.bytebuddy.dynamic.DynamicType$Builder",
                "net.bytebuddy.implementation.MethodDelegation",
                "net.bytebuddy.implementation.Implementation",
                "net.bytebuddy.matcher.ElementMatchers",
                "net.bytebuddy.pool.TypePool"
            });
        }
        if (getConfig().getBoolean("warmup-libraries.sqlite", true)) {
            libs.put("sqlite", new String[]{"org.sqlite.JDBC", "org.sqlite.SQLiteJDBCLoader"});
        }
        if (getConfig().getBoolean("warmup-libraries.mysql", true)) {
            libs.put("mysql", new String[]{"com.mysql.cj.jdbc.Driver", "com.mysql.jdbc.Driver"});
        }
        if (getConfig().getBoolean("warmup-libraries.mariadb", true)) {
            libs.put("mariadb", new String[]{"org.mariadb.jdbc.Driver"});
        }
        if (getConfig().getBoolean("warmup-libraries.postgres", false)) {
            libs.put("postgres", new String[]{"org.postgresql.Driver"});
        }
        if (getConfig().getBoolean("warmup-libraries.hikaricp", true)) {
            libs.put("hikaricp", new String[]{"com.zaxxer.hikari.HikariConfig", "com.zaxxer.hikari.HikariDataSource"});
        }
        if (getConfig().getBoolean("warmup-libraries.snakeyaml", true)) {
            libs.put("snakeyaml", new String[]{"org.yaml.snakeyaml.Yaml", "org.yaml.snakeyaml.DumperOptions"});
        }
        if (getConfig().getBoolean("warmup-libraries.gson", true)) {
            libs.put("gson", new String[]{"com.google.gson.Gson", "com.google.gson.JsonParser"});
        }
        if (getConfig().getBoolean("warmup-libraries.netty", true)) {
            libs.put("netty", new String[]{
                "io.netty.channel.Channel",
                "io.netty.buffer.ByteBuf",
                "io.netty.channel.nio.NioEventLoopGroup"
            });
        }
        if (getConfig().getBoolean("warmup-libraries.kyori-adventure", true)) {
            libs.put("kyori-adventure", new String[]{
                "net.kyori.adventure.text.Component",
                "net.kyori.adventure.text.serializer.gson.GsonComponentSerializer"
            });
        }
        if (getConfig().getBoolean("warmup-libraries.kotlin", true)) {
            libs.put("kotlin", new String[]{"kotlin.Unit", "kotlin.coroutines.Continuation"});
        }
        if (getConfig().getBoolean("warmup-libraries.protobuf", true)) {
            libs.put("protobuf", new String[]{"com.google.protobuf.Message"});
        }
        if (getConfig().getBoolean("warmup-libraries.mongodb", true)) {
            libs.put("mongodb", new String[]{"com.mongodb.client.MongoClient"});
        }
        if (getConfig().getBoolean("warmup-libraries.reflections", true)) {
            libs.put("reflections", new String[]{"org.reflections.Reflections"});
        }

        for (Map.Entry<String, String[]> entry : libs.entrySet()) {
            String libName = entry.getKey();
            boolean ok = false;
            for (String className : entry.getValue()) {
                ok |= tryLoadClass(className, loaders);
            }
            if (ok) {
                warmupLog.add("    " + libName + " 已预热");
            }
        }
    }

    /** 尝试用多个 ClassLoader 加载类，任一成功即返回 true */
    private boolean tryLoadClass(String className, ClassLoader... loaders) {
        for (ClassLoader loader : loaders) {
            if (loader == null) continue;
            try {
                Class.forName(className, true, loader);
                classesPreloaded++;
                return true;
            } catch (Throwable ignore) {
            }
        }
        return false;
    }

    /** 把 libraries 目录中的所有 jar 加入 ClassLoader 的 URL 列表 */
    private void addLibrariesToClasspath(ClassLoader loader) {
        if (loader == null) return;
        File libDir = new File("libraries");
        if (!libDir.isDirectory()) return;

        List<URL> urls = new ArrayList<>();
        collectJars(libDir, urls);
        if (urls.isEmpty()) return;

        ClassLoader current = loader;
        while (current != null) {
            if (current instanceof URLClassLoader) {
                try {
                    Method addURL = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
                    addURL.setAccessible(true);
                    for (URL url : urls) {
                        try {
                            addURL.invoke(current, url);
                        } catch (Throwable ignore) {
                        }
                    }
                    warmupLog.add("  已将 " + urls.size() + " 个库 jar 加入 ClassLoader");
                    return;
                } catch (Throwable ignore) {
                }
            }
            current = current.getParent();
        }
        warmupLog.add("  警告：未找到 URLClassLoader，库类预热可能不完整（文件缓存预热仍有效）");
    }

    private void collectJars(File dir, List<URL> out) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                collectJars(f, out);
            } else if (f.getName().endsWith(".jar")) {
                try {
                    out.add(f.toURI().toURL());
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * 预读指定插件 jar 中的所有类条目。
     * 虽然这些类属于插件的 ClassLoader，但预读可以：
     *   - 将 jar 内容刷入 OS 文件缓存
     *   - 触发 JarFile 的 ZIP 索引解析
     *   - 尝试加载可加载的类（触发 JVM 验证预热）
     */
    private void preloadPluginClasses(String pluginName, String basePackage) {
        try {
            File pluginJar = findPluginJar(pluginName);
            if (pluginJar == null || !pluginJar.exists()) {
                warmupLog.add("  未找到 " + pluginName + " 的 jar，跳过预加载");
                return;
            }

            ClassLoader pluginLoader = getClass().getClassLoader();
            String baseInternal = basePackage.replace('.', '/');

            try (JarFile jar = new JarFile(pluginJar)) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry e = entries.nextElement();
                    String name = e.getName();
                    if (!name.endsWith(".class")) continue;
                    if (!name.startsWith(baseInternal)) continue;
                    if (name.contains("$")) continue;

                    String className = name.substring(0, name.length() - 6).replace('/', '.');
                    try {
                        Class.forName(className, false, pluginLoader);
                        classesPreloaded++;
                    } catch (Throwable ignore) {
                    }
                }
            }
            warmupLog.add("  " + pluginName + " 类预读完成");
        } catch (Throwable t) {
            warmupLog.add("  " + pluginName + " 预加载失败: " + t.getMessage());
        }
    }

    private File findPluginJar(String pluginName) {
        File pluginsDir = new File("plugins");
        File[] files = pluginsDir.listFiles();
        if (files == null) return null;

        for (File f : files) {
            if (!f.getName().endsWith(".jar")) continue;
            try (JarFile jar = new JarFile(f)) {
                JarEntry entry = jar.getJarEntry("plugin.yml");
                if (entry == null) continue;
                try (InputStream is = jar.getInputStream(entry)) {
                    byte[] buf = new byte[8192];
                    int n = is.read(buf);
                    if (n <= 0) continue;
                    String head = new String(buf, 0, n, "UTF-8");
                    if (head.contains("name: " + pluginName) || head.contains("name: '" + pluginName + "'")) {
                        return f;
                    }
                }
            } catch (Throwable ignore) {
            }
        }
        for (File f : files) {
            if (f.getName().endsWith(".jar") && f.getName().contains(pluginName)) {
                return f;
            }
        }
        return null;
    }

    // ==================== 事件监听 ====================

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPluginEnable(PluginEnableEvent event) {
        String name = event.getPlugin().getName();
        long now = System.currentTimeMillis();
        enableTime.put(name, now);
    }

    @EventHandler
    public void onServerLoad(ServerLoadEvent event) {
        // 服务器完全加载后，计算各插件加载时间
        calculateLoadTimes();
    }

    /** 根据相邻插件 enable 时间差，计算每个插件的近似加载时间 */
    private void calculateLoadTimes() {
        List<Map.Entry<String, Long>> sorted = new ArrayList<>(enableTime.entrySet());
        sorted.sort(Comparator.comparingLong(Map.Entry::getValue));

        long prev = sorted.isEmpty() ? 0 : sorted.get(0).getValue();
        for (int i = 0; i < sorted.size(); i++) {
            Map.Entry<String, Long> e = sorted.get(i);
            if (i == 0) {
                loadTimes.put(e.getKey(), 0L);
            } else {
                loadTimes.put(e.getKey(), e.getValue() - prev);
            }
            prev = e.getValue();
        }
    }

    // ==================== 命令处理 ====================

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("oco")) return false;
        if (!sender.hasPermission("ourcraft.optimizer.admin")) {
            sender.sendMessage("§c你没有权限。");
            return true;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            sender.sendMessage("§6=== OurcraftOptimizer ===");
            sender.sendMessage("§e/oco profile §7- 查看插件加载时间排行");
            sender.sendMessage("§e/oco top §7- 查看最慢的前10个插件");
            sender.sendMessage("§e/oco stats §7- 查看预热统计");
            sender.sendMessage("§e/oco warmup §7- 手动触发预热");
            sender.sendMessage("§e/oco reload §7- 重载配置");
            sender.sendMessage("§7平台: " + (SchedulerUtil.isFolia() ? "Folia" : getServer().getName()));
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "profile":
                showProfile(sender);
                return true;
            case "top":
                showTop(sender, args.length > 1 ? parseTopN(args[1]) : 10);
                return true;
            case "stats":
                showStats(sender);
                return true;
            case "warmup":
                sender.sendMessage("§a开始手动预热...");
                SchedulerUtil.runAsync(this, () -> {
                    doWarmup();
                    sender.sendMessage("§a预热完成。");
                });
                return true;
            case "reload":
                reloadConfig();
                sender.sendMessage("§a配置已重载。");
                return true;
            default:
                sender.sendMessage("§c未知子命令。使用 /oco help 查看帮助。");
                return true;
        }
    }

    private int parseTopN(String arg) {
        try {
            int n = Integer.parseInt(arg);
            return Math.max(1, Math.min(n, 50));
        } catch (NumberFormatException e) {
            return 10;
        }
    }

    private void showProfile(CommandSender sender) {
        sender.sendMessage("§6=== 插件加载时间排行（全部） ===");
        if (loadTimes.isEmpty()) {
            calculateLoadTimes();
        }

        loadTimes.entrySet().stream()
            .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
            .forEach(e -> {
                long t = e.getValue();
                String color = t > 10000 ? "§c" : (t > 3000 ? "§e" : "§a");
                sender.sendMessage(color + e.getKey() + " §7- §f" + t + "ms");
            });

        long total = loadTimes.values().stream().mapToLong(Long::longValue).sum();
        sender.sendMessage("§7插件总启用时间: §f" + total + "ms");
    }

    private void showTop(CommandSender sender, int n) {
        sender.sendMessage("§6=== 最慢的 " + n + " 个插件 ===");
        if (loadTimes.isEmpty()) {
            calculateLoadTimes();
        }

        loadTimes.entrySet().stream()
            .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
            .limit(n)
            .forEach(e -> {
                long t = e.getValue();
                String color = t > 10000 ? "§c" : (t > 3000 ? "§e" : "§a");
                String bar = buildBar(t);
                sender.sendMessage(color + String.format("%-20s", e.getKey()) + " §7- §f" + t + "ms " + bar);
            });

        long total = loadTimes.values().stream().mapToLong(Long::longValue).sum();
        long uptime = System.currentTimeMillis() - serverStartTime;
        sender.sendMessage("§7插件总启用时间: §f" + total + "ms §7| 服务器已运行: §f" + (uptime / 1000) + "s");
    }

    private String buildBar(long ms) {
        int bars = (int) Math.min(20, ms / 1000);
        StringBuilder sb = new StringBuilder("§c");
        for (int i = 0; i < bars; i++) sb.append("█");
        sb.append("§8");
        for (int i = bars; i < 20; i++) sb.append("░");
        return sb.toString();
    }

    private void showStats(CommandSender sender) {
        sender.sendMessage("§6=== OurcraftOptimizer 统计 ===");
        sender.sendMessage("§e预热状态: " + (warmupDone ? "§a完成" : "§c进行中"));
        sender.sendMessage("§e预热耗时: §f" + warmupDuration + "ms");
        sender.sendMessage("§e预热文件: §f" + jarsWarmed + " 个 jar / " + (bytesWarmed / 1024 / 1024) + " MB");
        sender.sendMessage("§e预加载类: §f" + classesPreloaded + " 个");
        sender.sendMessage("§e服务器平台: §f" + (SchedulerUtil.isFolia() ? "Folia" : getServer().getName()));
        sender.sendMessage("§eJava版本: §f" + System.getProperty("java.version"));
        sender.sendMessage("§e插件总数: §f" + getServer().getPluginManager().getPlugins().length);
        sender.sendMessage("§e预热日志:");
        for (String line : warmupLog) {
            sender.sendMessage("§7" + line);
        }
    }
}

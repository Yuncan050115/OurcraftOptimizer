package com.ourcraft.optimizer;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.util.concurrent.TimeUnit;

/**
 * Folia/Paper 统一调度器抽象层
 *
 * 自动检测服务器是否为 Folia，并提供统一的调度接口。
 * - Folia: 使用 RegionScheduler / GlobalRegionScheduler / AsyncScheduler
 * - Paper/Bukkit: 使用 BukkitScheduler
 *
 * 这样插件代码无需关心底层调度差异，一套代码兼容两种平台。
 */
public final class SchedulerUtil {

    private static Boolean foliaSupported = null;

    private SchedulerUtil() {}

    /** 检测当前服务器是否支持 Folia 调度 API */
    public static boolean isFolia() {
        if (foliaSupported == null) {
            try {
                Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
                foliaSupported = true;
            } catch (ClassNotFoundException e) {
                foliaSupported = false;
            }
        }
        return foliaSupported;
    }

    // ==================== 同步任务（主线程 / 区域线程） ====================

    /**
     * 在主线程（Paper）或全局区域线程（Folia）执行任务。
     * 用于需要安全访问 Bukkit API 的操作。
     */
    public static void runSync(Plugin plugin, Runnable runnable) {
        if (isFolia()) {
            Bukkit.getGlobalRegionScheduler().run(plugin, task -> runnable.run());
        } else {
            Bukkit.getScheduler().runTask(plugin, runnable);
        }
    }

    /**
     * 延迟执行同步任务。
     *
     * @param delayTicks 延迟（Paper 为 tick，Folia 转换为对应时间）
     */
    public static void runSyncLater(Plugin plugin, Runnable runnable, long delayTicks) {
        if (isFolia()) {
            // Folia 的 GlobalRegionScheduler 没有 tick 概念，转换为毫秒
            long delayMs = delayTicks * 50L;
            Bukkit.getGlobalRegionScheduler().runDelayed(plugin, task -> runnable.run(), delayMs * 50L); // 实际为纳秒
        } else {
            Bukkit.getScheduler().runTaskLater(plugin, runnable, delayTicks);
        }
    }

    /**
     * 在指定位置的区域线程执行任务（Folia 专用，Paper 回退到主线程）。
     */
    public static void runAtLocation(Plugin plugin, Location location, Runnable runnable) {
        if (isFolia()) {
            Bukkit.getRegionScheduler().run(plugin, location, task -> runnable.run());
        } else {
            Bukkit.getScheduler().runTask(plugin, runnable);
        }
    }

    // ==================== 异步任务 ====================

    /**
     * 在异步线程执行任务。两种平台都使用 AsyncScheduler / BukkitScheduler 异步接口。
     */
    public static void runAsync(Plugin plugin, Runnable runnable) {
        if (isFolia()) {
            Bukkit.getAsyncScheduler().runNow(plugin, task -> runnable.run());
        } else {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, runnable);
        }
    }

    /**
     * 延迟执行异步任务。
     */
    public static void runAsyncLater(Plugin plugin, Runnable runnable, long delayTicks) {
        if (isFolia()) {
            long delayMs = delayTicks * 50L;
            Bukkit.getAsyncScheduler().runDelayed(plugin, task -> runnable.run(), delayMs, TimeUnit.MILLISECONDS);
        } else {
            Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, runnable, delayTicks);
        }
    }

    /**
     * 定时重复执行异步任务。
     *
     * @param periodTicks 间隔（tick）
     */
    public static void runAsyncTimer(Plugin plugin, Runnable runnable, long delayTicks, long periodTicks) {
        if (isFolia()) {
            long delayMs = delayTicks * 50L;
            long periodMs = periodTicks * 50L;
            Bukkit.getAsyncScheduler().runAtFixedRate(plugin, task -> runnable.run(), delayMs, periodMs, TimeUnit.MILLISECONDS);
        } else {
            Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, runnable, delayTicks, periodTicks);
        }
    }

    /**
     * 定时重复执行同步任务。
     */
    public static void runSyncTimer(Plugin plugin, Runnable runnable, long delayTicks, long periodTicks) {
        if (isFolia()) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> runnable.run(), delayTicks, periodTicks);
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, runnable, delayTicks, periodTicks);
        }
    }

    /** 取消所有由本插件注册的任务 */
    public static void cancelAll(Plugin plugin) {
        if (isFolia()) {
            Bukkit.getAsyncScheduler().cancelTasks(plugin);
            Bukkit.getGlobalRegionScheduler().cancelTasks(plugin);
        } else {
            Bukkit.getScheduler().cancelTasks(plugin);
        }
    }
}

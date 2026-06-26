# OurcraftOptimizer

[![Version](https://img.shields.io/badge/version-2.0.0-blue.svg)](https://github.com/Yuncan050115/OurcraftOptimizer)
[![Paper](https://img.shields.io/badge/Paper-1.13--26.2-green.svg)](https://papermc.io)
[![Folia](https://img.shields.io/badge/Folia-1.19+-purple.svg)](https://github.com/PaperMC/Folia)
[![License](https://img.shields.io/badge/license-GPL--3.0-orange.svg)](LICENSE)
[![bStats](https://img.shields.io/badge/bStats-enabled-brightgreen.svg)](https://bstats.org/plugin/bukkit/ZMusicGUI/32219)

一个为 Minecraft 服务器设计的启动与运行优化插件，通过预加载常用库、预热 OS 文件缓存、监控插件加载时间，显著降低重度插件的启动卡顿。支持 Folia 和 Paper/Purpur/Leaf 平台。

## 前置依赖

| 核心 | 版本 | 必需 | 说明 |
|---|---|---|---|
| Paper / Purpur / Leaf | 1.13+ | ✅ | 任意 Paper 分支 |
| Folia | 1.19+ | ❌ | 可选，自动适配 |

无需任何额外前置插件，开箱即用。

## 兼容性

| Minecraft | Paper / Purpur / Leaf / Folia | 状态 |
|---|---|---|
| 1.19.x | 1.19+ | ✅ |
| 1.20.x | 1.20+ | ✅ |
| 1.21.x | 1.21+ | ✅ |
| 26.1.x | 26.1+ | ✅ |
| 26.2.x | 26.2+ | ✅ |

## 功能

### OS 文件缓存预热

- 在 `onLoad` 阶段后台读取 `libraries/` 和 `plugins/` 下所有 jar 文件
- 将文件内容刷入操作系统文件缓存
- 后续 `SpigotLibraryLoader` 和 `PluginClassLoader` 读取这些 jar 时直接从内存获取，无需磁盘 I/O
- 对所有插件完全透明，不影响任何功能

### JVM 类加载预热

- 预先加载常用库类（byte-buddy、JDBC 驱动、netty、gson、snakeyaml 等）
- 触发 JVM 类验证基础设施和 JIT 编译预热
- 即使类在不同的 IsolatedClassLoader 中，预热也能加速后续类加载

### 插件类预读

- 遍历 Vegas / TradeMe 等目标插件的 jar 条目
- 提前触发 ZIP 索引解析和字节码读取
- 将 jar 内容刷入 OS 文件缓存

### 加载时间监控

- 通过 `PluginEnableEvent` 记录每个插件的近似加载时间
- 服务器完全加载后自动计算时间排行
- 可视化进度条显示

### Folia 兼容

- 自动检测服务器是否为 Folia
- 通过 `SchedulerUtil` 抽象层统一调度接口
- 一套代码兼容 Folia 和 Paper 系列核心

## 命令

| 命令 | 别名 | 说明 |
|---|---|---|
| `/oco profile` | `/ourcraftoptimizer`, `/ourcraftopt` | 查看全部插件加载时间排行 |
| `/oco top [N]` | — | 查看最慢的 N 个插件（默认10，最多50） |
| `/oco stats` | — | 查看预热统计（文件数/字节数/类数/平台） |
| `/oco warmup` | — | 手动触发预热 |
| `/oco reload` | — | 重载配置文件 |
| `/oco help` | — | 查看帮助 |

## 权限

| 权限节点 | 默认 | 说明 |
|---|---|---|
| `ourcraft.optimizer.admin` | OP | 管理功能（查看统计/触发预热/重载） |

## 配置文件

`plugins/OurcraftOptimizer/config.yml`：

```yaml
# 是否在 onLoad 阶段启动后台预热（强烈建议保持开启）
warmup-on-load: true

# 是否尝试预加载 Vegas 的所有类
preload-vegas: true

# 是否尝试预加载 TradeMe 的所有类
preload-trademe: true

# 是否把 libraries 目录加入 ClassLoader 以加速库加载
add-libraries-to-classpath: true

# 是否启用 bStats 匿名统计
bstats: true

# 预热的库列表
warmup-libraries:
  byte-buddy: true
  sqlite: true
  mysql: true
  mariadb: true
  postgres: false
  hikaricp: true
  snakeyaml: true
  gson: true
  netty: true
  kyori-adventure: true
  kotlin: true
  protobuf: true
  mongodb: true
  reflections: true
```



### OurcraftOptimizer 如何优化？

1. **OS 文件缓存预热**：在服务器启动早期（onLoad），后台线程读取所有 jar 文件到 OS 缓存。后续 `SpigotLibraryLoader` 加载 byte-buddy 等库时直接从内存读取，消除磁盘 I/O 等待。
2. **JVM 预热**：预先加载 byte-buddy 核心类，触发 JVM 类验证和 JIT 预热，减少后续类加载开销。
3. **插件类预读**：遍历 Vegas/TradeMe jar 条目，提前触发 ZIP 索引解析。

**注意**：Vegas/TradeMe 哈基这种的内部初始化逻辑无法绕过，35秒/23秒不会完全消除，预计可减少 3-8 秒的 I/O 和类加载开销。

## 构建

```
git clone https://github.com/Yuncan050115/OurcraftOptimizer.git
cd OurcraftOptimizer
# 需要提取 leaf-api jar 作为编译依赖
# 从 serverleaf26.1.2.jar 的 META-INF/libraries/cn/dreeam/leaf/leaf-api/ 中提取
javac -encoding UTF-8 -source 21 -target 21 -cp leaf-api.jar -d out src/main/java/com/ourcraft/optimizer/*.java
jar cf OurcraftOptimizer.jar -C out .
```

**要求**：JDK 21+（编译需要 JDK 25+，因为 leaf-api class 版本为 69.0）

## bStats

本插件使用 [bStats](https://bstats.org/) 收集匿名使用数据（pluginId: 32219），帮助开发者了解插件使用情况。你可以在 `plugins/bStats/config.yml` 中关闭统计，或在 `plugins/OurcraftOptimizer/config.yml` 中设置 `bstats: false`。

## 更新日志

### v2.0.0 (2026-06-26)

- ✨ 新增 Folia 兼容支持（`SchedulerUtil` 抽象层）
- 📊 集成 bStats 匿名数据统计（自定义图表：服务器平台/Java版本/预热文件数）
- 🎨 新增 `/oco top [N]` 命令，带可视化进度条
- 🎨 新增 `ServerLoadEvent` 自动计算插件加载时间
- ⚙️ 新增 `bstats` 配置开关
- 🔧 使用 `SchedulerUtil` 替代直接 Bukkit 调度

### v1.0.0 (2026-06-26)

- 🎉 初始发布
- ✨ OS 文件缓存预热
- ✨ JVM 类加载预热（14种常用库）
- ✨ Vegas / TradeMe 插件类预读
- ✨ 插件加载时间监控（`/oco profile`）
- ✨ 预热统计（`/oco stats`）

## 贡献指南

欢迎提交 Issue 和 Pull Request！

1. Fork 本仓库
2. 创建分支 (`git checkout -b feature/你的分支名字`)
3. 提交更改 (`git commit -m '你的分支名字'`)
4. 推送到分支 (`git push origin feature/你的分支名字`)
5. 创建 Pull Request

## 作者

- **OurcraftOptimizer**：[云灿 (Yuncan)](https://yuncan.xyz/)

## 许可证

本项目基于 [GPL-3.0](https://www.gnu.org/licenses/gpl-3.0.html) 许可证开源。

```
OurcraftOptimizer — Minecraft server startup optimizer
Copyright (C) 2026 Yuncan

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.
```

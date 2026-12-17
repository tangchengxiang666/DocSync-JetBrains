# DocSync for JetBrains

[![JetBrains Marketplace](https://img.shields.io/badge/JetBrains%20Marketplace-DocSync-000000?logo=jetbrains)](https://plugins.jetbrains.com/)
[![Release](https://img.shields.io/github/v/release/tangchengxiang666/DocSync-JetBrains)](https://github.com/tangchengxiang666/DocSync-JetBrains/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)

**[DocSync](https://github.com/tangchengxiang666/DocSync)** 官方 JetBrains 全家桶可视化插件（支持 **IntelliJ IDEA / GoLand / PyCharm / WebStorm 2024.1+**）。

无需启动后端服务，在 IDE 内直接检测代码与 OpenAPI / Swagger / Apifox 文档的字段级漂移，并一键安全同步回 Apifox。

## 核心功能

- **多语言行号 Gutter 图标**：在 Spring Boot (Java/Kotlin)、Gin (Go)、FastAPI (Python)、NestJS (TS) 接口定义旁点击绿色图标，一键同步单个接口、预览增量补丁或检测漂移
- **可视化接口比对面板**：按 `BREAKING` / `WARNING` / `ZOMBIE` 与模块范围筛选，支持双击接口直达方法、双击字段穿透泛型直达 DTO/VO 源码
- **多模块自动分组扫描与同步**：支持 Spring Cloud / Maven / Gradle 多模块映射，跨模块批量勾选同步时自动路由到对应的 Apifox Module ID 与目录
- **保存时漂移提醒 & 增量扫描**：可自定义 `git diff` 基准分支（如 `origin/main`、`origin/dev`）与 Apifox 已有接口覆盖策略
- **开箱即用**：内置 `docsync` CLI 一键安装/升级、版本防呆提示、Apifox Token 加密存储（`PasswordSafe`）及 MCP 一键配置

## 安装方式

### 方式一：JetBrains Marketplace 安装（推荐）
打开 IntelliJ IDEA / GoLand / PyCharm / WebStorm → `Settings → Plugins → Marketplace` → 搜索 **`DocSync`** → 点击 **Install**。

### 方式二：离线包安装
前往 [Releases](https://github.com/tangchengxiang666/DocSync-JetBrains/releases) 下载 `DocSync-JetBrains-x.y.z.zip`，在 IDE 中选择 `Settings → Plugins → ⚙️ → Install Plugin from Disk...` 安装。

## 快速配置

1. 打开 `Settings → Tools → DocSync`；
2. 若本机未安装 CLI，点击 **一键安装 / 更新 CLI**（推荐搭配 `docsync v0.5.0+`）；
3. 填写 OpenAPI 文件路径或 Apifox Project ID / Access Token，点击底部 **DocSync** 工具窗口开始扫描与同步。

> 更多 CLI、CI/CD 与 MCP 详细文档请访问 **[DocSync 官网](https://docsync.tangchengxiang.win:8443)**。

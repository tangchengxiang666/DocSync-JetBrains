# DocSync for JetBrains

[![JetBrains Marketplace](https://img.shields.io/badge/JetBrains%20Marketplace-DocSync-000000?logo=jetbrains)](https://plugins.jetbrains.com/)
[![Release](https://img.shields.io/github/v/release/tangchengxiang666/DocSync-JetBrains)](https://github.com/tangchengxiang666/DocSync-JetBrains/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)

**[DocSync](https://github.com/tangchengxiang666/DocSync)** 官方 JetBrains 全家桶可视化插件（支持 **IntelliJ IDEA / GoLand / PyCharm / WebStorm / Rider 2024.1+**）。

无需启动后端服务，在 IDE 内直接检测代码与 **Apifox / Postman / YApi / ApiPost / OpenAPI / Swagger** 文档的字段级漂移，支持提交前破坏性变更门禁、一键生成 `.http` 调试请求，并安全增量同步回目标文档平台。

## 核心功能

- **多文档平台双向支持**：全面支持 **Apifox**、**Postman**（本地 Collection v2.1 `.json` 免 Key 无损原位合并 & 远程 UID）、**YApi**（开放接口直连与 `good`/`normal`/`merge` 合并策略）、**ApiPost**（OpenAPI 网关直连）、本地 OpenAPI 文件（`--apply` 原位合并）与远程 Swagger/OpenAPI URL（只读对比），设置页内置异步「测试连接」与 `PasswordSafe` 独立加密凭据存储
- **Git 提交前契约门禁（Commit Check）**：在 Git Commit 面板内置「提交前检测 DocSync 接口漂移」开关，仅扫描本次待提交的受影响接口；发现 `BREAKING` 变更弹窗拦截，支持「一键同步到目标平台并提交」「查看比对面板 / Diff」「仍要提交」「取消提交」
- **跨语言一键生成 `.http` 调试请求**：在任意支持语言的 Gutter 图标或 ToolWindow 接口右键菜单一键生成 JetBrains HTTP Client `.http` 临时文件，自动展开请求体 JSON 示例（含循环 `$ref` 防护）、URL 编码与路径变量
- **行内漂移波浪线与原生左右双栏 Diff**：在编辑器代码行内实时标出接口漂移并提供快捷修复，支持打开 IntelliJ 原生左右双栏 Schema Diff 对比代码与文档结构
- **多语言行号 Gutter 图标**：覆盖 Spring Boot (Java/Kotlin)、Gin (Go)、FastAPI / Flask / Django (Python)、NestJS / Express (TS/JS)、ASP.NET Core (C#)，点击图标一键同步单个接口、生成 `.http`、预览补丁或检测漂移
- **可视化接口比对面板 & 多模块分组同步**：按 `BREAKING` / `WARNING` / `ZOMBIE` 与模块范围筛选，搜索框高度与筛选按钮统一，极窄侧边栏下自动优先保留搜索输入空间并将多余筛选折叠至更多菜单；长路径截断始终显示省略号并保留完整路径复制；双击接口直达方法、双击字段穿透泛型直达 DTO/VO 源码；支持 Spring Cloud / Maven / Gradle 多模块映射自动路由至对应平台的模块/子项目 ID 与目标目录/分类
- **原生体验与开箱即用**：配备深浅色专属 ToolWindow SVG 图标与 IntelliJ 原生 `AllIcons` 体系，详情说明与深浅主题自动适配高对比度；内置 `docsync` CLI 一键安装/升级、版本防呆提示、`PasswordSafe` 加密存储与独立凭据编辑状态管理，以及多平台 MCP 一键配置

## 安装方式

### 方式一：JetBrains Marketplace 安装（推荐）
打开 IntelliJ IDEA / GoLand / PyCharm / WebStorm / Rider → `Settings → Plugins → Marketplace` → 搜索 **`DocSync`** → 点击 **Install**。

### 方式二：离线包安装
前往 [Releases](https://github.com/tangchengxiang666/DocSync-JetBrains/releases) 下载 `DocSync-JetBrains-x.y.z.zip`，在 IDE 中选择 `Settings → Plugins → ⚙️ → Install Plugin from Disk...` 安装。

## 快速配置

1. 打开 `Settings → Tools → DocSync`；
2. 若本机未安装 CLI，点击 **一键安装 / 更新 CLI**（推荐搭配 `docsync v0.7.0+`）；
3. 选择文档源类型（Apifox / Postman / YApi / ApiPost / 本地 OpenAPI / 远程 URL / `.docsyncrc.yaml`），点击 **测试连接** 校验连通性后，即可在底部 **DocSync** 工具窗口开始扫描与同步。

> 更多 CLI、CI/CD 与 MCP 详细文档请访问 **[DocSync 官网](https://docsync.tangchengxiang.win:8443)**。

# DocSync for JetBrains (IntelliJ IDEA)

[DocSync](https://github.com/tangchengxiang666/DocSync) 的官方 IntelliJ IDEA 可视化插件。  
在 Spring Boot Controller 接口方法左侧直接显示 **Gutter 图标**，支持点击一键同步单个接口到 Apifox、预览 OpenAPI 3.0.3 增量补丁（含字段说明与 `components.schemas` 共享数据模型）、检测接口漂移，并内置 **Spring Cloud 多模块映射**、**一键安装 CLI** 与 **MCP 快捷接入**。

## 核心特性

- **接口级 Gutter 图标**：自动识别 `@RestController` / `@Controller` 与 `@GetMapping` / `@PostMapping` / `@PutMapping` / `@DeleteMapping` / `@PatchMapping` / `@RequestMapping`
- **一键单接口同步 / 预览补丁**：只生成与同步当前接口，绝不覆盖 Apifox 中未改动的接口
- **Spring Cloud / 多模块映射**：在 `Settings → Tools → DocSync` 中支持一键导入项目模块，按 IDEA 模块名或子目录前缀分别映射到不同的 Apifox `moduleId` 与 `targetEndpointFolderId`（未命中时自动回退默认配置）
- **可视化接口比对面板（ToolWindow）**：类似 `docsync ui` TUI 的原生可视化界面，左侧可勾选接口清单（支持按 `BREAKING` / `WARNING` / `ZOMBIE`、模块范围和关键字实时筛选），右侧查看结构化字段级漂移明细，支持批量预览补丁与一键增量同步到 Apifox
- **一键自动安装 / 更新 DocSync CLI**：未安装 `docsync` 时，点击设置页按钮或错误通知按钮即可自动识别系统架构从 GitHub Releases 下载并安装到 `~/.local/bin`；若本机已安装且已是最新版本则自动跳过下载
- **AI / MCP 快捷接入**：自动生成标准 `mcpServers` JSON 配置（使用环境变量占位符保护 Token），支持一键复制或写入项目 `.cursor/mcp.json`
- **安全凭证存储**：Apifox Access Token 使用 JetBrains `PasswordSafe` 加密存储
- **底部 ToolWindow**：一键全量扫描（`docsync check`）或 `git diff origin/main` 增量扫描

## 安装方式

1. 前往 [GitHub Releases](https://github.com/tangchengxiang666/DocSync-JetBrains/releases) 的 **Assets** 中下载 `DocSync-JetBrains-x.y.z.zip`（不要下载 `Source code (zip)`）。
2. 打开 IntelliJ IDEA（2024.1+）：`Settings → Plugins → ⚙️ → Install Plugin from Disk...`，选择下载的 `.zip` 并重启 IDE。
3. 打开 `Settings → Tools → DocSync`：
   - 若本机未安装 `docsync` CLI，点击 **一键安装 / 更新 CLI** 自动下载安装；
   - 填写 Apifox Project ID 与 Access Token（多模块项目可点击 **一键导入项目模块** 配置各微服务对应的 Apifox Module ID / Folder ID）；
   - 点击 **测试 CLI** 验证环境就绪。

## 兼容性

- IntelliJ IDEA 2024.1 及以上版本（`sinceBuild = 241`，无上限限制）
- 推荐搭配 `docsync` CLI `v0.4.2+` 使用

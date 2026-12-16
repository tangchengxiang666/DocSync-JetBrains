# DocSync JetBrains Plugin (IntelliJ IDEA)

**DocSync** 的官方 JetBrains / IntelliJ IDEA 可视化插件——直接在 Spring Boot Controller 接口定义行号左侧点击图标，即可检测文档漂移、预览 OpenAPI 3.0.3 补丁或一键安全增量同步到 Apifox。

- 核心引擎仓库：[tangchengxiang666/DocSync](https://github.com/tangchengxiang666/DocSync)
- 官方文档站：https://docsync.tangchengxiang.win:8443

## 核心功能

1. **接口行号槽快捷图标（Gutter Icon）**：
   - 自动识别 `@RestController` / `@Controller` 中的 `@GetMapping`、`@PostMapping`、`@PutMapping`、`@DeleteMapping`、`@PatchMapping`、`@RequestMapping`。
   - 点击图标即可选择：
     - **⚡ 同步当前接口到 Apifox**：后台进度条静默同步单个接口（自动携带 JavaDoc / 注释说明及 `components.schemas` 共享模型，绝不覆盖未改动接口）。
     - **📄 预览 OpenAPI 3.0.3 补丁**：弹窗查看增量 JSON（支持一键复制或直接点「同步到 Apifox」）。
     - **🔍 检测接口漂移**：在底部 DocSync 工具窗口高亮展示漂移详情。
2. **底部可视化工具窗口（DocSync ToolWindow）**：一键全量扫描 / `git diff origin/main` 增量扫描与结果查看。
3. **安全配置面板（`Settings → Tools → DocSync`）**：
   - 自动识别系统中的 `docsync` CLI（支持一键测试 CLI 版本）；
   - 配置 Apifox 项目 ID、模块 ID、目标目录 ID（与 `.docsyncrc.yaml` 无缝兼容）；
   - Apifox Access Token 通过 JetBrains `PasswordSafe` 加密存储，绝不明文落盘。

## 安装步骤（无需下载源码）

### 1. 先安装 `docsync` CLI（v0.4.2+）

```powershell
# Windows (PowerShell)
irm https://raw.githubusercontent.com/tangchengxiang666/DocSync/main/install.ps1 | iex
```

```bash
# macOS / Linux
curl -fsSL https://raw.githubusercontent.com/tangchengxiang666/DocSync/main/install.sh | sh
```

### 2. 在 IntelliJ IDEA 中安装本插件

1. 前往 [Releases](https://github.com/tangchengxiang666/DocSync-JetBrains/releases) 下载最新的 `DocSync-JetBrains-*.zip`；
2. 打开 IntelliJ IDEA → **Settings（设置）→ Plugins（插件）→ ⚙️ → Install Plugin from Disk...**；
3. 选择下载的 `.zip` 文件，重启 IDEA 生效；
4. 打开 **Settings → Tools → DocSync**，点击「测试 CLI」确认正常，填入 Apifox 项目 ID 与 Token（或直接使用项目根目录的 `.docsyncrc.yaml`）即可开始在接口左侧点图标一键同步！

## 兼容版本

- IntelliJ IDEA **2024.1+**（Community / Ultimate 均支持）
- 构建方式：`gradle buildPlugin`（JDK 17+ / 21）

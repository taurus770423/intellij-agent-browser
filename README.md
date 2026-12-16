# Agent Browser（IntelliJ 外掛）

在 IntelliJ 裡放一個內嵌 Chromium（JCEF）瀏覽器的 Tool Window，並透過 **IntelliJ 內建的 MCP Server**
把瀏覽器操作開放給 Claude Code 等 agent，用來驗證前端開發成果（類似 Claude Code Desktop 的瀏覽器面板）。

## 架構

```
Claude Code ──MCP──▶ IntelliJ 內建 MCP Server ──▶ BrowserToolset (mcpToolset 擴充點)
                                                        │
                                                        ▼
                                            AgentBrowserService（每個專案一個）
                                                        │  CDP（JCEF 內建 CefDevToolsClient，不開 debug port）
                                                        ▼
                                     「Agent Browser」Tool Window 裡的 JBCefBrowser
```

| 檔案 | 職責 |
|---|---|
| `mcp/BrowserToolset.kt` | MCP 工具定義（名稱、描述、參數） |
| `browser/AgentBrowserService.kt` | 建立瀏覽器、CDP 連線、實作各動作 |
| `browser/CdpSession.kt` | 包裝 `CefDevToolsClient`（送 CDP 指令、收事件） |
| `browser/BrowserEvents.kt` | 收集 console / network 事件（環形緩衝） |
| `browser/PageScripts.kt` | 注入頁面的 JS：產生 snapshot、指派 `ref`、定位元素 |
| `ui/` | Tool Window：網址列、上一頁/下一頁/重新整理/DevTools、Agent 動作狀態列 |

## MCP 工具

| 工具 | 說明 |
|---|---|
| `browser_navigate` | 開啟網址並等待載入 |
| `browser_navigate_back` / `browser_reload` | 上一頁 / 重新整理 |
| `browser_snapshot` | 頁面文字大綱（含 `[ref=eN]`），讀頁面優先用這個 |
| `browser_click` / `browser_type` / `browser_select_option` / `browser_press_key` | 互動（真實滑鼠/鍵盤事件） |
| `browser_evaluate` | 在頁面執行 JS 並回傳 JSON |
| `browser_take_screenshot` | 截圖存成 PNG，回傳路徑讓 agent 讀檔查看 |
| `browser_wait_for` | 等文字出現/消失或等幾秒 |
| `browser_console_messages` | console、未捕捉例外、瀏覽器 log |
| `browser_network_requests` | 自上次 navigate 以來的請求與狀態碼 |

> IntelliJ 2026.3 的 MCP 工具結果只支援文字，所以截圖以「存檔 + 回傳路徑」的方式提供。

## 需求

- IntelliJ IDEA 2026.3（build 263）以上，內建 MCP Server 外掛與 JCEF
- JDK 25（建置用）

`gradle.properties` 的 `platformLocalPath` 指向本機安裝的 IDE，編譯與 `runIde` 都直接使用它，不用另外下載 IDE。

## 開發

```powershell
$env:JAVA_HOME = "$HOME\scoop\apps\temurin25-jdk\current"
.\gradlew.bat runIde        # 開沙盒 IDE，並自動開啟 demo/ 專案
.\gradlew.bat buildPlugin   # 產出 build/distributions/agent-browser-0.1.0.zip
```

沙盒 IDE 第一次啟動時，到 **Settings → Tools → MCP Server** 勾選 *Enable MCP Server*
（或在啟動前把下列內容存成 `.intellijPlatform/sandbox/agent-browser/IU-2026.3.1/config_runIde/options/mcpServer.xml`）：

```xml
<application>
  <component name="McpServerSettings">
    <option name="enableMcpServer" value="true" />
  </component>
</application>
```

## 安裝到日常使用的 IDE

1. `.\gradlew.bat buildPlugin`
2. IntelliJ → **Settings → Plugins → ⚙ → Install Plugin from Disk…**，選 `build/distributions/agent-browser-0.1.0.zip`，重啟 IDE。
   或者：用 **File → Exit** 關閉 IntelliJ，在 IntelliJ 以外的終端機執行
   `powershell -ExecutionPolicy Bypass -File scripts\install-plugin.ps1`（會取代舊版 `agent-browser` 資料夾），再開 IDE。
3. **Settings → Tools → MCP Server**：啟用 MCP Server，並用 *Auto-Configure* 把 Claude Code 接上（已接過就不用再做）。
4. 在 IntelliJ 終端機啟動 `claude`，請它「用 browser_navigate 打開 http://localhost:5173 並檢查畫面」。
   第一次呼叫時右側會自動打開 **Agent Browser** Tool Window。

### 工具清單與路由模式

2026.3 的 MCP Server 預設用 *via router* 模式，一般工具只能透過 `execute_tool` 呼叫。
本外掛的 toolset 設了 `alwaysIncluded() = true`，所以 `browser_*` 工具**一定會直接列在工具清單上**
（在 Claude Code 中顯示為 `mcp__<server>__browser_navigate` 等），agent 一連上就看得到工具說明。
呼叫時請帶 `projectPath`（目前工作目錄），否則 IDE 可能無法判斷是哪個專案的瀏覽器。

透過 `execute_tool` 呼叫也可以，參數以 shell 方式解析（字串要加引號，陣列傳 JSON）：

```
browser_navigate --url http://localhost:5173
browser_select_option --ref e2 --values '["blue"]'
```

MCP Server 的 HTTP 端點是 `http://127.0.0.1:<port>/stream`（port 見 Settings → Tools → MCP Server），
每次工具呼叫的上限約 30 秒，所以外掛內部的等待都控制在這之內。

## 讓 agent 主動使用：skill

工具說明只告訴 agent「能做什麼」；[`skills/agent-browser/SKILL.md`](skills/agent-browser/SKILL.md)
告訴它「什麼時候該用、怎麼驗證」（改完 UI → 開頁面 → snapshot → 操作 → 查 console / network → 截圖）。
Claude Code 會依 skill 的 description 在前端相關工作時自動載入。

安裝給所有專案用：

```powershell
New-Item -ItemType Directory -Force "$HOME\.claude\skills\agent-browser" | Out-Null; Copy-Item skills\agent-browser\SKILL.md "$HOME\.claude\skills\agent-browser\"
```

或只給某個前端專案用：複製到該專案的 `.claude/skills/agent-browser/SKILL.md` 並一起 commit。
其他 agent（如 Codex）可在專案的 `AGENTS.md` 加一段指向這份流程的說明。

## 手動試玩

`demo/index.html` 是測試頁：表單、下拉選單、勾選框、會丟錯的按鈕、會失敗的請求。
在 Agent Browser 網址列輸入 `file:///.../demo/index.html`，或請 agent 打開它。

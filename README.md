# Agent Browser（IntelliJ 外掛）

[![Release](https://img.shields.io/github/v/release/taurus770423/intellij-agent-browser)](https://github.com/taurus770423/intellij-agent-browser/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/taurus770423/intellij-agent-browser/total)](https://github.com/taurus770423/intellij-agent-browser/releases)
[![License: MIT](https://img.shields.io/github/license/taurus770423/intellij-agent-browser)](LICENSE)
[![IntelliJ IDEA 2026.3+](https://img.shields.io/badge/IntelliJ%20IDEA-2026.3%2B-000000?logo=intellijidea)](https://www.jetbrains.com/idea/)
[![MCP](https://img.shields.io/badge/MCP-tools-blue)](https://modelcontextprotocol.io/)

在 IntelliJ 裡放一個內嵌 Chromium（JCEF）瀏覽器的 Tool Window，並透過 **IntelliJ 內建的 MCP Server**
把瀏覽器操作開放給 Claude Code 等 agent，用來驗證前端開發成果（類似 Claude Code Desktop 的瀏覽器面板）。

## 安裝（從 Release 下載）

需要 **IntelliJ IDEA 2026.3（build 263）以上**，以及 Claude Code CLI。

### 1. 下載外掛

到 [Releases](https://github.com/taurus770423/intellij-agent-browser/releases/latest) 下載 `agent-browser-<版本>.zip`。
**不要解壓縮**，IntelliJ 直接安裝 zip。

已安裝 GitHub CLI 的話，也可以這樣下載到目前資料夾：

```powershell
gh release download --repo taurus770423/intellij-agent-browser --pattern "agent-browser-*.zip"
```

### 2. 安裝到 IntelliJ

1. **Settings → Plugins → ⚙ → Install Plugin from Disk…**，選剛下載的 zip。
2. 用 **File → Exit** 完整關閉 IntelliJ 再打開（只關專案視窗不算重啟）。
3. 確認 **Settings → Plugins → Installed** 裡有 **Agent Browser**。

更新版本時做法相同：直接安裝新的 zip，IntelliJ 會取代舊版，然後重啟。

### 3. 讓 Claude Code 連上 IDE

1. **Settings → Tools → MCP Server**：勾選 **Enable MCP Server**。
2. 在同一頁對 Claude Code 按 **Auto-Configure**（已設定過就不用再做）。
3. 在 IntelliJ 終端機開新的 `claude`，輸入 `/mcp`，確認 IDE 的 MCP server 已連線，且有 `browser_navigate` 等工具。

### 4. 安裝 skill（建議）

讓 Claude Code 在改完前端程式後主動用 Agent Browser 驗證（說明見[下方](#讓-agent-主動使用skill)）。

外掛內建這份 skill：偵測到 `~/.claude` 時，開專案會跳出通知詢問是否安裝；也可以隨時到
**Settings → Tools → Agent Browser → Claude Code Skill** 按 **Install Skill**。之後外掛更新帶來新版 skill 時會再詢問。

或手動安裝：

```powershell
New-Item -ItemType Directory -Force "$HOME\.claude\skills\agent-browser" | Out-Null; Invoke-WebRequest "https://raw.githubusercontent.com/taurus770423/intellij-agent-browser/master/skills/agent-browser/SKILL.md" -OutFile "$HOME\.claude\skills\agent-browser\SKILL.md"
```

### 5. 試用

啟動前端 dev server，請 Claude「打開 http://localhost:5173 檢查畫面」。
第一次呼叫時，IDE 右側會自動打開 **Agent Browser** Tool Window。

**看不到 `browser_*` 工具？** 通常是 IDE 沒有完整重啟，或 `claude` 在 IDE 啟動前就開了：用 `/mcp` 重新連線或重開 `claude`。
連線出現 `ECONNREFUSED` 表示 IDE 沒開或 MCP Server 沒啟用。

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
| `browser_status` | 外掛版本、目前頁面、viewport／媒體模擬、截圖資料夾、最近的對話框；不會開啟瀏覽器 |
| `browser_navigate` | 開啟網址並等待載入 |
| `browser_navigate_back` / `browser_reload` | 上一頁 / 重新整理（`ignoreCache: true` 略過快取，等同 Ctrl+F5） |
| `browser_resize` | 調整 viewport 寬高（mobile / tablet / laptop / desktop 預設或指定寬度），檢查 RWD；會警告水平溢出與缺少 viewport meta。比工具視窗大時，面板會出現捲軸，截圖仍是完整尺寸 |
| `browser_emulate_media` | 模擬 `prefers-color-scheme`（light / dark）、`prefers-reduced-motion`（reduce）與 print 媒體；未指定時使用設定中的預設配色（淺色） |
| `browser_snapshot` | 頁面文字大綱（含 `[ref=eN]`），讀頁面優先用這個；iframe 內容（含跨來源、巢狀）列在 `iframe` 那行底下，ref 形如 `f1e3`，其他工具照常使用；表單欄位標示 `[required]`、`[invalid: "訊息"]`，密碼值不顯示 |
| `browser_click` / `browser_hover` / `browser_type` / `browser_select_option` / `browser_press_key` | 互動（真實滑鼠/鍵盤事件；hover 會觸發 `:hover` 樣式與 tooltip；按鍵支援 `Shift+Tab`、`Control+A` 等組合鍵，複製/剪下/貼上會被拒絕以保護剪貼簿；點擊或 Enter 送出表單卻被驗證擋下時，會列出無效欄位與訊息） |
| `browser_drag` | 用真實滑鼠把一個元素拖到另一個元素上；支援 HTML5 拖放（snapshot 中標示 `[draggable]`、`[drop target]`）與以滑鼠/pointer 事件實作的拖曳（排序清單等） |
| `browser_scroll` | 用真實滑鼠滾輪捲動頁面或捲動區塊（snapshot 中標示 `[scrollable]`），可往上下左右或到頂/到底；會回報位置、剩餘距離，以及頁面是否開始載入更多（無限捲動） |
| `browser_handle_dialog` | 設定下一個 alert / confirm / prompt 要接受或取消（可填 prompt 文字） |
| `browser_evaluate` | 在頁面執行 JS 並回傳 JSON（只在最上層頁面，不進 iframe）；可在設定中停用 |
| `browser_take_screenshot` | 截圖存成 PNG（可視範圍、整頁，或用 `ref` 只截單一元素），回傳路徑讓 agent 讀檔查看；整頁截圖會暫時把視窗拉高，有延遲載入或無限捲動的頁面可能因此多載入內容，結果會註明 |
| `browser_wait_for` | 等文字出現/消失（含 iframe 內的文字）、等網路閒置（`networkIdle`，500ms 內沒有請求）或等幾秒 |
| `browser_console_messages` | console、未捕捉例外、瀏覽器 log |
| `browser_network_requests` | 自上次 navigate 或 reload 以來的請求與狀態碼 |

> IntelliJ 2026.3 的 MCP 工具結果只支援文字，所以截圖以「存檔 + 回傳路徑」的方式提供。

- **截圖位置**：系統暫存資料夾的 `agent-browser/screenshots`（Windows 為 `%TEMP%\agent-browser\screenshots`），不會寫進專案；只保留最新 50 張，較舊的在下次截圖時刪除。`browser_status` 會顯示實際路徑。
- **對話框**：alert / confirm / prompt 永遠不會卡住瀏覽器。預設 alert 按確定、confirm 與 prompt 按取消；每個對話框都會以 `[dialog]` 開頭的 warning 記到 console。做法是在頁面中替換這三個函式，所以頁面看到的 `window.alert` 不是原生函式。`beforeunload` 提示一律略過並離開頁面。
- **唯讀標記**：`browser_status`、`browser_snapshot`、`browser_take_screenshot`、`browser_wait_for`、`browser_console_messages`、`browser_network_requests` 帶有 MCP 的 `readOnlyHint`；`browser_evaluate` 標為 `destructiveHint`。
- **預設配色**：頁面預設看到 `prefers-color-scheme: light`，不受 IDE 或作業系統的深色主題影響，所以每台電腦的驗證結果一致（和 Playwright 的預設相同）。可在 **Settings → Tools → Agent Browser** 改成深色或「跟隨系統」；agent 用 `browser_emulate_media` 指定的配色優先，`reset` 後回到這個預設。`browser_status` 會顯示目前生效的配色。
- **頁面底色**：IntelliJ 內嵌的 Chromium 不會畫頁面的底色（沒設背景的地方是透明的），所以外掛會向頁面查詢 CSS 的 `Canvas` 顏色——一般是白色，頁面宣告 `color-scheme: dark` 且處於深色模式時是 `#121212`——並用它當面板的底色、填入截圖的透明處，讓你看到的畫面和 agent 的截圖都和 Chrome 一致。查詢時會在 `<html>` 下短暫加入再移除一個看不見的 `<div>`。
- **停用 `browser_evaluate`**：**Settings → Tools → Agent Browser** 取消勾選後，`browser_evaluate` 會回傳錯誤，其他工具照常運作。

## 開發

需要 JDK 25，以及本機安裝的 IntelliJ IDEA 2026.3 以上。
`gradle.properties` 的 `platformLocalPath` 指向本機安裝的 IDE，編譯與 `runIde` 都直接使用它，不用另外下載 IDE；
在其他電腦建置前，請先把它改成該電腦的 IntelliJ 安裝路徑。

```powershell
$env:JAVA_HOME = "$HOME\scoop\apps\temurin25-jdk\current"
.\gradlew.bat runIde        # 開沙盒 IDE，並自動開啟 demo/ 專案
.\gradlew.bat buildPlugin   # 產出 build/distributions/agent-browser-<版本>.zip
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

### 安裝自己建置的版本

1. `.\gradlew.bat buildPlugin`
2. 用 **Install Plugin from Disk…** 安裝 `build/distributions/agent-browser-<版本>.zip`，重啟 IDE。
   或者：用 **File → Exit** 關閉 IntelliJ，在 IntelliJ 以外的終端機執行
   `powershell -ExecutionPolicy Bypass -File scripts\install-plugin.ps1`（會取代舊版 `agent-browser` 資料夾），再開 IDE。
3. 連上 Claude Code 的步驟同[安裝](#3-讓-claude-code-連上-ide)第 3 步。

### 發佈新版本

GitHub Actions（[`.github/workflows/build.yml`](.github/workflows/build.yml)）會在每次 push 與 pull request 時建置外掛，
並把 zip 存成 workflow artifact。推送 `v*` tag 時會再建立 GitHub Release 並附上 zip：

1. 修改 `build.gradle.kts` 的 `version`（例如 `0.2.0`），commit 並 push。
2. 打 tag 並推送，tag 必須是 `v` 加上版本號，不一致時發佈會失敗：
   ```powershell
   git tag -a v0.2.0 -m "Agent Browser 0.2.0"; git push origin v0.2.0
   ```

Release 說明由 [`.github/release-notes.md`](.github/release-notes.md) 的安裝步驟，加上 GitHub 自動產生的變更清單組成。
CI 上沒有本機的 IntelliJ，會改為下載 `gradle.properties` 中 `platformVersion` 指定的版本來建置。

### 發佈到 JetBrains Marketplace

GitHub Release 建立後，`marketplace` job 會執行 `./gradlew publishPlugin`，把簽章後的外掛上傳到 JetBrains Marketplace。
沒有設定 `PUBLISH_TOKEN` secret 時會跳過這一步，所以不影響只發 GitHub Release 的流程。

一次性設定：

1. 第一個版本要手動上傳：登入 [plugins.jetbrains.com](https://plugins.jetbrains.com)，按 **Upload plugin** 上傳 zip，
   等審核通過。之後的版本才能用 `publishPlugin` 更新。
2. 在 Marketplace 個人頁的 **My Tokens** 建立 token。
3. 產生簽章用的私鑰與憑證（在 Git Bash 執行；私鑰密碼自訂）：
   ```bash
   openssl genpkey -aes-256-cbc -algorithm RSA -out private.pem -pkeyopt rsa_keygen_bits:4096
   openssl req -key private.pem -new -x509 -days 3650 -subj "//CN=Agent Browser" -config /dev/null -out chain.crt
   ```
   （`-config /dev/null` 是因為 Git Bash 內建 openssl 的預設設定會讓這一步失敗；`//CN` 避免 Git Bash 把它當成路徑。）
4. 在 GitHub repo 的 **Settings → Secrets and variables → Actions** 新增：
   | Secret | 內容 |
   |---|---|
   | `PUBLISH_TOKEN` | 第 2 步的 token |
   | `CERTIFICATE_CHAIN` | `chain.crt` 的完整內容 |
   | `PRIVATE_KEY` | `private.pem` 的完整內容 |
   | `PRIVATE_KEY_PASSWORD` | 私鑰密碼 |

   私鑰不要 commit 進 repo，另外妥善保存。

在本機簽章或發佈時，把同名的環境變數設好再執行 `./gradlew signPlugin` 或 `./gradlew publishPlugin` 即可；
設定 `PUBLISH_CHANNEL=eap` 可以發佈到預覽頻道。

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

外掛會把它安裝到 `~/.claude/skills/agent-browser/SKILL.md`（有設 `CLAUDE_CONFIG_DIR` 時改用該目錄）。
如果你改過那份檔案，更新前會先備份成 `SKILL.md.bak`。

就算沒裝 skill，工具描述（`browser_navigate`）裡也有精簡版的驗證流程。

手動安裝給所有專案用：

```powershell
New-Item -ItemType Directory -Force "$HOME\.claude\skills\agent-browser" | Out-Null; Copy-Item skills\agent-browser\SKILL.md "$HOME\.claude\skills\agent-browser\"
```

或只給某個前端專案用：複製到該專案的 `.claude/skills/agent-browser/SKILL.md` 並一起 commit。
其他 agent（如 Codex）可在專案的 `AGENTS.md` 加一段指向這份流程的說明。

## 手動試玩

`demo/index.html` 是測試頁：表單、下拉選單、勾選框、會丟錯的按鈕、會失敗的請求。
在 Agent Browser 網址列輸入 `file:///.../demo/index.html`，或請 agent 打開它。

## 授權

以 [MIT License](LICENSE) 授權。

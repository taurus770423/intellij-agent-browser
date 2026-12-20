在 IntelliJ 裡內嵌 Chromium（JCEF）瀏覽器，讓 Claude Code 等 coding agent 透過 IDE 內建的 MCP Server 操作它，驗證前端開發成果。

## 需求
- IntelliJ IDEA 2026.3（build 263）以上
- Claude Code CLI（或其他能連 MCP 的 agent）

## 安裝
1. 下載下方的 `agent-browser-{{VERSION}}.zip`（**不要解壓縮**），或：
   ```powershell
   gh release download {{TAG}} --repo taurus770423/intellij-agent-browser --pattern "agent-browser-*.zip"
   ```
2. IntelliJ → **Settings → Plugins → ⚙ → Install Plugin from Disk…** 選這個 zip，然後用 **File → Exit** 完整重啟 IDE
3. **Settings → Tools → MCP Server**：勾選 **Enable MCP Server**，並對 Claude Code 按 **Auto-Configure**
4. 在 IntelliJ 終端機開新的 `claude`，用 `/mcp` 確認有 `browser_navigate` 等工具
5. （建議）安裝 skill：開專案時外掛會詢問，或到 **Settings → Tools → Agent Browser** 按 **Install Skill**；也可以手動安裝：
   ```powershell
   New-Item -ItemType Directory -Force "$HOME\.claude\skills\agent-browser" | Out-Null; Invoke-WebRequest "https://raw.githubusercontent.com/taurus770423/intellij-agent-browser/{{TAG}}/skills/agent-browser/SKILL.md" -OutFile "$HOME\.claude\skills\agent-browser\SKILL.md"
   ```

詳細說明與疑難排解見 [README](https://github.com/taurus770423/intellij-agent-browser/blob/{{TAG}}/README.md#安裝從-release-下載)。

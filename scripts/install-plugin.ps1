<#
.SYNOPSIS
  Installs (or replaces) the Agent Browser plugin in a locally installed IntelliJ IDEA.

.DESCRIPTION
  IntelliJ locks plugin jars while it runs, so close the IDE first (File > Exit) and run this from a
  terminal outside IntelliJ. The script replaces the plugin folder with the one from the built zip.

.EXAMPLE
  .\scripts\install-plugin.ps1
  .\scripts\install-plugin.ps1 -PluginsDir "$env:APPDATA\JetBrains\IntelliJIdea2026.3\plugins"
#>
param(
    # Defaults to the newest zip in build/distributions.
    [string]$Zip,
    [string]$PluginsDir
)

$ErrorActionPreference = 'Stop'

if (Get-Process idea64 -ErrorAction SilentlyContinue) {
    throw 'IntelliJ IDEA is still running. Close it with File > Exit, then run this script again.'
}

if (-not $Zip) {
    $Zip = Get-ChildItem (Join-Path $PSScriptRoot '..\build\distributions') -Filter 'agent-browser-*.zip' -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1 -ExpandProperty FullName
}

if (-not $Zip -or -not (Test-Path $Zip)) {
    throw "Plugin zip not found: $Zip. Build it first with .\gradlew.bat buildPlugin"
}

if (-not $PluginsDir) {
    $config = Get-ChildItem (Join-Path $env:APPDATA 'JetBrains') -Directory -Filter 'IntelliJIdea*' |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $config) { throw 'No IntelliJ IDEA configuration found under %APPDATA%\JetBrains. Pass -PluginsDir.' }
    $PluginsDir = Join-Path $config.FullName 'plugins'
}

New-Item -ItemType Directory -Force $PluginsDir | Out-Null
$target = Join-Path $PluginsDir 'agent-browser'

if (Test-Path $target) {
    Write-Host "Removing old plugin: $target"
    Remove-Item -Recurse -Force $target
}

Write-Host "Installing $Zip into $PluginsDir"
Expand-Archive -Path $Zip -DestinationPath $PluginsDir -Force
Write-Host 'Done. Start IntelliJ IDEA to load the new plugin.'

# Copy the freshly built mod jar into your local Minecraft mods folder.
# Removes any older authority-domain-*.jar first, so a version bump never leaves two copies
# (two jars with the same mod id make Fabric refuse to start).
#
# Usage (after .\gradlew.bat build):
#   .\tools\deploy.ps1
#   .\tools\deploy.ps1 -ModsDir "D:\Other\.minecraft\mods"

param(
    [string]$ModsDir = "$env:APPDATA\.minecraft\mods"
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

$version = (Get-Content "$root\gradle.properties" | Where-Object { $_ -match '^mod_version=' }) -replace '^mod_version=', ''
$jar = "$root\build\libs\authority-domain-$version.jar"
if (-not (Test-Path $jar)) {
    throw "No jar at $jar. Run .\gradlew.bat build first."
}
if (-not (Test-Path $ModsDir)) {
    throw "Mods folder not found: $ModsDir"
}

# Only top-level jars: subfolders (like a backup folder) are not loaded by Fabric.
$old = Get-ChildItem -Path $ModsDir -Filter 'authority-domain-*.jar' -File
foreach ($f in $old) {
    try {
        Remove-Item -LiteralPath $f.FullName -Force
    } catch {
        throw "Could not remove $($f.Name). Close Minecraft and try again."
    }
    Write-Host "Removed $($f.Name)"
}

Copy-Item -LiteralPath $jar -Destination $ModsDir
$src = (Get-FileHash $jar).Hash
$dst = (Get-FileHash (Join-Path $ModsDir (Split-Path $jar -Leaf))).Hash
if ($src -ne $dst) {
    throw "Copied jar does not match the build output."
}
Write-Host "Deployed authority-domain-$version.jar to $ModsDir"

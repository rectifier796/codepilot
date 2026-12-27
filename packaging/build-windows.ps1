param(
    [switch]$SkipMaven
)

$ErrorActionPreference = "Stop"

$Root = Resolve-Path (Join-Path $PSScriptRoot "..")
$DistDir = Join-Path $Root "dist"
$StagingDir = Join-Path $DistDir "staging"
$SeaDir = Join-Path $DistDir "sea-tmp"
$OutAppDir = Join-Path $DistDir "CodePilot"
$ZipPath = Join-Path $DistDir "CodePilot-windows-x64.zip"

function Find-JPackage {
    if ($env:JAVA_HOME) {
        $candidate = Join-Path $env:JAVA_HOME "bin\jpackage.exe"
        if (Test-Path -LiteralPath $candidate) { return $candidate }
    }
    $cmd = Get-Command jpackage.exe -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $found = Get-ChildItem "C:\Program Files\Java" -Recurse -Filter "jpackage.exe" -ErrorAction SilentlyContinue |
        Sort-Object FullName -Descending | Select-Object -First 1
    if ($found) { return $found.FullName }
    throw "jpackage.exe not found. Install JDK 21+ or set JAVA_HOME."
}

$JPackage = Find-JPackage
Write-Host "Using jpackage: $JPackage" -ForegroundColor Cyan

# 1. Clean output folders
if (Test-Path $OutAppDir) { Remove-Item -Recurse -Force $OutAppDir }
if (Test-Path $StagingDir) { Remove-Item -Recurse -Force $StagingDir }
if (Test-Path $SeaDir) { Remove-Item -Recurse -Force $SeaDir }
if (Test-Path $ZipPath) { Remove-Item -Force $ZipPath }
New-Item -ItemType Directory -Force -Path $OutAppDir, $StagingDir, $SeaDir | Out-Null

# 2. Build Spring Boot Fat JAR
if (-not $SkipMaven) {
    Write-Host "`n[1/5] Building Spring Boot JAR..." -ForegroundColor Cyan
    Push-Location $Root
    try {
        & (Join-Path $Root "mvnw.cmd") package -DskipTests
        if ($LASTEXITCODE -ne 0) { throw "Maven package failed." }
    } finally {
        Pop-Location
    }
}

$BuiltJar = Get-ChildItem (Join-Path $Root "target") -Filter "CodePilot-*.jar" |
    Where-Object { $_.Name -notlike "*original*" } | Select-Object -First 1
if (-not $BuiltJar) { throw "Built CodePilot JAR not found in target/." }

$SafeJar = Join-Path $StagingDir "CodePilot.jar"
Copy-Item -LiteralPath $BuiltJar.FullName -Destination $SafeJar -Force

# 3. CRITICAL SECURITY STEP: strip application-local.properties so ZERO personal secrets enter the bundle
Write-Host "`n[2/5] Stripping any local secret properties from packaged JAR..." -ForegroundColor Cyan
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($SafeJar, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $toRemove = @($zip.Entries | Where-Object {
        $_.FullName -match 'application-local\.properties$' -or $_.FullName -match '\.local\.properties$' -or $_.FullName -match '\.pem$'
    })
    foreach ($entry in $toRemove) {
        Write-Host "  Removed: $($entry.FullName)" -ForegroundColor Yellow
        $entry.Delete()
    }
} finally {
    $zip.Dispose()
}

# Verify zero secret files remain
$verifyZip = [System.IO.Compression.ZipFile]::OpenRead($SafeJar)
try {
    $leaked = @($verifyZip.Entries | Where-Object {
        $_.FullName -match 'application-local\.properties$' -or $_.FullName -match '\.local\.properties$' -or $_.FullName -match '\.pem$'
    })
    if ($leaked.Count -gt 0) {
        throw "ABORT: Local secret file still present in packaged JAR!"
    }
} finally {
    $verifyZip.Dispose()
}
Write-Host "  Verified: JAR contains zero local secret files." -ForegroundColor Green

# 4. Build standalone backend with bundled JRE via jpackage
Write-Host "`n[3/5] Packaging standalone backend with bundled Java runtime (jpackage)..." -ForegroundColor Cyan
$ServerOut = Join-Path $DistDir "server-out"
if (Test-Path $ServerOut) { Remove-Item -Recurse -Force $ServerOut }
& $JPackage `
    --type app-image `
    --name CodePilotServer `
    --app-version 0.1.0 `
    --vendor CodePilot `
    --input $StagingDir `
    --main-jar CodePilot.jar `
    --main-class org.springframework.boot.loader.launch.JarLauncher `
    --java-options "-Dfile.encoding=UTF-8" `
    --dest $ServerOut
if ($LASTEXITCODE -ne 0) { throw "jpackage failed." }

Move-Item -Path (Join-Path $ServerOut "CodePilotServer") -Destination (Join-Path $OutAppDir "server")
Remove-Item -Recurse -Force $ServerOut

# 5. Build standalone codepilot.exe via Node 24 Single Executable Application (SEA)
Write-Host "`n[4/5] Building standalone codepilot.exe (Node SEA)..." -ForegroundColor Cyan
$CliSrc = Get-Content -LiteralPath (Join-Path $Root "cli\bin\codepilot.js") -Raw -Encoding UTF8
$CjsSrc = $CliSrc `
    -replace '#!/usr/bin/env node\r?\n', '' `
    -replace "import \{ spawn \} from 'node:child_process';", "const { spawn } = require('node:child_process');" `
    -replace "import crypto from 'node:crypto';", "const crypto = require('node:crypto');" `
    -replace "import fs from 'node:fs';", "const fs = require('node:fs');" `
    -replace "import os from 'node:os';", "const os = require('node:os');" `
    -replace "import path from 'node:path';", "const path = require('node:path');" `
    -replace "import readline from 'node:readline/promises';", "const readline = require('node:readline/promises');" `
    -replace "import \{ fileURLToPath \} from 'node:url';", "" `
    -replace "const __filename = fileURLToPath\(import\.meta\.url\);", "" `
    -replace "const __dirname = path\.dirname\(__filename\);", "" `
    -replace "__dirname", "path.dirname(process.execPath)"

$CjsPath = Join-Path $SeaDir "codepilot.cjs"
[System.IO.File]::WriteAllText($CjsPath, $CjsSrc, [System.Text.UTF8Encoding]::new($false))

$SeaConfigPath = Join-Path $SeaDir "sea-config.json"
$SeaBlobPath = Join-Path $SeaDir "sea-prep.blob"
$SeaConfig = @{
    main = $CjsPath
    output = $SeaBlobPath
    disableExperimentalSEAWarning = $true
} | ConvertTo-Json
[System.IO.File]::WriteAllText($SeaConfigPath, $SeaConfig, [System.Text.UTF8Encoding]::new($false))

node --experimental-sea-config $SeaConfigPath
if ($LASTEXITCODE -ne 0) { throw "Failed to generate Node SEA blob." }

$NodeExe = (Get-Command node.exe).Source
$CliExe = Join-Path $OutAppDir "codepilot.exe"
Copy-Item -LiteralPath $NodeExe -Destination $CliExe -Force

# Inject SEA blob using postject (removes Authenticode signature warning automatically via --overwrite)
npx --yes postject $CliExe NODE_SEA_BLOB $SeaBlobPath --sentinel-fuse NODE_SEA_FUSE_fce680ab2cc467b6e072b8b5df1996b2 --overwrite
if ($LASTEXITCODE -ne 0) { throw "postject failed while creating codepilot.exe." }

# Copy helper installer & usage guide
Copy-Item -LiteralPath (Join-Path $PSScriptRoot "install.bat") -Destination (Join-Path $OutAppDir "install.bat")
Copy-Item -LiteralPath (Join-Path $PSScriptRoot "USAGE.txt") -Destination (Join-Path $OutAppDir "USAGE.txt")

# Clean temp staging folders
Remove-Item -Recurse -Force $StagingDir, $SeaDir

# 6. Create distributable ZIP archive
Write-Host "`n[5/5] Creating distributable ZIP archive..." -ForegroundColor Cyan
Compress-Archive -Path (Join-Path $OutAppDir "*") -DestinationPath $ZipPath -CompressionLevel Optimal

$ZipSizeMb = [math]::Round((Get-Item $ZipPath).Length / 1MB, 1)
Write-Host "`nDONE!" -ForegroundColor Green
Write-Host "  Folder: $OutAppDir"
Write-Host "  ZIP:    $ZipPath ($ZipSizeMb MB)"
Write-Host "  Share $ZipPath — users need ONLY Git and their own OpenAI API key (no Java, no Node.js)!"

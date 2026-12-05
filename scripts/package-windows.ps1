param(
    [Parameter(Mandatory = $true)][string]$BackendUrl,
    [string]$Version = "0.1.0",
    [string]$OutputDir = "",
    [string]$FfmpegPath = "",
    [switch]$Development
)

$ErrorActionPreference = "Stop"
$Root = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
if (-not $OutputDir) { $OutputDir = Join-Path $Root "dist\windows" }
$OutputDir = [System.IO.Path]::GetFullPath($OutputDir)

if (-not $Development -and -not $BackendUrl.StartsWith("wss://", [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "Release Windows packages require a wss:// backend URL. Use -Development only for local ws:// builds."
}

$Gradle = Get-Command gradle -ErrorAction SilentlyContinue
$GradleExe = $null
if ($Gradle) {
    $GradleExe = @($Gradle.Source)
} elseif (Test-Path (Join-Path $Root "gradlew.bat")) {
    $GradleExe = @("cmd.exe", "/c", (Join-Path $Root "gradlew.bat"))
} else {
    throw "Gradle is required. Install/use Gradle 9.6+ or keep gradlew.bat in the repo root."
}
$JPackage = Get-Command jpackage -ErrorAction SilentlyContinue
if (-not $JPackage) { throw "jpackage is required (JDK 17+)." }

Push-Location $Root
try {
    # Диапазон вида 1..0 в PowerShell спускается вниз (индексы 1, 0), поэтому при одиночном
    # элементе ($Gradle с PATH, без cmd.exe /c) скрипт передавал gradle-у его же путь как
    # задачу: "Cannot locate tasks that match '...gradle.bat' as project 'I' not found".
    $GradleForward = @()
    if ($GradleExe.Length -gt 1) { $GradleForward = @($GradleExe[1..($GradleExe.Length - 1)]) }
    & $GradleExe[0] @($GradleForward + @(":desktop:fatJar"))
    if ($LASTEXITCODE -ne 0) { throw "Gradle desktop fatJar failed." }

    $Jar = Get-ChildItem (Join-Path $Root "desktop\build\libs") -Filter "pupu-watch-desktop-*-all.jar" | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $Jar) { throw "Desktop fat JAR not found." }

    $Work = Join-Path $Root "build\windows-package"
    for ($i = 0; $i -lt 5; $i++) {
        Remove-Item $Work -Recurse -Force -ErrorAction SilentlyContinue
        if (-not (Test-Path $Work)) { break }
        Start-Sleep -Milliseconds 500
    }
    New-Item -ItemType Directory -Path $Work, $OutputDir -Force | Out-Null
    $Input = Join-Path $Work "input"
    New-Item -ItemType Directory -Path $Input -Force | Out-Null
    Copy-Item $Jar.FullName (Join-Path $Input "pupu-watch.jar")

    # «Запустил и пользуйся» (как Rave): транскодер едет ВНУТРИ пакета — на чужой машине
    # ничего не ставится (без ffmpeg реле отвечает 501, и RuTube/VK/YouTube не играют).
    # Файл кладётся в --input → jpackage кладёт его в app/ рядом с pupu-watch.jar, а
    # WebmTranscoder ищет его именно рядом с джаром/лаунчером до PATH.
    $Ffmpeg = @(
        $FfmpegPath
        $env:PUPU_FFMPEG
        (Join-Path $Root "packaging\windows\ffmpeg\ffmpeg.exe")
        (Get-Command ffmpeg -ErrorAction SilentlyContinue | ForEach-Object { $_.Source })
    ) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
    if (-not $Ffmpeg) {
        throw "ffmpeg.exe not found. Unpack it from https://github.com/BtbN/FFmpeg-Builds/releases/latest/download/ffmpeg-master-latest-win64-lgpl.zip into packaging\windows\ffmpeg\ffmpeg.exe (or pass -FfmpegPath / set PUPU_FFMPEG)."
    }
    Copy-Item $Ffmpeg (Join-Path $Input "ffmpeg.exe") -Force
    Write-Host "FFMPEG_BUNDLED: $Ffmpeg ($([Math]::Round((Get-Item $Ffmpeg).Length / 1MB, 1)) MB)"

    # --add-exports: JOGL renders the §122 site browser off-screen and reflectively reaches
    # into sun.awt; JDK 16+ refuses that without an explicit export (the page never paints).
    $JvmBackend = "-Dpupu.backend.url=$BackendUrl --add-exports=java.desktop/sun.awt=ALL-UNNAMED"

    $InstalledDest = Join-Path $Work "installed"
    New-Item -ItemType Directory -Path $InstalledDest -Force | Out-Null
    $InstalledApp = Join-Path $InstalledDest "PupuWatch"
    if (Test-Path $InstalledApp) { Remove-Item $InstalledApp -Recurse -Force -ErrorAction SilentlyContinue }
    & jpackage --type app-image --name "PupuWatch" --dest $InstalledDest --input $Input `
        --main-jar "pupu-watch.jar" --main-class "app.pupu.watch.desktop.MainKt" `
        --app-version $Version --vendor "Pupu Watch" --java-options $JvmBackend
    if ($LASTEXITCODE -ne 0) { throw "jpackage installed app-image failed." }

    $PortableDest = Join-Path $Work "portable"
    New-Item -ItemType Directory -Path $PortableDest -Force | Out-Null
    $PortableApp = Join-Path $PortableDest "PupuWatch"
    if (Test-Path $PortableApp) { Remove-Item $PortableApp -Recurse -Force -ErrorAction SilentlyContinue }
    & jpackage --type app-image --name "PupuWatch" --dest $PortableDest --input $Input `
        --main-jar "pupu-watch.jar" --main-class "app.pupu.watch.desktop.MainKt" `
        --app-version $Version --vendor "Pupu Watch" --java-options $JvmBackend --arguments "--portable"
    if ($LASTEXITCODE -ne 0) { throw "jpackage portable app-image failed." }

    $PortableRoot = Join-Path $PortableDest "PupuWatch"
    New-Item -ItemType File -Path (Join-Path $PortableRoot "pupu-portable.marker") -Force | Out-Null
    @"
Pupu Watch Portable

Запускайте PupuWatch.exe из этой папки.
Профиль, настройки и локальная installation identity хранятся в подпапке data рядом с программой.
Перемещение всей папки переносит portable-установку вместе с её локальными данными.
"@ | Set-Content -Encoding UTF8 (Join-Path $PortableRoot "PORTABLE.txt")

    $PortableZip = Join-Path $OutputDir "PupuWatch-$Version-Portable.zip"
    Remove-Item $PortableZip -Force -ErrorAction SilentlyContinue
    Compress-Archive -Path (Join-Path $PortableRoot "*") -DestinationPath $PortableZip -CompressionLevel Optimal

    $Iscc = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    if (-not $Iscc) {
        $Candidates = @(
            "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe",
            "$env:ProgramFiles\Inno Setup 6\ISCC.exe",
            "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe"
        )
        $Iscc = $null
        foreach ($candidate in $Candidates) {
            if ($candidate -and (Test-Path $candidate)) { $Iscc = (Get-Item $candidate); break }
        }
    }
    if (-not $Iscc) { throw "Inno Setup 6 (ISCC.exe) is required to build the installer." }

    $Iss = Join-Path $Root "packaging\windows\PupuWatch.iss"
    $AppImage = Join-Path $InstalledDest "PupuWatch"
    $IsccExe = if ($Iscc.PSObject.Properties['FullName']) { $Iscc.FullName } else { $Iscc.Definition }
    $isccProc = Start-Process -FilePath $IsccExe -ArgumentList "/DAppVersion=$Version", "/DAppImageDir=$AppImage", "/DOutputDir=$OutputDir", $Iss -NoNewWindow -Wait -PassThru
    if ($isccProc.ExitCode -ne 0) { throw "Inno Setup build failed." }

    Write-Host "WINDOWS_PACKAGE_OK"
    Write-Host "Portable: $PortableZip"
    Write-Host "Installer: $(Join-Path $OutputDir "PupuWatch-$Version-Setup.exe")"
}
finally {
    Pop-Location
}

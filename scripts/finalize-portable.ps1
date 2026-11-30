$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"
$PortableRoot = "I:\pr\opencode\pupu-watch\pupu-watch\build\windows-package\portable\PupuWatch"
New-Item -ItemType File -Path (Join-Path $PortableRoot "pupu-portable.marker") -Force | Out-Null
$lines = @("", "Pupu Watch Portable", "", "Run PupuWatch.exe from this folder.", "Profile and local installation identity are stored in the data subfolder next to the program.")
$content = ($lines -join "`r`n") + "`r`n"
Set-Content -Encoding UTF8 -Path (Join-Path $PortableRoot "PORTABLE.txt") -Value $content
$OutputDir = "I:\pr\opencode\pupu-watch\pupu-watch\dist\windows"
New-Item -ItemType Directory -Path $OutputDir -Force | Out-Null
$PortableZip = Join-Path $OutputDir "PupuWatch-0.1.0-Portable.zip"
Remove-Item $PortableZip -Force -ErrorAction SilentlyContinue
Compress-Archive -Path (Join-Path $PortableRoot "*") -DestinationPath $PortableZip -CompressionLevel Optimal
Get-Item $PortableZip | Select-Object Name, Length


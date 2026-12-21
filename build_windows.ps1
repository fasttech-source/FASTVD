$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
$tools = Join-Path $PSScriptRoot "windows\tools"
$temp = Join-Path ([System.IO.Path]::GetTempPath()) ("fast-build-" + [guid]::NewGuid())
New-Item -ItemType Directory -Force -Path $tools, $temp | Out-Null
try {
    if (!(Test-Path "$tools\yt-dlp.exe")) {
        Invoke-WebRequest "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe" -OutFile "$temp\yt-dlp.exe"
        Move-Item "$temp\yt-dlp.exe" "$tools\yt-dlp.exe"
    }
    if (!(Test-Path "$tools\deno.exe")) {
        Invoke-WebRequest "https://github.com/denoland/deno/releases/latest/download/deno-x86_64-pc-windows-msvc.zip" -OutFile "$temp\deno.zip"
        Expand-Archive "$temp\deno.zip" "$temp\deno"
        Copy-Item "$temp\deno\deno.exe" $tools
    }
    if (!(Test-Path "$tools\ffmpeg.exe") -or !(Test-Path "$tools\ffprobe.exe")) {
        Invoke-WebRequest "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip" -OutFile "$temp\ffmpeg.zip"
        Expand-Archive "$temp\ffmpeg.zip" "$temp\ffmpeg"
        $ffmpeg = Get-ChildItem "$temp\ffmpeg" -Directory | Select-Object -First 1
        Copy-Item "$($ffmpeg.FullName)\bin\ffmpeg.exe", "$($ffmpeg.FullName)\bin\ffprobe.exe" $tools
        Copy-Item "$($ffmpeg.FullName)\LICENSE" "$tools\FFmpeg-LICENSE.txt"
    }
    npm ci
    if ($LASTEXITCODE -ne 0) { throw "npm ci failed." }
    npm run package:windows
    if ($LASTEXITCODE -ne 0) { throw "Windows packaging failed." }
    $nsis = Get-Command makensis.exe -ErrorAction SilentlyContinue
    $nsisPath = if ($nsis) { $nsis.Source } else { "${env:ProgramFiles(x86)}\NSIS\makensis.exe" }
    if (!(Test-Path $nsisPath)) { throw "Install NSIS 3 to build the setup executable." }
    & $nsisPath "windows\installer.nsi"
    if ($LASTEXITCODE -ne 0) { throw "Installer compilation failed." }
} finally {
    Remove-Item -Recurse -Force $temp
}

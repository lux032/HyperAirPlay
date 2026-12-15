$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Split-Path -Parent $root
$sdkDir = $env:ANDROID_SDK_ROOT
if (-not $sdkDir) { $sdkDir = $env:ANDROID_HOME }
if (-not $sdkDir) {
    $localProps = Join-Path $repoRoot "local.properties"
    if (Test-Path $localProps) {
        $line = Get-Content $localProps | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1
        if ($line) {
            $sdkDir = ($line -replace '^sdk\.dir=', '').Replace('\:', ':').Replace('\\', '\')
        }
    }
}
if (-not $sdkDir) { $sdkDir = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
$ndkDir = Join-Path $sdkDir "ndk\26.1.10909125"
$cmakeExe = Join-Path $sdkDir "cmake\3.22.1\bin\cmake.exe"
$ninjaExe = Join-Path $sdkDir "cmake\3.22.1\bin\ninja.exe"
$toolchain = Join-Path $ndkDir "build\cmake\android.toolchain.cmake"

$buildDir = Join-Path $root "build\arm64-v8a"
$stageDir = Join-Path $root "build\stage"
$outZip = Join-Path $root "build\hyperairplay-zygisk-avsync.zip"

New-Item -ItemType Directory -Force -Path $buildDir | Out-Null

& $cmakeExe -S $root -B $buildDir `
    -G Ninja `
    "-DCMAKE_MAKE_PROGRAM=$ninjaExe" `
    "-DCMAKE_TOOLCHAIN_FILE=$toolchain" `
    -DANDROID_ABI=arm64-v8a `
    -DANDROID_PLATFORM=android-31 `
    -DCMAKE_BUILD_TYPE=Release

& $cmakeExe --build $buildDir --target hyperairplay_avsync

if (Test-Path $stageDir) { Remove-Item -Recurse -Force $stageDir }
New-Item -ItemType Directory -Force -Path (Join-Path $stageDir "zygisk") | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $stageDir "META-INF\com\google\android") | Out-Null
Copy-Item (Join-Path $root "module\module.prop") (Join-Path $stageDir "module.prop")
Copy-Item (Join-Path $root "module\customize.sh") (Join-Path $stageDir "customize.sh")
Copy-Item (Join-Path $buildDir "libhyperairplay_avsync.so") (Join-Path $stageDir "zygisk\arm64-v8a.so")

# Standard Magisk / KernelSU flashable installer stub
$updateBinary = @"
#!/sbin/sh
umask 022
ui_print() { echo "`$1"; }
OUTFD=`$2
ZIPFILE=`$3
mount /data 2>/dev/null
[ -f /data/adb/magisk/util_functions.sh ] && . /data/adb/magisk/util_functions.sh && install_module && exit 0
exit 1
"@
[System.IO.File]::WriteAllText((Join-Path $stageDir "META-INF\com\google\android\update-binary"), $updateBinary.Replace("`r`n", "`n"))
[System.IO.File]::WriteAllText((Join-Path $stageDir "META-INF\com\google\android\updater-script"), "#MAGISK`n")

if (Test-Path $outZip) { Remove-Item -Force $outZip }
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($outZip, [System.IO.Compression.ZipArchiveMode]::Create)
try {
    $stageRoot = (Resolve-Path $stageDir).Path.TrimEnd('\') + '\'
    Get-ChildItem -Path $stageDir -Recurse -File | ForEach-Object {
        $rel = $_.FullName.Substring($stageRoot.Length).Replace('\', '/')
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $_.FullName, $rel, [System.IO.Compression.CompressionLevel]::Optimal
        ) | Out-Null
    }
} finally {
    $zip.Dispose()
}
Write-Host "Built POSIX-slash Zygisk module ZIP: $outZip"

# Offline build with plain SDK tools (no Gradle, no downloads): aapt2 -> javac -> unit tests -> d8 -> zipalign -> apksigner.
# Output: BatteryX.apk next to this script, signed with the release key in signing\ (see signing\README.md).
# An update installs over the app on the phone only when it is signed with the same key as the installed version.
param(
    [string]$Out = "$env:TEMP\bxb",
    [string]$BuildTools = "36.0.0",
    [string]$Platform = "android-35",
    [string]$KeyStore = "$PSScriptRoot\signing\batteryx-release.jks",
    [string]$KeyAlias = "batteryx",
    # One line, the store and key password. Kept out of this script and out of version control.
    [string]$PasswordFile = "$PSScriptRoot\signing\keystore-password.txt",
    # Debuggable builds allow `adb shell run-as com.batteryx` for diagnostics; output BatteryX-debug.apk.
    [switch]$Debuggable,
    [switch]$SkipTests
)
# Native tools write notes to stderr; Windows PowerShell treats that as an error under 'Stop'.
# Failures are detected through exit codes in Check instead.
$ErrorActionPreference = 'Continue'

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
$bt = "$sdk\build-tools\$BuildTools"
$androidJar = "$sdk\platforms\$Platform\android.jar"
foreach ($p in $bt, $androidJar) { if (-not (Test-Path $p)) { throw "Android SDK part missing: $p" } }
if (-not (Test-Path $KeyStore)) { throw "Signing key not found: $KeyStore. Use the keystore the installed app was signed with." }
if (-not (Test-Path $PasswordFile)) { throw "Keystore password file not found: $PasswordFile" }
# JAVA_HOME, Android Studio's bundled JBR, a portable JDK under tools\ or %LOCALAPPDATA%\Programs, else any installed
# JDK; jvm.cfg marks a usable one. tools\jdk is a 50 MB runtime holding only what this build uses, made from Microsoft
# OpenJDK 21 (any full JDK 21 works in its place):
#   jlink --module-path <jdk>\jmods --add-modules java.base,java.logging,java.sql,jdk.management,jdk.unsupported,
#     jdk.compiler,jdk.jartool,jdk.localedata,jdk.charsets --include-locales=en,tr --strip-debug --no-header-files
#     --no-man-pages --compress=zip-6 --output tools\jdk
$jdk = @($env:JAVA_HOME, "C:\Program Files\Android\Android Studio\jbr") +
    @(Get-ChildItem "$PSScriptRoot\tools", "$env:LOCALAPPDATA\Programs", "C:\Program Files\Microsoft", "C:\Program Files\Java",
        "C:\Program Files\Eclipse Adoptium" -Directory -ErrorAction SilentlyContinue | ForEach-Object FullName) |
    Where-Object { $_ } |
    Where-Object { Test-Path "$_\lib\jvm.cfg" -PathType Leaf -ErrorAction SilentlyContinue } |
    Where-Object { Test-Path "$_\bin\javac.exe" -PathType Leaf } | Select-Object -First 1
if (-not $jdk) { throw "No JDK found: install one (winget install Microsoft.OpenJDK.21) or Android Studio" }
$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"
$main = "$root\app\src\main"

function Check($what) { if ($LASTEXITCODE -ne 0) { throw "$what failed (exit $LASTEXITCODE)" } }

# The package and the version live in the manifest, the one source of truth.
$manifest = Get-Content "$main\AndroidManifest.xml" -Raw
$versionCode = [regex]::Match($manifest, 'android:versionCode="(\d+)"').Groups[1].Value
$versionName = [regex]::Match($manifest, 'android:versionName="([^"]+)"').Groups[1].Value
if (-not $versionCode -or -not $versionName) { throw "android:versionCode/versionName not found in AndroidManifest.xml" }

if (Test-Path $Out) { Remove-Item -Recurse -Force $Out }
New-Item -ItemType Directory -Force "$Out\gen", "$Out\classes", "$Out\dex", "$Out\test" | Out-Null

try {
    & "$bt\aapt2.exe" compile --dir "$main\res" -o "$Out\res.zip"; Check "aapt2 compile"
    $linkArgs = @("-I", $androidJar, "--manifest", "$main\AndroidManifest.xml", "--java", "$Out\gen",
        "--min-sdk-version", "26", "--target-sdk-version", "35")
    if ($Debuggable) { $linkArgs += "--debug-mode" }
    & "$bt\aapt2.exe" link @linkArgs -o "$Out\base.apk" "$Out\res.zip"; Check "aapt2 link"
    $apkName = if ($Debuggable) { "BatteryX-debug.apk" } else { "BatteryX.apk" }

    $sources = @(Get-ChildItem -Recurse "$main\java", "$Out\gen" -Filter *.java | ForEach-Object FullName)
    & "$jdk\bin\javac.exe" -source 8 -target 8 -bootclasspath $androidJar -encoding UTF-8 -Xlint:-options `
        -d "$Out\classes" $sources; Check "javac"

    # Unit tests on the desktop JVM, against android.jar's stubs (only plain-Java logic is tested).
    if (-not $SkipTests) {
        $junit = @(Get-ChildItem "$PSScriptRoot\tools", "C:\Program Files\Android\Android Studio\lib", "$env:USERPROFILE\.gradle\caches", "$env:USERPROFILE\.m2" `
            -Recurse -Include "junit-4*.jar", "junit4.jar" -ErrorAction SilentlyContinue | Select-Object -First 1 | ForEach-Object FullName)
        $hamcrest = @(Get-ChildItem "$PSScriptRoot\tools", "C:\Program Files\Android\Android Studio\lib", "$env:USERPROFILE\.gradle\caches", "$env:USERPROFILE\.m2" `
            -Recurse -Include "hamcrest-core-*.jar", "hamcrest-*.jar" -ErrorAction SilentlyContinue | Select-Object -First 1 | ForEach-Object FullName)
        if ($junit -and $hamcrest) {
            $cp = "$Out\classes;$androidJar;$($junit[0]);$($hamcrest[0])"
            $tests = @(Get-ChildItem -Recurse "$root\app\src\test\java" -Filter *.java)
            & "$jdk\bin\javac.exe" -source 8 -target 8 -encoding UTF-8 -Xlint:-options -cp $cp -d "$Out\test" `
                ($tests | ForEach-Object FullName); Check "javac (tests)"
            $classes = $tests | ForEach-Object { "com.batteryx." + $_.BaseName }
            & "$jdk\bin\java.exe" -cp "$Out\test;$cp" org.junit.runner.JUnitCore @classes; Check "unit tests"
        } else {
            Write-Warning "JUnit 4 and Hamcrest jars not found; unit tests skipped (use -SkipTests to silence)."
        }
    }

    # d8.bat runs through cmd.exe, whose 8,191-character command line can't hold every .class path; hand it one jar.
    & "$jdk\bin\jar.exe" cf "$Out\classes.jar" -C "$Out\classes" .; Check "jar"
    & "$bt\d8.bat" --release --min-api 26 --lib $androidJar --output "$Out\dex" "$Out\classes.jar"; Check "d8"

    Copy-Item "$Out\base.apk" "$Out\unaligned.apk"
    Push-Location "$Out\dex"
    try { & "$bt\aapt.exe" add "$Out\unaligned.apk" classes.dex | Out-Null; Check "aapt add" } finally { Pop-Location }

    & "$bt\zipalign.exe" -p -f 4 "$Out\unaligned.apk" "$Out\aligned.apk"; Check "zipalign"
    # No v4 signature: its .idsig file only serves `adb install --incremental`.
    $env:BX_KS_PASS = (Get-Content $PasswordFile -TotalCount 1).Trim()
    try {
        & "$bt\apksigner.bat" sign --ks $KeyStore --ks-key-alias $KeyAlias --v4-signing-enabled false `
            --ks-pass env:BX_KS_PASS --key-pass env:BX_KS_PASS --out "$root\$apkName" "$Out\aligned.apk"; Check "apksigner sign"
    } finally {
        Remove-Item Env:\BX_KS_PASS -ErrorAction SilentlyContinue
    }
    & "$bt\apksigner.bat" verify --print-certs "$root\$apkName"; Check "apksigner verify"
} finally {
    # Intermediates are rebuilt from scratch every time; leave nothing behind.
    if (Test-Path $Out) { Remove-Item -Recurse -Force $Out }
}
Write-Output "Built $root\$apkName (version $versionName, code $versionCode)"

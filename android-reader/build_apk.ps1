param(
    [switch]$AllowSameVersionCode
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$projDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$env:JAVA_HOME = "E:\_Local\jdk-17"
$env:ANDROID_HOME = "E:\_Local\android-sdk"
$env:ANDROID_SDK_ROOT = "E:\_Local\android-sdk"
$env:GRADLE_USER_HOME = "E:\_Local\gradle-home"
$env:PATH = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;$env:ANDROID_HOME\build-tools\34.0.0;E:\_Local\gradle-8.10.2\bin;$env:PATH"

# Pinned release identity & signing certificate (U-07 painless overwrite upgrade hard gates)
$expectedPackageName = "com.zhizhi.reader"
$expectedAppLabel = "知枝"
$expectedCertSha256 = "b15382b5a5df4cd018843c0d944769df4ceab8fee0c8bd23ac228e4e824fde74"
# Git-tracked monotonic release versionCode floor (guarantees downgrade protection even on clean checkouts)
$trackedMinReleaseVersionCode = 6L
$aapt2 = "$env:ANDROID_HOME\build-tools\34.0.0\aapt2.exe"
$apksigner = "$env:ANDROID_HOME\build-tools\34.0.0\apksigner.bat"

function Invoke-Checked([string]$Label, [scriptblock]$Action) {
    Write-Host ">>> $Label"
    & $Action
    if ($LASTEXITCODE -ne 0) {
        throw "$Label failed with exit code $LASTEXITCODE"
    }
}

function Get-ApkBadgingInfo([string]$ApkPath) {
    $lines = & $aapt2 dump badging $ApkPath 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "aapt2 dump badging failed for $ApkPath"
    }
    $text = $lines -join "`n"
    $pkgMatch = [regex]::Match($text, "package:\s+name='([^']+)'\s+versionCode='(\d+)'\s+versionName='([^']*)'")
    if (-not $pkgMatch.Success) {
        throw "Could not parse package badging from $ApkPath"
    }
    $lblMatch = [regex]::Match($text, "application-label:'([^']*)'")
    return [PSCustomObject]@{
        PackageName = $pkgMatch.Groups[1].Value
        VersionCode = [int64]$pkgMatch.Groups[2].Value
        VersionName = $pkgMatch.Groups[3].Value
        AppLabel    = if ($lblMatch.Success) { $lblMatch.Groups[1].Value } else { "" }
    }
}

Push-Location $projDir
try {
    if (-not (Test-Path "$projDir\gradlew.bat")) {
        Invoke-Checked "Generate Gradle wrapper 8.10.2" { gradle wrapper --gradle-version 8.10.2 }
    }

    Invoke-Checked "Run annotator.js Node regression tests" {
        node "$projDir\tests\test_annotator.mjs"
    }

    Invoke-Checked "Run Kotlin JVM unit tests" {
        .\gradlew.bat testDebugUnitTest --no-daemon
    }

    Invoke-Checked "Run Android Lint (lintVitalRelease)" {
        .\gradlew.bat lintVitalRelease --no-daemon
    }

    $stagedApk = "$projDir\app\build\outputs\apk\release\app-release.apk"
    if (Test-Path $stagedApk) { Remove-Item -Force $stagedApk }

    Invoke-Checked "Assemble signed Release APK & Debug APK" {
        .\gradlew.bat assembleRelease assembleDebug --no-daemon
    }

    if (-not (Test-Path $stagedApk)) {
        throw "Staged release APK was not produced at $stagedApk"
    }

    Write-Host ">>> Verify staged APK signature and pinned certificate fingerprint"
    $verifyOut = & $apksigner verify --verbose --print-certs $stagedApk 2>&1
    $verifyOut | ForEach-Object { Write-Host $_ }
    if ($LASTEXITCODE -ne 0) {
        throw "apksigner verify failed with exit code $LASTEXITCODE"
    }
    $verifyText = ($verifyOut -join "`n")
    $signerCountMatch = [regex]::Match($verifyText, 'Number of signers:\s*(\d+)')
    if (-not $signerCountMatch.Success -or $signerCountMatch.Groups[1].Value -ne "1") {
        throw "APK signer count gate failed! Expected 'Number of signers: 1', got: '$($signerCountMatch.Value)'"
    }
    $allSignerMatches = @([regex]::Matches($verifyText, 'Signer #(\d+) certificate SHA-256 digest:\s*([0-9a-fA-F]{64})'))
    if ($allSignerMatches.Count -ne 1 -or ($verifyText -match 'Signer #[2-9]\b')) {
        throw "APK signer list mismatch! Expected exactly 1 signer digest, found $($allSignerMatches.Count)"
    }
    $actualSignerIndex = $allSignerMatches[0].Groups[1].Value
    $actualDigest = $allSignerMatches[0].Groups[2].Value.ToLowerInvariant()
    if ($actualSignerIndex -ne "1" -or $actualDigest -ne $expectedCertSha256) {
        throw "APK signer mismatch! Expected Signer #1 [$expectedCertSha256], got Signer #$actualSignerIndex [$actualDigest]"
    }

    Write-Host ">>> Verify U-07 painless overwrite invariants via aapt2"
    $newInfo = Get-ApkBadgingInfo $stagedApk
    Write-Host "    package=$($newInfo.PackageName) versionCode=$($newInfo.VersionCode) versionName=$($newInfo.VersionName) label=$($newInfo.AppLabel)"
    if ($newInfo.PackageName -ne $expectedPackageName) {
        throw "Package name drift detected! Expected $expectedPackageName, got $($newInfo.PackageName)"
    }
    if ($newInfo.AppLabel -ne $expectedAppLabel) {
        throw "Application label mismatch! Expected $expectedAppLabel, got $($newInfo.AppLabel)"
    }

    New-Item -ItemType Directory -Force -Path "$projDir\release" | Out-Null
    $outApk = "$projDir\release\知枝_v$($newInfo.VersionName)_平板横版.apk"

    $maxPriorCode = $trackedMinReleaseVersionCode
    Get-ChildItem -Path "$projDir\release" -Filter "*.apk" -ErrorAction SilentlyContinue | ForEach-Object {
        $prior = Get-ApkBadgingInfo $_.FullName
        if ($prior.PackageName -eq $expectedPackageName -and $prior.VersionCode -gt $maxPriorCode) {
            $maxPriorCode = $prior.VersionCode
        }
    }
    if ($newInfo.VersionCode -lt $maxPriorCode) {
        throw "U-07 gate failed: version downgrade blocked (new=$($newInfo.VersionCode) < floor/maxPrior=$maxPriorCode)"
    }
    if (-not $AllowSameVersionCode -and $newInfo.VersionCode -eq $maxPriorCode) {
        throw "U-07 gate failed: versionCode $($newInfo.VersionCode) equals released floor $maxPriorCode (bump versionCode for a new release, or pass -AllowSameVersionCode for an intentional same-version rebuild)"
    }

    Copy-Item -Force $stagedApk $outApk
    Write-Host "RELEASE_APK=$outApk ($([math]::Round((Get-Item $outApk).Length / 1MB, 2)) MB) [PINNED CERT + U-07 GATES VERIFIED]"
} finally {
    Pop-Location
}

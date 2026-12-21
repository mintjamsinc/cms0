<#
.SYNOPSIS
    Build the ZIP distribution of MintJams CMS: the contents of the Docker
    image without the container and without Java (see zip/README.md).

.DESCRIPTION
    Like scripts/docker-build.ps1, it expects felix-dist/ to exist and the
    seed to be assembled in build/seed by scripts/assemble-seed.ps1 first.

    One ZIP serves Linux x86_64 and arm64 alike: both native fragments
    (org.mintjams.rt.cms.linux.*) go into felix/bundle/, and the runtime loads
    the libraries for the JVM's os.arch (docker/README.md, "Platform
    support").

    The ZIP is written the way scripts/zip-build.sh writes it on Linux: its
    entries carry Unix permissions (bin/ executable), so the ZIP
    built on Windows unpacks on the server ready to run.

.PARAMETER Version
    Version. Defaults to `git describe --tags --always --dirty`, falling back
    to "0.0.0-dev".

.PARAMETER Revision
    Commit recorded in BUILD-INFO. Defaults to `git rev-parse HEAD`; pass it
    when the build tree is a copy outside the checkout.

.PARAMETER Name
    Base name of the ZIP and its top folder. Defaults to "mintjams-cms".

.PARAMETER Output
    Where to write the ZIP. Defaults to "build/zip".

.EXAMPLE
    .\scripts\assemble-seed.ps1
    .\scripts\zip-build.ps1 -Version 1.0.0
#>

[CmdletBinding()]
param(
    [string]$Version,
    [string]$Revision,
    [string]$Name = "mintjams-cms",
    [string]$Output = "build/zip"
)

$ErrorActionPreference = "Stop"

# Architectures the ZIP must cover: one native fragment each.
$RequiredNativeFragments = @("org.mintjams.rt.cms.linux.x86_64", "org.mintjams.rt.cms.linux.arm64")

# What .dockerignore keeps out of the image is kept out of the ZIP as well, so
# the seed's MANIFEST lists the same assets the image's does.
$ExcludedNames = @(".git", ".gitignore", ".DS_Store", "Thumbs.db", ".vscode", ".idea", "node_modules")
$ExcludedPatterns = @("*.log")

$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
Set-Location $RepoRoot

# --- Checks: the same the Docker build makes, plus the native fragments ---

if (-not (Test-Path "felix-dist/bin/felix.jar" -PathType Leaf)) {
    Write-Error "felix-dist/bin/felix.jar not found at $RepoRoot. Build felix-dist/ before running this script."
    exit 1
}
foreach ($fragment in $RequiredNativeFragments) {
    if (-not (Get-ChildItem -Path "felix-dist/bundle" -Filter "${fragment}_*.jar" -File)) {
        Write-Error "felix-dist/bundle/ has no ${fragment}_*.jar. The ZIP would not run on that architecture."
        exit 1
    }
}
foreach ($assets in @("system", "workspace")) {
    if (-not (Test-Path "build/seed/assets/$assets/deploy/usr/share/webtop/webtop.js" -PathType Leaf)) {
        Write-Error "build/seed/assets/$assets has no Webtop. Run scripts/assemble-seed.ps1 first."
        exit 1
    }
}
if (-not (Test-Path "build/seed/packages/PACKAGES" -PathType Leaf)) {
    Write-Error "build/seed has no bundled packages (packages/PACKAGES). Run scripts/assemble-seed.ps1 first."
    exit 1
}

if (-not $Version) {
    $Version = (git describe --tags --always --dirty 2>$null)
    if (-not $Version) { $Version = "0.0.0-dev" }
}
if (-not $Revision) {
    $Revision = (git rev-parse HEAD 2>$null)
    if (-not $Revision) { $Revision = "unknown" }
}
$Created = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")

$Top = "$Name-$Version"
New-Item -ItemType Directory -Force $Output | Out-Null
$OutputDir = (Resolve-Path $Output).Path
$ZipPath = Join-Path $OutputDir "$Top.zip"

# Text files this script writes: UTF-8 without BOM, LF line ends.
$Utf8 = New-Object System.Text.UTF8Encoding($false)
function Write-LfFile([string]$Path, [string[]]$Lines) {
    [System.IO.File]::WriteAllText($Path, (($Lines | ForEach-Object { "$_`n" }) -join ""), $Utf8)
}

# Lowercase SHA-256 of a file, as sha256sum prints it.
function Get-Sha256([string]$Path) {
    (Get-FileHash -Algorithm SHA256 -LiteralPath $Path).Hash.ToLowerInvariant()
}

# Sets "version made by" to Unix (3) in every central directory header of the
# ZIP. .NET writes the platform it runs on, and unzip on Linux applies the
# Unix permissions of an entry only when the entry says it was made on Unix.
function Set-ZipMadeByUnix([string]$Path) {
    $stream = [System.IO.File]::Open($Path, "Open", "ReadWrite")
    try {
        # End of central directory: 22 bytes, plus a comment of at most 64 KiB.
        $tailLength = [int][Math]::Min($stream.Length, 22 + 65535)
        $tail = New-Object byte[] $tailLength
        $stream.Position = $stream.Length - $tailLength
        [void]$stream.Read($tail, 0, $tailLength)
        $eocd = -1
        for ($i = $tailLength - 22; $i -ge 0; $i--) {
            if ([BitConverter]::ToUInt32($tail, $i) -eq 0x06054b50) { $eocd = $i; break }
        }
        if ($eocd -lt 0) { throw "No end of central directory record in $Path" }
        $count = [BitConverter]::ToUInt16($tail, $eocd + 10)
        $size = [BitConverter]::ToUInt32($tail, $eocd + 12)
        $offset = [BitConverter]::ToUInt32($tail, $eocd + 16)
        if ($count -eq 0xFFFF -or $size -eq 0xFFFFFFFF -or $offset -eq 0xFFFFFFFF) {
            throw "$Path needs ZIP64, which this script does not patch."
        }

        $directory = New-Object byte[] $size
        $stream.Position = $offset
        $read = 0
        while ($read -lt $size) {
            $n = $stream.Read($directory, $read, $size - $read)
            if ($n -le 0) { throw "Unexpected end of $Path" }
            $read += $n
        }
        $p = 0
        for ($i = 0; $i -lt $count; $i++) {
            if ([BitConverter]::ToUInt32($directory, $p) -ne 0x02014b50) { throw "Bad central directory header in $Path" }
            $directory[$p + 5] = 3
            $p += 46 + [BitConverter]::ToUInt16($directory, $p + 28) + [BitConverter]::ToUInt16($directory, $p + 30) + [BitConverter]::ToUInt16($directory, $p + 32)
        }
        $stream.Position = $offset
        $stream.Write($directory, 0, $size)
    } finally {
        $stream.Dispose()
    }
}

$Staging = Join-Path ([System.IO.Path]::GetTempPath()) ("zip-build-" + [Guid]::NewGuid().ToString("N"))
$Root = Join-Path $Staging $Top
New-Item -ItemType Directory -Force $Root | Out-Null

try {
    # --- Felix runtime: only the distribution (as .dockerignore lets in) ---
    # A felix-dist/ that has been run locally also holds felix-cache/,
    # repository/ (initial passwords, keystore passwords, content), log/ and
    # test output.

    $felix = Join-Path $Root "felix"
    New-Item -ItemType Directory -Force $felix | Out-Null
    foreach ($dir in @("bin", "bundle", "conf")) {
        Copy-Item -Recurse -Force -Path "felix-dist/$dir" -Destination (Join-Path $felix $dir)
    }
    # Test bundles run the test suites in a local felix-dist/; not distributed.
    Get-ChildItem -Path (Join-Path $felix "bundle") -Filter "*.test_*.jar" -File |
        Remove-Item -Force
    Get-ChildItem -Path "felix-dist" -File -Force |
        Where-Object { $_.Name -eq "DEPENDENCIES" -or $_.Name -eq "NOTICE" -or $_.Name -like "LICENSE*" } |
        Copy-Item -Force -Destination $felix
    Copy-Item -Force "docker/THIRD_PARTY_LICENSES.md" (Join-Path $felix "THIRD_PARTY_LICENSES.md")
    # The ZIP's settings: every setting of the CMS is a line of config.properties.
    $configProperties = Join-Path $felix "conf/config.properties"
    $zipSettings = [System.IO.File]::ReadAllText((Resolve-Path "zip/conf/config.properties.cms").Path, $Utf8)
    [System.IO.File]::AppendAllText($configProperties, $zipSettings.Replace("`r`n", "`n"), $Utf8)

    # --- Seed, with VERSION and MANIFEST generated as the Dockerfile does ---

    $seed = Join-Path $Root "seed"
    Copy-Item -Recurse -Force -Path "build/seed" -Destination $seed

    Get-ChildItem -Path $Root -Recurse -Force |
        Where-Object {
            $item = $_
            ($ExcludedNames -contains $item.Name) -or ($ExcludedPatterns | Where-Object { $item.Name -like $_ })
        } |
        Sort-Object { $_.FullName.Length } -Descending |
        ForEach-Object { if (Test-Path -LiteralPath $_.FullName) { Remove-Item -Recurse -Force -LiteralPath $_.FullName } }

    Write-LfFile (Join-Path $seed "VERSION") @($Version)
    $seedFull = (Resolve-Path $seed).Path
    $assetPaths = Get-ChildItem -Path (Join-Path $seedFull "assets") -Recurse -File -Force |
        ForEach-Object { $_.FullName.Substring($seedFull.Length + 1).Replace("\", "/") }
    # LC_ALL=C sort: byte order, not the culture's.
    $sorted = [string[]]@($assetPaths)
    [Array]::Sort($sorted, [StringComparer]::Ordinal)
    $manifest = foreach ($path in $sorted) {
        "$(Get-Sha256 (Join-Path $seedFull $path))  $path"
    }
    Write-LfFile (Join-Path $seed "MANIFEST") $manifest

    # --- Launchers: java -jar bin/felix.jar and the tools ---

    Copy-Item -Recurse -Force -Path "zip/bin" -Destination (Join-Path $Root "bin")
    Copy-Item -Force "zip/README.md" -Destination $Root
    Copy-Item -Force "LICENSE" (Join-Path $Root "LICENSE")

    Write-LfFile (Join-Path $Root "BUILD-INFO") @(
        "version=$Version",
        "revision=$Revision",
        "created=$Created"
    )

    # --- Archive ---
    # Unix modes: directories 0755, bin/ 0755, other files 0644.

    if (Test-Path $ZipPath) { Remove-Item -Force $ZipPath }
    if (Test-Path "$ZipPath.sha256") { Remove-Item -Force "$ZipPath.sha256" }

    Add-Type -AssemblyName System.IO.Compression
    $stagingFull = (Resolve-Path $Staging).Path
    $zipStream = [System.IO.File]::Open($ZipPath, "CreateNew")
    $zip = New-Object System.IO.Compression.ZipArchive($zipStream, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        $items = @(Get-Item -LiteralPath $Root -Force) + @(Get-ChildItem -LiteralPath $Root -Recurse -Force)
        foreach ($item in $items) {
            $entryName = $item.FullName.Substring($stagingFull.Length + 1).Replace("\", "/")
            if ($item.PSIsContainer) {
                $entry = $zip.CreateEntry("$entryName/")
                $entry.ExternalAttributes = (0x41ED -shl 16) -bor 0x10   # drwxr-xr-x, MS-DOS directory
            } else {
                $entry = $zip.CreateEntry($entryName, [System.IO.Compression.CompressionLevel]::Optimal)
                $mode = if ($entryName -match "^[^/]+/bin/[^/]+$") { 0x81ED } else { 0x81A4 }   # -rwxr-xr-x / -rw-r--r--
                $entry.ExternalAttributes = $mode -shl 16
                $entry.LastWriteTime = $item.LastWriteTime
                $out = $entry.Open()
                $in = [System.IO.File]::OpenRead($item.FullName)
                try { $in.CopyTo($out) } finally { $in.Dispose(); $out.Dispose() }
            }
        }
    } finally {
        $zip.Dispose()
        $zipStream.Dispose()
    }
    Set-ZipMadeByUnix $ZipPath

    $zipHash = Get-Sha256 $ZipPath
    Write-LfFile "$ZipPath.sha256" @("$zipHash  $Top.zip")
} finally {
    if (Test-Path $Staging) { Remove-Item -Recurse -Force $Staging }
}

Write-Host ""
Write-Host "OK: $ZipPath"
Write-Host "  version=$Version"
Write-Host "  revision=$Revision"
Write-Host ("  size={0:N1} MB" -f ((Get-Item $ZipPath).Length / 1MB))
Write-Host "  sha256=$zipHash"

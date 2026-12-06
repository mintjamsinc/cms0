<#
.SYNOPSIS
    Build (and optionally push) the MintJams CMS Docker image via buildx.

.DESCRIPTION
    Wraps `docker buildx build` with sensible defaults: derives OCI metadata
    from git, targets both linux/amd64 and linux/arm64 (each architecture's
    native bundle ships its own JNI library — see docker/README.md), and
    bootstraps a docker-container buildx builder so the multi-platform build
    produces a single multi-arch manifest.

    The script expects felix-dist/ to already exist in the repo root. Build
    that first via your usual workflow (Eclipse PDE export + manual layout).
    The seed is taken from build/seed: run scripts/assemble-seed.ps1 first.
    Files this script writes go to build/docker.

.PARAMETER Version
    Image version tag. Defaults to `git describe --tags --always --dirty`,
    falling back to "0.0.0-dev".

.PARAMETER Revision
    Commit hash for the OCI revision label. Defaults to `git rev-parse HEAD`;
    pass it when the build context is a copy outside the checkout (felix-dist
    is not tracked, so the context is often copied to the build host).

.PARAMETER ImageName
    Image name without tag. Defaults to "mintjams/cms".

.PARAMETER Platforms
    Comma-separated platform list. Defaults to "linux/amd64,linux/arm64".

.PARAMETER Push
    Push the built image to its registry. Without this flag the image is
    loaded into the local docker daemon (`--load`) for testing. A
    multi-platform build cannot be loaded into the local daemon, so without
    -Push it is written to build/docker/cms-image.tar (OCI archive); pass a single
    -Platforms value with the default load behaviour for a quick smoke test.

.PARAMETER Latest
    Also tag the image as ":latest". Use only for clean release builds.

.EXAMPLE
    # Local smoke test (single arch, loads into the local daemon)
    .\scripts\docker-build.ps1 -Version 1.0.0 -Platforms linux/amd64

.EXAMPLE
    # Release build: both arches, tag 1.0.0 + latest and push to DockerHub
    .\scripts\docker-build.ps1 -Version 1.0.0 -Latest -Push
#>

[CmdletBinding()]
param(
    [string]$Version,
    [string]$Revision,
    [string]$ImageName = "mintjams/cms",
    [string]$Platforms = "linux/amd64,linux/arm64",
    [switch]$Push,
    [switch]$Latest,
    [string]$BuilderName = "cms-builder"
)

$ErrorActionPreference = "Stop"

$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
Set-Location $RepoRoot

if (-not (Test-Path "felix-dist")) {
    Write-Error "felix-dist/ not found at $RepoRoot. Build it before running this script."
    exit 1
}
# The image gets only what .dockerignore lets through from felix-dist/; without
# the launcher or the configuration it builds fine and fails at start.
foreach ($file in @("bin/felix.jar", "conf/config.properties", "DEPENDENCIES", "LICENSE", "NOTICE")) {
    if (-not (Test-Path "felix-dist/$file" -PathType Leaf)) {
        Write-Error "felix-dist/$file not found at $RepoRoot. felix-dist/ must be a whole Felix distribution, not only bundle/."
        exit 1
    }
}
if (-not (Get-ChildItem -Path "felix-dist/bundle" -Filter "*.jar" -File -ErrorAction SilentlyContinue)) {
    Write-Error "felix-dist/bundle/ has no bundles."
    exit 1
}
# Each platform needs its native fragment, or the image does not run there.
$NativeFragments = @{ "linux/amd64" = "org.mintjams.rt.cms.linux.x86_64"; "linux/arm64" = "org.mintjams.rt.cms.linux.arm64" }
foreach ($platform in ($Platforms -split ",")) {
    $fragment = $NativeFragments[$platform.Trim()]
    if ($fragment -and -not (Get-ChildItem -Path "felix-dist/bundle" -Filter "${fragment}_*.jar" -File)) {
        Write-Error "felix-dist/bundle/ has no ${fragment}_*.jar. The image would not run on $($platform.Trim())."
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

$OutputDir = "build/docker"

if (-not $Version) {
    $Version = (git describe --tags --always --dirty 2>$null)
    if (-not $Version) { $Version = "0.0.0-dev" }
}

if (-not $Revision) {
    $Revision = (git rev-parse HEAD 2>$null)
    if (-not $Revision) { $Revision = "unknown" }
}

$Created = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")

# Bootstrap a docker-container builder so we are multi-platform ready.
docker buildx inspect $BuilderName 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Host "Creating buildx builder '$BuilderName'..."
    docker buildx create --name $BuilderName --driver docker-container --use | Out-Null
} else {
    docker buildx use $BuilderName | Out-Null
}

$buildArgs = @(
    "--platform", $Platforms,
    "--pull",
    "--build-arg", "IMAGE_VERSION=$Version",
    "--build-arg", "IMAGE_REVISION=$Revision",
    "--build-arg", "IMAGE_CREATED=$Created",
    "-f", "docker/Dockerfile",
    "--tag", "${ImageName}:${Version}"
)
if ($Latest) {
    $buildArgs += @("--tag", "${ImageName}:latest")
}

if ($Push) {
    $buildArgs += "--push"
} elseif ($Platforms -match ",") {
    # Multi-platform builds cannot --load; fall back to an OCI archive.
    New-Item -ItemType Directory -Force $OutputDir | Out-Null
    $buildArgs += "--output=type=oci,dest=$OutputDir/cms-image.tar"
} else {
    $buildArgs += "--load"
}

$buildArgs += "."

Write-Host ""
Write-Host "Building ${ImageName}:${Version}"
Write-Host "  revision=$Revision"
Write-Host "  platforms=$Platforms"
Write-Host "  push=$Push"
Write-Host "  latest=$Latest"
Write-Host ""

& docker buildx build @buildArgs
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host ""
Write-Host "OK: ${ImageName}:${Version}"

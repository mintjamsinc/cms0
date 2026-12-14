<#
.SYNOPSIS
    Assemble the seed the Docker image and the ZIP are built from, in
    build/seed.

.DESCRIPTION
    The seed's sources in docker/seed are never changed: the script copies
    them to build/seed and adds the parts that are build output rather than
    sources, from one built Webtop:

      assets/system/deploy/usr/share/webtop/     the Webtop, without its
                                                 apps: every app is a
                                                 bundled package
      assets/workspace/deploy/usr/share/webtop/  the same for the other
                                                 workspaces
      assets/workspace/deploy/etc/i18n/          the global message bundles,
                                                 copied from assets/system
      packages/                                  the bundled packages, one ZIP
                                                 each, and their list PACKAGES,
                                                 built by
                                                 scripts/build-bundled-packages.mjs
                                                 from the same Webtop

    and the rest of assets/workspace/, copied from assets/system. The
    assets/ tree is applied to every workspace on every start of the
    container, and the packages are installed or upgraded right after it
    (see docker/README.md, "Bundled assets and configuration").

    Build the Webtop first (cd webtop; npm run build:prod); Node.js runs the
    package build. build/seed is assembled anew on every run: what an earlier
    run left there is removed.

.PARAMETER WebtopDist
    Built Webtop directory. Defaults to "webtop/dist/webtop".

.EXAMPLE
    .\scripts\assemble-seed.ps1
#>

[CmdletBinding()]
param(
    [string]$WebtopDist = "webtop/dist/webtop"
)

$ErrorActionPreference = "Stop"

$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
Set-Location $RepoRoot

$SeedSource = "docker/seed"
$SeedDir = "build/seed"
$SeedAssets = "$SeedDir/assets"

# Earlier versions of this script laid the Webtop down in docker/seed itself.
# What they left there would be copied into build/seed with the sources and
# shipped, so it is refused: remove it by hand, then run the script again.
$Leftovers = @("$SeedSource/assets/system/deploy/usr/share/webtop", "$SeedSource/assets/workspace") |
    Where-Object { Test-Path $_ }
if ($Leftovers) {
    $list = ($Leftovers | ForEach-Object { "  $_" }) -join [Environment]::NewLine
    Write-Error ("docker/seed holds build output left by an earlier version of this script. Remove it, then run this script again:" +
        [Environment]::NewLine + $list)
    exit 1
}

if (-not (Test-Path (Join-Path $WebtopDist "webtop.js"))) {
    Write-Error "No built Webtop at $WebtopDist. Build it first (cd webtop; npm run build:prod)."
    exit 1
}

if (Test-Path $SeedDir) {
    Remove-Item -Recurse -Force $SeedDir
}
New-Item -ItemType Directory -Force $SeedDir | Out-Null
Copy-Item -Recurse -Force -Path (Join-Path $SeedSource "*") -Destination $SeedDir

# The bundled packages (see documents/packages.md, "Bundled packages"): their
# ZIPs and PACKAGES go into the seed, and their apps are left out of the
# Webtop the assets carry, so that each app has one owner, its package.
& node scripts/build-bundled-packages.mjs --webtop-dist $WebtopDist --out "$SeedDir/packages"
if ($LASTEXITCODE -ne 0) {
    Write-Error "The bundled packages could not be built."
    exit 1
}
if (-not (Test-Path "$SeedDir/packages/PACKAGES")) {
    Write-Error "The bundled packages were not all built; $SeedDir/packages has no PACKAGES."
    exit 1
}
$PackagedApps = @((Get-Content -Raw -Encoding UTF8 "packages/bundled.json" | ConvertFrom-Json).packages | ForEach-Object { $_.webtopApps })

# Replaces the destination directory with a copy of the source directory.
function Copy-Tree([string]$Source, [string]$Destination) {
    if (Test-Path $Destination) {
        Remove-Item -Recurse -Force $Destination
    }

    if (Test-Path $Source -PathType Container) {
        New-Item -ItemType Directory -Force $Destination | Out-Null
        Copy-Item -Recurse -Force -Path (Join-Path $Source "*") -Destination $Destination
    } else {
        $parent = Split-Path $Destination -Parent
        if ($parent -and -not (Test-Path $parent)) {
            New-Item -ItemType Directory -Force $parent | Out-Null
        }
        Copy-Item -Force -Path $Source -Destination $Destination
    }
}

Copy-Tree $WebtopDist "$SeedAssets/system/deploy/usr/share/webtop"
Copy-Tree $WebtopDist "$SeedAssets/workspace/deploy/usr/share/webtop"
foreach ($app in $PackagedApps) {
    foreach ($Assets in @("system", "workspace")) {
        $appPath = "$SeedAssets/$Assets/deploy/usr/share/webtop/apps/$app"
        if (Test-Path $appPath) {
            Remove-Item -Recurse -Force $appPath
        }
    }
}
# Every app comes as a package: an app the Webtop build made that no bundled
# package carries would be shipped in the assets, with no package to own it.
$AppsDir = "$SeedAssets/system/deploy/usr/share/webtop/apps"
if (Test-Path $AppsDir) {
    $Unpackaged = @(Get-ChildItem -Path $AppsDir | ForEach-Object { $_.Name })
    if ($Unpackaged.Count -gt 0) {
        Write-Error "The Webtop build has apps that no bundled package carries (add them to packages/bundled.json): $($Unpackaged -join ', ')"
        exit 1
    }
}
foreach ($Assets in @("system", "workspace")) {
    $appsPath = "$SeedAssets/$Assets/deploy/usr/share/webtop/apps"
    if (Test-Path $appsPath) {
        Remove-Item -Recurse -Force $appsPath
    }
}
Copy-Tree "$SeedAssets/system/deploy/etc/i18n" "$SeedAssets/workspace/deploy/etc/i18n"
# webtop
Copy-Tree "$SeedAssets/system/deploy/content/WEB-INF/web.yml" "$SeedAssets/workspace/deploy/content/WEB-INF/web.yml"
Copy-Tree "$SeedAssets/system/provisioning/webtop.yml" "$SeedAssets/workspace/provisioning/webtop.yml"
# content browser app: Server-side assets
Copy-Tree "$SeedAssets/system/deploy/etc/eip/routes/webtop/media-metadata.xml" "$SeedAssets/workspace/deploy/etc/eip/routes/webtop/media-metadata.xml"
Copy-Tree "$SeedAssets/system/deploy/usr/local/classes/webtop/media" "$SeedAssets/workspace/deploy/usr/local/classes/webtop/media"
# dashboard app: the providers of its own cards
Copy-Tree "$SeedAssets/system/deploy/usr/local/classes/webtop/dashboard" "$SeedAssets/workspace/deploy/usr/local/classes/webtop/dashboard"
# notification center: Server-side assets
Copy-Tree "$SeedAssets/system/deploy/etc/eip/routes/webtop/notices.xml" "$SeedAssets/workspace/deploy/etc/eip/routes/webtop/notices.xml"
Copy-Tree "$SeedAssets/system/deploy/etc/graphql/webtop/notices" "$SeedAssets/workspace/deploy/etc/graphql/webtop/notices"
Copy-Tree "$SeedAssets/system/deploy/usr/local/classes/webtop/notices" "$SeedAssets/workspace/deploy/usr/local/classes/webtop/notices"
Copy-Tree "$SeedAssets/system/provisioning/notices.yml" "$SeedAssets/workspace/provisioning/notices.yml"
# chat app: Server-side assets
Copy-Tree "$SeedAssets/system/deploy/etc/eip/routes/webtop/chat.xml" "$SeedAssets/workspace/deploy/etc/eip/routes/webtop/chat.xml"
Copy-Tree "$SeedAssets/system/deploy/etc/graphql/webtop/chat" "$SeedAssets/workspace/deploy/etc/graphql/webtop/chat"
Copy-Tree "$SeedAssets/system/deploy/usr/local/classes/webtop/chat" "$SeedAssets/workspace/deploy/usr/local/classes/webtop/chat"
Copy-Tree "$SeedAssets/system/provisioning/chat.yml" "$SeedAssets/workspace/provisioning/chat.yml"
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/processes/webtop/chat" "$SeedAssets/workspace/deploy/etc/bpm/processes/webtop/chat"
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/scripts/webtop/chat" "$SeedAssets/workspace/deploy/etc/bpm/scripts/webtop/chat"
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/forms/webtop/chat" "$SeedAssets/workspace/deploy/etc/bpm/forms/webtop/chat"
Copy-Tree "$SeedAssets/system/deploy/etc/chat/cards" "$SeedAssets/workspace/deploy/etc/chat/cards"
# package installation (Tasks app): every workspace installs its own packages
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/processes/system/packages" "$SeedAssets/workspace/deploy/etc/bpm/processes/system/packages"
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/scripts/system/packages" "$SeedAssets/workspace/deploy/etc/bpm/scripts/system/packages"
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/forms/system/packages" "$SeedAssets/workspace/deploy/etc/bpm/forms/system/packages"
Copy-Tree "$SeedAssets/system/provisioning/packages.yml" "$SeedAssets/workspace/provisioning/packages.yml"
# search index rebuild (Tasks app): every workspace rebuilds its own index
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/processes/system/searchindex" "$SeedAssets/workspace/deploy/etc/bpm/processes/system/searchindex"
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/scripts/system/searchindex" "$SeedAssets/workspace/deploy/etc/bpm/scripts/system/searchindex"
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/forms/system/searchindex" "$SeedAssets/workspace/deploy/etc/bpm/forms/system/searchindex"
Copy-Tree "$SeedAssets/system/provisioning/searchindex.yml" "$SeedAssets/workspace/provisioning/searchindex.yml"
# provisioning from Tasks: every workspace applies its own descriptors
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/processes/system/provisioning" "$SeedAssets/workspace/deploy/etc/bpm/processes/system/provisioning"
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/scripts/system/provisioning" "$SeedAssets/workspace/deploy/etc/bpm/scripts/system/provisioning"
Copy-Tree "$SeedAssets/system/deploy/etc/bpm/forms/system/provisioning" "$SeedAssets/workspace/deploy/etc/bpm/forms/system/provisioning"
Copy-Tree "$SeedAssets/system/provisioning/provisioning.yml" "$SeedAssets/workspace/provisioning/provisioning.yml"
# workspace secrets: every workspace closes its own /etc/security
Copy-Tree "$SeedAssets/system/provisioning/security.yml" "$SeedAssets/workspace/provisioning/security.yml"
$systemFiles = (Get-ChildItem -Recurse -File "$SeedAssets/system").Count
$workspaceFiles = (Get-ChildItem -Recurse -File "$SeedAssets/workspace").Count
Write-Host "OK: $SeedDir assembled from $SeedSource and $WebtopDist"
Write-Host "  system:    $systemFiles files"
Write-Host "  workspace: $workspaceFiles files"
Write-Host "  packages:  $((Get-Content "$SeedDir/packages/PACKAGES" | Where-Object { $_ }).Count)"

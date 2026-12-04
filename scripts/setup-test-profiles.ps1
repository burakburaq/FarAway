#Requires -Version 7.0
[CmdletBinding()]
param(
    [string]$MinecraftVersion,
    [string]$WorldTemplate,
    [string]$FarAwayJar,
    [switch]$InstallLauncher
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
if (!$IsWindows) { throw 'Test profiles use Windows directory junctions.' }
if (($WorldTemplate -or $FarAwayJar) -and !$MinecraftVersion) {
    throw 'Choose -MinecraftVersion when supplying a world template or FarAway release JAR.'
}

$manifest = Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot 'test-profiles.json') | ConvertFrom-Json -AsHashtable
$targets = @($manifest.versions | Where-Object { !$MinecraftVersion -or $_.minecraft -eq $MinecraftVersion })
if (!$targets.Count) { throw "Unknown Minecraft version: $MinecraftVersion" }

$projectRoot = Split-Path -Parent $PSScriptRoot
$runRoot = Join-Path $projectRoot 'run'
$launcherRoot = Join-Path $runRoot '.launcher'
$instancesRoot = Join-Path $launcherRoot 'instances'
$downloadRoot = Join-Path $launcherRoot 'profile-downloads'
$launcherDir = Join-Path $projectRoot ".tools/prism-$($manifest.launcher.version)"
$launcherExe = Join-Path $launcherDir 'prismlauncher.exe'
$loaderUids = @{ fabric = 'net.fabricmc.fabric-loader'; neoforge = 'net.neoforged'; forge = 'net.minecraftforge' }
$loaderNames = @{ fabric = 'Fabric'; neoforge = 'NeoForge'; forge = 'Forge' }
$variantNames = @{ vanilla = 'Vanilla'; sodium = 'Sodium' }

if ($FarAwayJar) {
    $FarAwayJar = (Resolve-Path -LiteralPath $FarAwayJar).Path
    if ([IO.Path]::GetExtension($FarAwayJar) -ne '.jar') { throw 'Supply a FarAway release JAR.' }
    $farAwayHash = (Get-FileHash -LiteralPath $FarAwayJar -Algorithm SHA256).Hash
}
if ($WorldTemplate) {
    $WorldTemplate = (Get-Item -LiteralPath $WorldTemplate).FullName
    if (!(Test-Path -LiteralPath (Join-Path $WorldTemplate 'level.dat') -PathType Leaf)) {
        throw "World template has no level.dat: $WorldTemplate"
    }
    $worldName = Split-Path -Leaf $WorldTemplate
}

function Get-VerifiedDownload($Url, $Path, $Hash, $Algorithm) {
    if ((Test-Path -LiteralPath $Path -PathType Leaf) -and
        (Get-FileHash -LiteralPath $Path -Algorithm $Algorithm).Hash -eq $Hash) { return }

    [void][IO.Directory]::CreateDirectory((Split-Path -Parent $Path))
    $partial = "$Path.partial-$([guid]::NewGuid())"
    try {
        Invoke-WebRequest -Uri $Url -OutFile $partial -TimeoutSec 120 -MaximumRetryCount 2 -RetryIntervalSec 2
        if ((Get-FileHash -LiteralPath $partial -Algorithm $Algorithm).Hash -ne $Hash) {
            throw "Download checksum mismatch: $Url"
        }
        Move-Item -LiteralPath $partial -Destination $Path -Force
    } finally {
        if (Test-Path -LiteralPath $partial) { Remove-Item -LiteralPath $partial }
    }
}

function Copy-VerifiedFile($Source, $Destination, $Hash, $Algorithm) {
    if ((Test-Path -LiteralPath $Destination -PathType Leaf) -and
        (Get-FileHash -LiteralPath $Destination -Algorithm $Algorithm).Hash -eq $Hash) { return }
    Copy-Item -LiteralPath $Source -Destination $Destination -Force
    if ((Get-FileHash -LiteralPath $Destination -Algorithm $Algorithm).Hash -ne $Hash) {
        throw "Profile copy checksum mismatch: $Destination"
    }
}

function Install-ProfileMod($Mod, $Path) {
    $cached = Join-Path $downloadRoot "$($Mod.sha512)/$($Mod.file)"
    Get-VerifiedDownload $Mod.url $cached $Mod.sha512 SHA512
    Copy-VerifiedFile $cached $Path $Mod.sha512 SHA512
}

function New-LauncherInstance($Id, $GameDir, $Minecraft, $Loader, $LoaderVersion, $Profile) {
    $instanceDir = Join-Path $instancesRoot $Id
    [void][IO.Directory]::CreateDirectory($instanceDir)
    $package = Join-Path $instanceDir 'mmc-pack.json'
    $loaderUid = $loaderUids[$Loader]
    if (Test-Path -LiteralPath $package) {
        $installed = Get-Content -Raw -LiteralPath $package | ConvertFrom-Json
        $installedMinecraft = $installed.components | Where-Object uid -eq 'net.minecraft'
        $installedLoader = $installed.components | Where-Object uid -eq $loaderUid
        if ($installedMinecraft.version -ne $Minecraft -or $installedLoader.version -ne $LoaderVersion) {
            throw "Existing launcher instance has different components: $Id"
        }
    } else {
        @{
            formatVersion = 1
            components = @(
                @{ uid = 'net.minecraft'; version = $Minecraft; important = $true }
                @{ uid = $loaderUid; version = $LoaderVersion }
            )
        } | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath $package -Encoding utf8
    }

    $settings = Join-Path $instanceDir 'instance.cfg'
    $oldName = "FarAway $Minecraft $Loader $Profile"
    $name = "$Minecraft $($loaderNames[$Loader]) $($variantNames[$Profile])"
    if (Test-Path -LiteralPath $settings) {
        $config = [IO.File]::ReadAllText($settings)
        $pattern = '(?m)^name=(?:\d+ - )?' + [regex]::Escape($oldName) + '(?=\r?$)'
        $updated = $config -replace $pattern, "name=$name"
        if ($updated -cne $config) { [IO.File]::WriteAllText($settings, $updated) }
    } else {
        @('InstanceType=OneSix', "name=$name") | Set-Content -LiteralPath $settings -Encoding utf8
    }

    $link = Join-Path $instanceDir '.minecraft'
    $existing = Get-Item -LiteralPath $link -Force -ErrorAction SilentlyContinue
    if ($existing) {
        if ($existing.LinkType -ne 'Junction' -or $existing.Target -ne $GameDir) {
            throw "Existing instance has a different game directory: $link"
        }
    } else {
        [void](New-Item -ItemType Junction -Path $link -Target $GameDir)
    }
}

if ($InstallLauncher -and !(Test-Path -LiteralPath $launcherExe -PathType Leaf)) {
    if ([Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne 'X64') {
        throw 'The managed Prism Launcher package requires x64 Windows.'
    }
    $archive = Join-Path $downloadRoot "prism-$($manifest.launcher.version).zip"
    Get-VerifiedDownload $manifest.launcher.url $archive $manifest.launcher.sha256 SHA256
    Expand-Archive -LiteralPath $archive -DestinationPath $launcherDir -Force
    if (!(Test-Path -LiteralPath $launcherExe -PathType Leaf)) { throw "Launcher executable missing: $launcherExe" }
}

$profileGroups = [ordered]@{}
foreach ($target in $targets) {
    $family = ($target.minecraft.Split('.')[0..1] -join '.') + '.x'
    foreach ($loader in $target.loaders.Keys) {
        $dependencies = $target.loaders[$loader]
        $profiles = if ($dependencies.sodium) { 'vanilla', 'sodium' } else { 'vanilla' }
        foreach ($profile in $profiles) {
            $id = "$($target.minecraft)-$loader-$profile"
            $gameDir = Join-Path $runRoot "$($target.minecraft)/$loader/$profile"
            foreach ($folder in 'mods', 'config', 'saves', 'logs') {
                [void][IO.Directory]::CreateDirectory((Join-Path $gameDir $folder))
            }
            New-LauncherInstance $id $gameDir $target.minecraft $loader $dependencies.version $profile
            $profileGroups[$id] = "$family $($variantNames[$profile])"

            if ($dependencies.fabricApi) {
                Install-ProfileMod $dependencies.fabricApi (Join-Path $gameDir 'mods/fabric-api.jar')
            }
            if ($profile -eq 'sodium') {
                Install-ProfileMod $dependencies.sodium (Join-Path $gameDir 'mods/sodium.jar')
            }

            $targetJar = Join-Path $gameDir 'mods/FarAway.jar'
            if ($FarAwayJar) { Copy-VerifiedFile $FarAwayJar $targetJar $farAwayHash SHA256 }
            if ($WorldTemplate) {
                $saves = Join-Path $gameDir 'saves'
                $world = Join-Path $saves $worldName
                if (!(Test-Path -LiteralPath $world)) {
                    $staging = Join-Path $gameDir "world-copy-$([guid]::NewGuid())"
                    & robocopy $WorldTemplate $staging /E /XJ /XD faraway-cache /XF session.lock /R:1 /W:1 /NFL /NDL /NJH /NJS /NP | Out-Null
                    if ($LASTEXITCODE -ge 8) { throw "World copy failed. Partial copy: $staging" }
                    [IO.Directory]::Move($staging, $world)
                }
            }

            [pscustomobject]@{
                Instance = $id
                Minecraft = $target.minecraft
                Java = $target.java
                Loader = $loader
                LoaderVersion = $dependencies.version
                Profile = $profile
                SodiumVersion = if ($profile -eq 'sodium') { $dependencies.sodium.version }
                FarAwayJar = if (Test-Path -LiteralPath $targetJar) { 'Installed' } else { 'Awaiting release JAR' }
                GameDirectory = $gameDir
            }
        }
    }
}

$groupPath = Join-Path $launcherRoot 'instgroups.json'
$groupFile = if (Test-Path -LiteralPath $groupPath) {
    Get-Content -Raw -LiteralPath $groupPath | ConvertFrom-Json -AsHashtable
} else {
    [ordered]@{ formatVersion = '1'; groups = [ordered]@{} }
}
if ($groupFile.formatVersion -ne '1' -or $null -eq $groupFile.groups) {
    throw "Unsupported Prism groups file: $groupPath"
}

$before = $groupFile | ConvertTo-Json -Depth 6 -Compress
foreach ($name in @($groupFile.groups.Keys)) {
    $group = $groupFile.groups[$name]
    $remaining = @($group.instances | Where-Object {
        !$profileGroups.Contains($_) -or $profileGroups[$_] -eq $name
    })
    if ($group.instances.Count -gt 0 -and !$remaining.Count) {
        $groupFile.groups.Remove($name)
    } else {
        $group.instances = $remaining
    }
}
foreach ($id in $profileGroups.Keys) {
    $name = $profileGroups[$id]
    if (!$groupFile.groups.Contains($name)) {
        $groupFile.groups[$name] = [ordered]@{ hidden = $false; icon = ''; instances = @() }
    }
    $group = $groupFile.groups[$name]
    if ($id -notin $group.instances) { $group.instances += $id }
}
if (($groupFile | ConvertTo-Json -Depth 6 -Compress) -ne $before) {
    $staging = "$groupPath.tmp-$([guid]::NewGuid())"
    $groupFile | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath $staging -Encoding utf8
    [IO.File]::Move($staging, $groupPath, $true)
}

$launcherSettings = Join-Path $launcherRoot 'prismlauncher.cfg'
if (Test-Path -LiteralPath $launcherSettings) {
    $config = [IO.File]::ReadAllText($launcherSettings)
    $updated = $config -replace '(?m)^InstSortMode=[^\r\n]*', 'InstSortMode=Name'
    if ($updated -cne $config) { [IO.File]::WriteAllText($launcherSettings, $updated) }
}

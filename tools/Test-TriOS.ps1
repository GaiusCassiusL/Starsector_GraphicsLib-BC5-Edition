param(
    [string] $DistDirectory,
    [string] $ReleaseTag
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$repo = 'GaiusCassiusL/Starsector_GraphicsLib-BC5-Edition'
$info = Get-Content -LiteralPath "$root/src/mod_info.json" -Raw | ConvertFrom-Json
$version = $info.version
$feed = Get-Content -LiteralPath "$root/src/graphicsLib.version" -Raw | ConvertFrom-Json
$build = [xml](Get-Content -LiteralPath "$root/build.xml" -Raw)
$csv = 'data/config/version/version_files.csv'
$registration = Get-Content -LiteralPath "$root/src/$csv"
$archive = "GraphicsLib-$version-trios.zip"

function Assert-TriOSValue($Actual, $Expected, $Field) {
    if ($Actual -cne $Expected) {
        throw "$Field must be '$Expected', got '$Actual'"
    }
}

Assert-TriOSValue ($registration -join "|") 'version file|graphicsLib.version' $csv
Assert-TriOSValue ($build.SelectSingleNode("/project/property[@name='graphicslib.version']").value) $version 'Ant version'
$numbers = $feed.modVersion
Assert-TriOSValue "$($numbers.major).$($numbers.minor).$($numbers.patch)" $version 'Version Checker version'
Assert-TriOSValue $feed.masterVersionFile "https://github.com/$repo/releases/latest/download/graphicsLib.version" 'Update feed'
Assert-TriOSValue $feed.directDownloadURL "https://github.com/$repo/releases/download/v$version/$archive" 'Download URL'
Assert-TriOSValue $feed.changelogURL "https://raw.githubusercontent.com/$repo/v$version/src/changelog.txt" 'Changelog URL'
if ($ReleaseTag) {
    Assert-TriOSValue $ReleaseTag "v$version" 'Release tag'
}

$readme = Get-Content -LiteralPath "$root/README.md" -Raw
$link = [regex]::Match($readme, 'https://trilink\.wispborne\.com/open\.html\?[^)\s]+').Value
$params = [System.Web.HttpUtility]::ParseQueryString(([uri]$link).Query)
$mod = $params['mod'] | ConvertFrom-Json
$dep = $params['dep'] | ConvertFrom-Json
$lazy = $info.dependencies | Where-Object { $_.id -ceq 'lw_lazylib' }
Assert-TriOSValue $mod.url $feed.masterVersionFile 'TriLink feed'
Assert-TriOSValue $mod.id $info.id 'TriLink mod ID'
Assert-TriOSValue $dep.id $lazy.id 'TriLink dependency'
Assert-TriOSValue $dep.version $lazy.version 'LazyLib minimum version'
Assert-TriOSValue $dep.url 'https://raw.githubusercontent.com/LazyWizard/lazylib/master/mod/lazylib.version' 'LazyLib feed'
Write-Output "TriOS metadata and install link verified for $version"
if (!$DistDirectory) { return }

function Get-ArchiveEntryHash($Zip, $Name) {
    $entry = $Zip.GetEntry("GraphicsLib-BC5-Edition/$Name")
    if (!$entry -or !$entry.Length) { throw "Missing or empty archive entry $Name" }
    $stream = $entry.Open()
    try { (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash }
    finally { $stream.Dispose() }
}

$feedHash = (Get-FileHash -LiteralPath "$root/src/graphicsLib.version").Hash
Assert-TriOSValue (Get-FileHash -LiteralPath "$DistDirectory/graphicsLib.version").Hash $feedHash 'Release feed'
$common = @('graphicsLib.version', $csv, 'mod_info.json', 'changelog.txt')
$windows = 'native/windows-x86_64/graphicslib_bc5.dll'
$linux = 'native/linux-x86_64/libgraphicslib_bc5.so'
foreach ($platform in 'windows', 'linux', 'trios') {
    $file = Join-Path $DistDirectory "GraphicsLib-$version-$platform.zip"
    $zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $file).Path)
    try {
        foreach ($name in $common) {
            Assert-TriOSValue (Get-ArchiveEntryHash $zip $name) (Get-FileHash -LiteralPath "$root/src/$name").Hash "$platform $name"
        }
        Assert-TriOSValue (Get-ArchiveEntryHash $zip 'jars/Graphics.jar') (Get-FileHash -LiteralPath "$DistDirectory/Graphics.jar").Hash "$platform JAR"
        $libraries = switch ($platform) {
            'windows' { $windows }
            'linux' { $linux }
            'trios' { $windows; $linux }
        }
        $reader = [IO.StreamReader]::new($zip.GetEntry('GraphicsLib-BC5-Edition/native/checksums.sha256').Open())
        try { $manifest = $reader.ReadToEnd().Trim() -split '\r?\n' }
        finally { $reader.Dispose() }
        Assert-TriOSValue $manifest.Count (@($libraries).Count) "$platform checksum count"
        foreach ($lib in $libraries) {
            $hash = (Get-ArchiveEntryHash $zip $lib).ToLowerInvariant()
            if ($manifest -cnotcontains "$hash  $lib") { throw "$platform checksum mismatch for $lib" }
        }
        Write-Output "Verified $file"
    } finally {
        $zip.Dispose()
    }
}

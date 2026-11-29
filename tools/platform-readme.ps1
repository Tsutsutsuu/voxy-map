#requires -Version 7.0
<#
.SYNOPSIS
    Turns README.md into a copy that can be pasted into Modrinth (or another mod
    platform) with working images and links.

.DESCRIPTION
    GitHub resolves `img/x.png` against the repository, but a Modrinth or
    CurseForge description is rendered on the platform domain, so repository-relative
    paths break there. Every image reference is rewritten to either

      * a URL from -ImageMapFile (a JSON object of "img/x.png" -> absolute URL), or
      * <BaseUrl>/x.png when no map is given,

    and, for -Format modrinth, the output additionally:

      * points TECHNICAL.md / LICENSE links at the GitHub blob URLs
      * drops the HTML icon block (Modrinth shows the project icon already)
      * drops the `[English](#...) | [简体中文](#...)` anchor line (platform anchors
        for Chinese headings are not guaranteed)
      * tells readers to use the platform's Versions tab instead of GitHub Releases

    -Language picks one half of the bilingual README. -NoScreenshots / -NoImages
    produce a text-only description for platforms where the visuals live in the
    project gallery instead; -DropImage removes a single image block (the image plus
    its `caption:` line) when that image exists only in the repository.

    Note on image hosting: Modrinth only proxies domains that are NOT on its bypass
    list. raw.githubusercontent.com, github.io and i.imgur.com are on that list
    (verified on live project pages), so those load directly from origin and are
    unreliable in mainland China. cdn.modrinth.com (the gallery) and an unknown host
    do not have that problem.

.EXAMPLE
    pwsh -File tools/platform-readme.ps1 -Language en -ImageMapFile doc/platform/modrinth-images.json -DropImage img/en_1.png
    # English Modrinth description whose screenshots point at the gallery CDN

.EXAMPLE
    pwsh -File tools/platform-readme.ps1 -Language en -NoScreenshots -NoImages -OutFile description-en-text.md
    # English, no images at all (the gallery carries the visuals)
#>
param(
    [ValidateSet('modrinth', 'plain')]
    [string]$Format = 'modrinth',
    [ValidateSet('all', 'en', 'zh')]
    [string]$Language = 'all',
    [switch]$NoScreenshots,
    [switch]$NoImages,
    [string[]]$DropImage = @(),
    [switch]$NoIcon,
    [string]$ImageMapFile = '',
    [string]$Readme = 'README.md',
    [string]$BaseUrl = 'https://raw.githubusercontent.com/Tsutsutsuu/voxy-map/main/img',
    [string]$RepoBase = 'https://github.com/Tsutsutsuu/voxy-map/blob/main',
    [string]$OutDir = 'doc/platform',
    [string]$OutFile = ''
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $Readme)) { throw "README not found: $Readme" }
$base = $BaseUrl.TrimEnd('/')
if ($base -notmatch '^https?://') { throw "-BaseUrl must be an absolute http(s) URL, got: $BaseUrl" }
if (-not $OutFile) {
    $OutFile = if ($Format -eq 'modrinth') { 'readme-modrinth.md' } else { 'readme-plain.md' }
    if ($Language -ne 'all' -or $NoScreenshots -or $NoImages) { $OutFile = $OutFile -replace '\.md$', '-trimmed.md' }
}

$script:imageMap = @{}
if ($ImageMapFile) {
    if (-not (Test-Path -LiteralPath $ImageMapFile)) { throw "image map not found: $ImageMapFile" }
    $json = Get-Content -LiteralPath $ImageMapFile -Raw | ConvertFrom-Json -AsHashtable
    foreach ($k in $json.Keys) { $script:imageMap[($k -replace '\\', '/')] = [string]$json[$k] }
    foreach ($k in $script:imageMap.Keys) {
        if ($script:imageMap[$k] -notmatch '^https?://') { throw "image map entry for $k is not an absolute URL: $($script:imageMap[$k])" }
    }
}

$text = [System.IO.File]::ReadAllText((Resolve-Path -LiteralPath $Readme)).Replace("`r`n", "`n")

# ---- language halves: the Chinese half starts at the `---` before `# 简体中文` ----
$zhStart = $text.IndexOf("---`n`n# 简体中文")
if ($zhStart -lt 0) { throw 'Could not find the Chinese section marker (--- then # 简体中文)' }
switch ($Language) {
    'en' { $text = $text.Substring(0, $zhStart).TrimEnd() + "`n" }
    'zh' { $text = $text.Substring($zhStart + 4).TrimEnd() + "`n" }
}

# ---- platform-only removals that must happen before the image rewrite, because
#      those elements reference images that have no CDN URL (the project icon) ----
if ($Format -eq 'modrinth') {
    # Modrinth supports a subset of HTML (XSS whitelist, so img/p/width are fine), and the
    # README's icon block has no Markdown equivalent because of the 112px width - keep it
    # unless the caller asks for text only.
    if ($NoIcon) {
        $text = [regex]::Replace($text, '(?m)^<p align="left"><img src="[^"]+"[^>]*></p>\n\n', '')
    }
    # anchors on Chinese headings are not guaranteed to resolve on the platform
    $text = [regex]::Replace($text, '(?m)^.*\[English\]\(#voxy-map\).*\[简体中文\]\(#简体中文\).*\n\n', '')
}

# ---- drop individual image blocks (image + the caption line above it) ----
foreach ($drop in $DropImage) {
    $esc = [regex]::Escape($drop)
    $withCaption = '(?ms)^[^\n]*?:\n\n!\[[^\]]*\]\(' + $esc + '\)[^\n]*\n\n'
    $bare = '(?m)^!\[[^\]]*\]\(' + $esc + '\)[^\n]*\n\n'
    if ([regex]::IsMatch($text, $withCaption)) { $text = [regex]::Replace($text, $withCaption, '') }
    elseif ([regex]::IsMatch($text, $bare)) { $text = [regex]::Replace($text, $bare, '') }
    else { throw "-DropImage $drop matched nothing" }
}

# ---- images: ![alt](img/x.png) and <img src="img/x.png" ...> ----
$mdImage = [regex]'(?<lead>!\[[^\]]*\]\()(?<path>img/[^)\s]+)(?<tail>\))'
$htmlImage = [regex]'(?<lead><img\s[^>]*src=")(?<path>img/[^"]+)(?<tail>")'

$script:missing = @()
$rewriteImage = {
    param($match)
    $p = $match.Groups['path'].Value
    if (-not (Test-Path -LiteralPath $p)) { $script:missing += $p }
    if ($script:imageMap.Count -gt 0) {
        if (-not $script:imageMap.ContainsKey($p)) {
            throw "no URL mapped for $p - add it to the image map or remove it with -DropImage"
        }
        $url = $script:imageMap[$p]
    } else {
        $url = $base + '/' + $p.Substring(4)
    }
    return $match.Groups['lead'].Value + $url + $match.Groups['tail'].Value
}

$imageRefs = $mdImage.Matches($text).Count + $htmlImage.Matches($text).Count
$distinct = $mdImage.Matches($text) + $htmlImage.Matches($text) |
    ForEach-Object { $_.Groups['path'].Value } | Sort-Object -Unique
$text = $mdImage.Replace($text, $rewriteImage)
$text = $htmlImage.Replace($text, $rewriteImage)

# ---- optional: the screenshots live in the platform gallery instead ----
if ($NoScreenshots) {
    $before = $text.Length
    $text = [regex]::Replace($text, '(?ms)^## Screenshots\n.*?(?=^## )', '')
    $text = [regex]::Replace($text, '(?ms)^## 截图\n.*?(?=^## )', '')
    if ($text.Length -eq $before) { throw '-NoScreenshots was requested but no screenshot section matched' }
    $text = $text.TrimEnd() + "`n"
}

# ---- optional: no images at all ----
if ($NoImages) {
    $before = $text.Length
    $text = [regex]::Replace($text, '(?m)^!\[[^\]]*\]\([^)]*\)[ \t]*\n\n', '')
    $text = [regex]::Replace($text, '(?m)^<p align="left"><img[^>]*></p>[ \t]*\n\n', '')
    if ($text.Length -eq $before) { throw '-NoImages was requested but no image line matched' }
    $text = $text.TrimEnd() + "`n"
}

# ---- repository-relative document links -> absolute blob URLs ----
$docLinks = 0
$docPattern = [regex]'\]\((?<path>(?:TECHNICAL\.md|LICENSE)(?:#[^)\s]+)?)\)'
$text = $docPattern.Replace($text, {
    param($match)
    $script:docLinks++
    $match.Value.Replace("]($($match.Groups['path'].Value))", "]($RepoBase/$($match.Groups['path'].Value))")
})

if ($Format -eq 'modrinth') {
    # download from the platform, not from GitHub releases
    $text = $text.Replace(
        '- Download the matching jar from [Releases](https://github.com/Tsutsutsuu/voxy-map/releases), drop it into',
        '- Download the matching jar from the **Versions** tab above, drop it into')
    $text = $text.Replace(
        '- 从 [Releases](https://github.com/Tsutsutsuu/voxy-map/releases) 下载对应 jar，放进',
        '- 从上方 **Versions** 标签下载对应 jar，放进')
}

$leftRelative = [regex]::Matches($text, '(?<![\w./-])src="img/|\]\((?:img|TECHNICAL\.md|LICENSE)').Count
$finalImages = [regex]::Matches($text, '!\[[^\]]*\]\((?<url>[^)\s]+)\)|<img\s[^>]*src="(?<url>[^"]+)"')

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$outPath = Join-Path $OutDir $OutFile
[System.IO.File]::WriteAllText($outPath, $text)

Write-Host "format: $Format  language: $Language  screenshots: $(if ($NoScreenshots) { 'removed' } else { 'in description' })  images: $(if ($NoImages) { 'none' } else { 'inline' })"
Write-Host "source images seen: $imageRefs reference(s), $($distinct.Count) distinct"
Write-Host "images in output: $($finalImages.Count)$(if ($script:imageMap.Count -gt 0) { " (mapped: $($script:imageMap.Count))" } else { " (base: $base/)" })"
Write-Host "document links absolutised: $docLinks"
Write-Host "repository-relative references left: $leftRelative (should be 0)"
if ($script:missing.Count -gt 0) {
    Write-Warning "referenced but missing on disk: $(($script:missing | Sort-Object -Unique) -join ', ')"
}
Write-Host "wrote $outPath ($([math]::Round((Get-Item -LiteralPath $outPath).Length / 1KB)) KiB)"

#requires -Version 7.0
<#
.SYNOPSIS
    Turns README.md into a copy that can be pasted into Modrinth (or another mod
    platform) with working images and links.

.DESCRIPTION
    GitHub resolves `img/x.png` against the repository, but a Modrinth or
    CurseForge description is rendered on the platform domain, so repository-relative
    paths break there. This script rewrites every image reference to <BaseUrl>/x.png
    and, for -Format modrinth, also:

      * points TECHNICAL.md / LICENSE links at the GitHub blob URLs
      * drops the HTML icon block (Modrinth shows the project icon already)
      * drops the `[English](#...) | [简体中文](#...)` anchor line (platform anchors
        for Chinese headings are not guaranteed)
      * tells readers to use the platform's Versions tab instead of GitHub Releases

    -Language picks one half of the bilingual README, and -NoScreenshots drops the
    screenshot section for platforms where the screenshots live in the project
    gallery instead of the description (Modrinth serves gallery images from its own
    CDN, so they load everywhere).

    Note on image hosting: Modrinth only proxies domains that are NOT on its bypass
    list. raw.githubusercontent.com, github.io and i.imgur.com are on that list
    (verified on live project pages), so those load directly from origin and are
    unreliable in mainland China. An unknown host (for example your own bucket
    domain) is rewritten to wsrv.nl and therefore works there.

.EXAMPLE
    pwsh -File tools/platform-readme.ps1 -Language en -NoScreenshots -OutFile description-en.md
    # English-only Modrinth description, visuals live in the project gallery

.EXAMPLE
    pwsh -File tools/platform-readme.ps1 -Format plain -OutFile readme-raw.md
    # only the image URLs are rewritten, everything else is left alone
#>
param(
    [ValidateSet('modrinth', 'plain')]
    [string]$Format = 'modrinth',
    [ValidateSet('all', 'en', 'zh')]
    [string]$Language = 'all',
    [switch]$NoScreenshots,
    [switch]$NoImages,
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
    if ($Language -ne 'all' -or $NoScreenshots) { $OutFile = $OutFile -replace '\.md$', '-trimmed.md' }
}

$text = [System.IO.File]::ReadAllText((Resolve-Path -LiteralPath $Readme)).Replace("`r`n", "`n")

# ---- language halves: the Chinese half starts at the `---` before `# 简体中文` ----
$zhStart = $text.IndexOf("---`n`n# 简体中文")
if ($zhStart -lt 0) { throw 'Could not find the Chinese section marker (--- then # 简体中文)' }
switch ($Language) {
    'en' { $text = $text.Substring(0, $zhStart).TrimEnd() + "`n" }
    'zh' { $text = $text.Substring($zhStart + 4).TrimEnd() + "`n" }
}

# ---- images: ![alt](img/x.png) and <img src="img/x.png" ...> ----
$mdImage = [regex]'(?<lead>!\[[^\]]*\]\()(?<path>img/[^)\s]+)(?<tail>\))'
$htmlImage = [regex]'(?<lead><img\s[^>]*src=")(?<path>img/[^"]+)(?<tail>")'

$script:missing = @()
$rewriteImage = {
    param($match)
    $p = $match.Groups['path'].Value
    if (-not (Test-Path -LiteralPath $p)) { $script:missing += $p }
    return $match.Groups['lead'].Value + $base + '/' + $p.Substring(4) + $match.Groups['tail'].Value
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

# ---- optional: no images at all (everything lives in the platform gallery) ----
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
    # the platform shows the project icon itself
    $text = [regex]::Replace($text, '(?m)^<p align="left"><img src="[^"]+"[^>]*></p>\n\n', '')
    # anchors on Chinese headings are not guaranteed to resolve on the platform
    $text = [regex]::Replace($text, '(?m)^.*\[English\]\(#voxy-map\).*\[简体中文\]\(#简体中文\).*\n\n', '')
    # download from the platform, not from GitHub releases
    $text = $text.Replace(
        '- Download the matching jar from [Releases](https://github.com/Tsutsutsuu/voxy-map/releases), drop it into',
        '- Download the matching jar from the **Versions** tab above, drop it into')
    $text = $text.Replace(
        '- 从 [Releases](https://github.com/Tsutsutsuu/voxy-map/releases) 下载对应 jar，放进',
        '- 从上方 **Versions** 标签下载对应 jar，放进')
}

$leftRelative = [regex]::Matches($text, '(?<![\w./-])src="img/|\]\((?:img|TECHNICAL\.md|LICENSE)').Count

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$outPath = Join-Path $OutDir $OutFile
[System.IO.File]::WriteAllText($outPath, $text)

$finalImages = [regex]::Matches($text, '!\[[^\]]*\]\((?<url>[^)\s]+)\)|<img\s[^>]*src="(?<url>[^"]+)"')
Write-Host "format: $Format  language: $Language  screenshots: $(if ($NoScreenshots) { 'gallery (removed)' } else { 'in description' })  images: $(if ($NoImages) { 'none' } else { 'inline' })"
Write-Host "source images seen: $imageRefs reference(s), $($distinct.Count) distinct (base: $base/)"
Write-Host "images left in output: $($finalImages.Count)"
Write-Host "document links absolutised: $docLinks"
Write-Host "repository-relative references left: $leftRelative (should be 0)"
if ($script:missing.Count -gt 0) {
    Write-Warning "referenced but missing on disk: $(($script:missing | Sort-Object -Unique) -join ', ')"
}
Write-Host "wrote $outPath ($([math]::Round((Get-Item -LiteralPath $outPath).Length / 1KB)) KiB)"

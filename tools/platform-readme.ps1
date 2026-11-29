#requires -Version 7.0
<#
.SYNOPSIS
    Turns README.md into a copy whose image links are absolute, so it can be pasted
    into Modrinth / CurseForge / any other mod platform that does not render
    repository-relative paths.

.DESCRIPTION
    GitHub renders `img/x.png` relative to the repository, but a Modrinth or
    CurseForge description is rendered on their own domain, so the same markdown
    shows broken images there. This script rewrites every image reference to
    <BaseUrl>/x.png and writes the result to a file you can paste as-is.

    Modrinth proxies externally hosted images through wsrv.nl, so a GitHub raw URL
    is enough there; CurseForge serves its own gallery CDN, so point -BaseUrl at
    whatever host you decide to use for inline images.

.EXAMPLE
    pwsh -File tools/platform-readme.ps1
    # doc/platform/readme-modrinth.md with raw.githubusercontent.com links

.EXAMPLE
    pwsh -File tools/platform-readme.ps1 -BaseUrl 'https://cdn.example.com/voxymap'
#>
param(
    [string]$Readme = 'README.md',
    [string]$BaseUrl = 'https://raw.githubusercontent.com/Tsutsutsuu/voxy-map/main/img',
    [string]$OutDir = 'doc/platform',
    [string]$OutFile = 'readme-modrinth.md'
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $Readme)) { throw "README not found: $Readme" }
$base = $BaseUrl.TrimEnd('/')
if ($base -notmatch '^https?://') { throw "-BaseUrl must be an absolute http(s) URL, got: $BaseUrl" }

$text = [System.IO.File]::ReadAllText((Resolve-Path -LiteralPath $Readme)).Replace("`r`n", "`n")

# ![alt](img/x.png)  and  <img src="img/x.png" ...>
$mdPattern = [regex]'(?<lead>!\[[^\]]*\]\()(?<path>img/[^)\s]+)(?<tail>\))'
$htmlPattern = [regex]'(?<lead><img\s[^>]*src=")(?<path>img/[^"]+)(?<tail>")'

$script:missing = @()
$rewrite = {
    param($match)
    $p = $match.Groups['path'].Value
    if (-not (Test-Path -LiteralPath $p)) { $script:missing += $p }
    return $match.Groups['lead'].Value + $base + '/' + $p.Substring(4) + $match.Groups['tail'].Value
}

$before = ($mdPattern.Matches($text).Count + $htmlPattern.Matches($text).Count)
$unique = $mdPattern.Matches($text) + $htmlPattern.Matches($text) |
    ForEach-Object { $_.Groups['path'].Value } | Sort-Object -Unique
$text = $mdPattern.Replace($text, $rewrite)
$text = $htmlPattern.Replace($text, $rewrite)
$after = ($mdPattern.Matches($text).Count + $htmlPattern.Matches($text).Count)

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$outPath = Join-Path $OutDir $OutFile
[System.IO.File]::WriteAllText($outPath, $text)

Write-Host "rewrote $before image reference(s) -> $base/"
Write-Host "relative references left: $after (should be 0)"
Write-Host "distinct images: $($unique.Count)"
if ($script:missing.Count -gt 0) {
    Write-Warning "referenced but missing on disk: $($script:missing -join ', ')"
}
Write-Host "wrote $outPath ($([math]::Round((Get-Item -LiteralPath $outPath).Length / 1KB)) KiB)"

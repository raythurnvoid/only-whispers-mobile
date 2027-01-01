#requires -Version 7.3
param(
  [Parameter(Mandatory)][string]$Apk,
  [Parameter(Mandatory)][string]$BuildTools,
  [Parameter(Mandatory)][string]$Notes,
  # The checkout of the commit in the APK, when it is not the one of this script.
  [string]$Checkout = (Split-Path -Parent $PSScriptRoot),
  [switch]$DraftOnly
)
$ErrorActionPreference = 'Stop'
$repo = 'raythurnvoid/only-whispers-mobile'
$root = (Resolve-Path -LiteralPath $Checkout).Path
$apk = (Resolve-Path -LiteralPath $Apk).Path
$notes = (Resolve-Path -LiteralPath $Notes).Path

function Invoke-ReleaseGh {
  & gh @args
  if ($LASTEXITCODE) { throw 'GitHub command failed. Check the release state before continuing.' }
}

function Read-ReleaseApk([string]$File) {
  $result = & java -jar "$BuildTools/lib/apksigner.jar" verify --print-certs $File
  $cert = @($result | Select-String 'certificate SHA-256 digest:')
  if ($LASTEXITCODE -or $cert.Count -ne 1 -or
      $cert[0].Line.Split(' ')[-1] -ne '4f8d021269790d1c4e3e6587de1cd1605abb83c488244e5cffecaeb19b0627cf') {
    throw 'Wrong Android signer or invalid signature.'
  }
  $info = & "$BuildTools/aapt2.exe" dump badging $File
  if ($LASTEXITCODE -or $info -contains 'application-debuggable' -or
      $info[0] -notmatch "^package: name='com\.raythurnvoid\.onlywhispers' versionCode='(\d+)' versionName='(\d+\.\d+\.\d+)'") {
    throw 'Expected a regular Only Whispers APK.'
  }
  [pscustomobject]@{ Code = [int]$Matches[1]; Version = $Matches[2] }
}

$head = git -C $root rev-parse --verify HEAD
if ($LASTEXITCODE) { throw 'Missing commit.' }
$changes = git -C $root status --porcelain
if ($LASTEXITCODE -or $changes) { throw 'Dirty checkout.' }
$app = Read-ReleaseApk $apk
$version = $app.Version
$tag = "v$version"
$name = "Only-Whispers-$version.apk"
$build = Get-Content -LiteralPath "$root/app/build.gradle.kts" -Raw
if ((Split-Path -Leaf $apk) -cne $name -or $build -notmatch "(?m)^\s*versionCode = $($app.Code)\s*$" -or
    !$build.Contains('versionName = "' + $version + '"')) { throw 'APK and source versions must match.' }
$zip = [IO.Compression.ZipFile]::OpenRead($apk)
try {
  $entry = $zip.GetEntry('META-INF/version-control-info.textproto')
  if (!$entry) { throw 'Missing Git revision in APK.' }
  $reader = [IO.StreamReader]::new($entry.Open())
  try { $source = $reader.ReadToEnd() } finally { $reader.Dispose() }
} finally { $zip.Dispose() }
if ($source -notmatch "(?m)^\s*revision: `"$head`"\s*$") { throw 'The APK was not built from this commit.' }
$local = git -C $root tag --list $tag
if ($LASTEXITCODE -or $local) { throw 'Tag already exists locally.' }
if ((Invoke-ReleaseGh api "repos/$repo" --jq .visibility) -ne 'public' -or
    (Invoke-ReleaseGh api "repos/$repo/compare/$head...main" --jq .status) -notin 'identical', 'ahead') {
  throw 'Expected a commit of public main.'
}
$tags = Invoke-ReleaseGh api "repos/$repo/git/matching-refs/tags/$tag" --jq '.[].ref'
$releases = Invoke-ReleaseGh api "repos/$repo/releases?per_page=100" --paginate --jq '.[] | [.tag_name,.draft] | @tsv'
if ($tags -contains "refs/tags/$tag" -or ($releases -match "^$([regex]::Escape($tag))\s")) {
  throw 'Tag or release already exists on GitHub.'
}

$check = Join-Path (Split-Path -Parent $apk) "check-$([guid]::NewGuid())"
New-Item -ItemType Directory -Path $check | Out-Null
$last = $releases | Where-Object { $_ -match '\sfalse$' } | Select-Object -First 1
$previousCode = 9 # Last private release.
if ($last) {
  $previous = $last.Split("`t")[0]
  Invoke-ReleaseGh release download $previous --repo $repo --pattern '*.apk' --output "$check/previous.apk"
  $previousCode = (Read-ReleaseApk "$check/previous.apk").Code
}
if ($app.Code -le $previousCode) { throw 'Increase the Android version code.' }
$hash = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
Set-Content -LiteralPath "$apk.sha256" -Encoding ascii -Value "$hash  $name"
Invoke-ReleaseGh release create $tag --repo $repo --draft --target $head --title "Only Whispers for Android $version" --notes-file $notes
Invoke-ReleaseGh release upload $tag $apk "$apk.sha256" --repo $repo
Invoke-ReleaseGh release download $tag --repo $repo --dir $check --pattern $name --pattern "$name.sha256"
if ((Get-FileHash -LiteralPath "$check/$name").Hash -ne $hash -or
    (Get-FileHash -LiteralPath "$check/$name.sha256").Hash -ne (Get-FileHash -LiteralPath "$apk.sha256").Hash) {
  throw 'Downloaded files differ. Leave the draft unpublished.'
}
$target = Invoke-ReleaseGh release view $tag --repo $repo --json 'targetCommitish,isDraft' --jq 'select(.isDraft) | .targetCommitish'
if ($target -ne $head) { throw 'Unexpected draft target.' }
Write-Output "Verified $tag at $head, SHA-256 $hash"
if (!$DraftOnly) { Invoke-ReleaseGh release edit $tag --repo $repo --draft=false --latest }

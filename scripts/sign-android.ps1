# Keep the same signing key so Android can update the app and keep its pairing.
param(
  [Parameter(Mandatory)][string]$Apk,
  [Parameter(Mandatory)][string]$OutputApk,
  [Parameter(Mandatory)][string]$BuildTools,
  # Only for the test build that plays a made-up sentence.
  [switch]$MadeUpSound
)
$ErrorActionPreference = 'Stop'
$inputPath = (Resolve-Path -LiteralPath $Apk).Path
$outputPath = [IO.Path]::GetFullPath($OutputApk)
if (Test-Path -LiteralPath $outputPath) { throw 'Choose a new output file.' }
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead($inputPath)
try { $hasSound = $zip.Entries.FullName -contains 'speech.pcm' } finally { $zip.Dispose() }
if ($hasSound -ne $MadeUpSound) { throw 'The made-up sentence (speech.pcm) must be only in the test build, and the test build needs -MadeUpSound.' }
$signer = (Resolve-Path -LiteralPath (Join-Path $BuildTools 'lib/apksigner.jar')).Path
$java = (Get-Command java.exe).Source
$directory = Join-Path $env:LOCALAPPDATA 'OnlyWhispersMobileSigning'
$key = Join-Path $directory 'only-whispers-mobile.p12'
$protected = Join-Path $directory 'password.dpapi'
if (!(Test-Path -LiteralPath $key)) { throw 'The signing key is missing. Restore the original key before signing.' }
$secret = ConvertTo-SecureString ([IO.File]::ReadAllText($protected))
try {
  $env:ONLY_WHISPERS_APK_PASSWORD = [Net.NetworkCredential]::new('', $secret).Password
  & $java -jar $signer sign --ks $key --ks-key-alias only-whispers-mobile --ks-pass env:ONLY_WHISPERS_APK_PASSWORD --out $outputPath $inputPath
  if ($LASTEXITCODE) { throw 'Could not sign the APK.' }
  & $java -jar $signer verify --verbose --print-certs $outputPath
  if ($LASTEXITCODE) { throw 'APK verification failed.' }
} finally {
  Remove-Item Env:ONLY_WHISPERS_APK_PASSWORD -ErrorAction SilentlyContinue
  $secret.Dispose()
}

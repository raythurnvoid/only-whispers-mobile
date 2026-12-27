#requires -Version 7.3
$ErrorActionPreference = 'Stop'

# Read the real call as PowerShell sees it, without running a release.
$script = Get-Command "$PSScriptRoot/release-android.ps1"
$view = $script.ScriptBlock.Ast.Find({
  param($command)
  $command -is [System.Management.Automation.Language.CommandAst] -and
    $command.GetCommandName() -eq 'Invoke-ReleaseGh' -and
    $command.CommandElements[2].Extent.Text -eq 'view'
}, $true)
$index = [array]::IndexOf($view.CommandElements.Extent.Text, '--json')
if ($index -lt 0) { throw 'Missing --json in the draft check.' }
$fields = $view.CommandElements[$index + 1].SafeGetValue()
if ($fields -isnot [string] -or $fields -cne 'targetCommitish,isDraft') {
  throw 'The draft check must pass targetCommitish,isDraft as one string to gh.'
}
Write-Output 'PASS The draft check passes one field list to gh.'

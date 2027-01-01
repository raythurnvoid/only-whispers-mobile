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

# GitHub compares the commit with main. "ahead" means that main has it and newer commits.
$check = $script.ScriptBlock.Ast.Find({
  param($part)
  $part -is [System.Management.Automation.Language.IfStatementAst] -and
    $part.Clauses[0].Item1.Extent.Text.Contains('/compare/')
}, $true)
$repo = 'owner/app'
$head = 'abc'
function Invoke-ReleaseGh { if ($args[1] -eq 'repos/owner/app/compare/abc...main') { $state } else { 'public' } }
foreach ($state in 'identical', 'ahead', 'behind', 'diverged') {
  $accepted = try { & ([scriptblock]::Create($check.Extent.Text)); $true } catch { $false }
  if ($accepted -ne ($state -in 'identical', 'ahead')) { throw "Wrong answer for a commit when main is $state." }
}
Write-Output 'PASS Only a commit of public main can be released.'

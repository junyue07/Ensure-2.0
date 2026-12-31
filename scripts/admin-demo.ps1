#requires -Version 7.2
[CmdletBinding()]
param(
    [ValidateSet('All','Build','Init','Start','Login','Sites','PublishDemo','MaskingDemo','Verify','StopAdmin','Stop')]
    [string]$Action='All',
    [string]$Jdk=$env:JAVA_HOME,
    [string]$DjlCache=$env:DJL_CACHE_DIR,
    [string]$Repository
)
$ErrorActionPreference='Stop'
$oldHome=$env:JAVA_HOME
$oldPath=$env:Path
Push-Location (Split-Path $PSScriptRoot)
try {
    if (!$IsWindows) {throw 'Windows DPAPI required'}
    if (!$PSBoundParameters.ContainsKey('Jdk') -and (Test-Path 'G:\JDK21\bin\java.exe')) { $Jdk='G:\JDK21' }
    if ($Jdk) { $env:JAVA_HOME=$Jdk; $env:Path="$Jdk\bin;$oldPath" }
    if (!$DjlCache) { $DjlCache='ml/runs/onnx-11c/djl' }
    if ($Action -in 'Build','All') {
        & "$PSScriptRoot/education-demo.ps1" Build -Mode C -Jdk $Jdk -Repository $Repository
        if ($Action -eq 'Build') {return}
    }
    $dir=if ($Action -eq 'Verify') {'runtime/console-verify'} else {'runtime/console-demo'}
    $vault="$dir/clients.xml"
    if ($Action -in 'Init','All','Verify' -and !(Test-Path $vault)) {
        if ((Test-Path $dir) -and (Get-ChildItem $dir -Force)) {throw 'Preserve and inspect existing directory'}
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
        $sid=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value
        icacls $dir /inheritance:r /grant:r "*$($sid):(OI)(CI)F" | Out-Null
        if ($LASTEXITCODE) {throw 'Cannot restrict credentials'}
        $names=@('console','security','audit')
        foreach ($s in 'education','research') {
            foreach ($n in 'student01','teacher01','member01','member02','admin01') { $names+="$s-$n" }
        }
        $client=@{}
        foreach ($n in $names) {
            $secret=[Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
            $client[$n]=ConvertTo-SecureString $secret -AsPlainText -Force
        }
        $client | Export-Clixml $vault
    }
    $plain=@{}
    if ($Action -notin 'Stop','StopAdmin') {
        (Import-Clixml $vault).GetEnumerator() | ForEach-Object {
            $plain[$_.Key]=[Net.NetworkCredential]::new('', $_.Value).Password
        }
    }
    ($plain | ConvertTo-Json -Compress) | python -X utf8 scripts/admin_demo.py $Action $dir $DjlCache
    if ($LASTEXITCODE) {throw 'Admin demo failed. See private logs.'}
} finally {
    $env:JAVA_HOME=$oldHome
    $env:Path=$oldPath
    Pop-Location
}

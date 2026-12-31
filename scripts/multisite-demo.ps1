#requires -Version 7.2
[CmdletBinding()]
param(
    [ValidateSet('All','Build','Init','Start','Sites','Compare','Verify','Benchmark','Stop')]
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
    $dir='config/local/multisite'
    $vault="$dir/clients.xml"
    if ($Action -in 'Build','All') {
        & "$PSScriptRoot/education-demo.ps1" Build -Mode C -Jdk $Jdk -Repository $Repository
        if ($Action -eq 'Build') { return }
    }
    if ($Action -in 'Init','All' -and !(Test-Path $vault)) {
        if ((Test-Path $dir) -and (Get-ChildItem $dir -Force)) { throw 'Restore existing initialization first' }
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
        $sid=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value
        icacls $dir /inheritance:r /grant:r "*$($sid):(OI)(CI)F" | Out-Null
        if ($LASTEXITCODE) { throw 'Cannot restrict local credentials' }
        $client=@{}
        foreach ($site in 'education','research') {
            foreach ($name in 'student01','teacher01','member01','member02','admin01') {
                $secret=[Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
                $client["$site-$name"]=ConvertTo-SecureString $secret -AsPlainText -Force
            }
        }
        $client | Export-Clixml $vault
    }
    $plain=@{}
    if ($Action -in 'Init','All','Compare','Verify','Benchmark') {
        (Import-Clixml $vault).GetEnumerator() | ForEach-Object {
            $plain[$_.Key]=[Net.NetworkCredential]::new('', $_.Value).Password
        }
    }
    ($plain | ConvertTo-Json -Compress) | python -X utf8 scripts/multisite_demo.py $Action $DjlCache
    if ($LASTEXITCODE) {throw 'Multisite demo failed. See local logs.'}
} finally {
    $env:JAVA_HOME=$oldHome
    $env:Path=$oldPath
    Pop-Location
}

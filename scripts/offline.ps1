#requires -Version 7.2
[CmdletBinding()]
param(
    [ValidateSet('Prepare','Check','Start','Status','Verify','Compare','Stop','SetupUser','Measure','Quick','Full')]
    [string]$Action='Check',
    [switch]$Auto,
    [string]$Destination,
    [string]$BuildRoot,
    [string]$Jdk=$env:JAVA_HOME
)
$ErrorActionPreference='Stop'
if (!$IsWindows -or ![Environment]::Is64BitProcess) {throw '需要 Windows 64 位和 PowerShell 7'}
$oldPath=$env:Path
$oldJava=$env:JAVA_HOME
try {
    if (!$PSBoundParameters.ContainsKey('Jdk') -and (Test-Path 'G:\JDK21\bin\java.exe')) {$Jdk='G:\JDK21'}
    if ($Jdk) {$env:JAVA_HOME=$Jdk; $env:Path="$Jdk\bin;$oldPath"}
    $python=(Get-Command python.exe -CommandType Application | Select-Object -First 1).Source
    if ($Action -eq 'Prepare') {
        if (!$Destination) {throw '请指定新的 -Destination 运行目录'}
        if (!$BuildRoot) {$BuildRoot=Split-Path $PSScriptRoot}
        & $python -B -X utf8 "$PSScriptRoot/offline_pack.py" $Destination $BuildRoot
        if ($LASTEXITCODE) {throw '打包未完成'}
        return
    }
    $entry="$PSScriptRoot/scripts/offline.py"
    if (!(Test-Path $entry)) {throw '请先 Prepare，再使用运行目录中的 ensure.ps1'}
    $state="$PSScriptRoot/state"
    $vault="$state/clients.xml"
    if (!(Test-Path $state)) {
        New-Item -ItemType Directory -Path $state|Out-Null
        $sid=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value
        icacls $state /inheritance:r /grant:r "*$($sid):(OI)(CI)F" | Out-Null
        if ($LASTEXITCODE) {throw '无法限制运行目录访问，请改用本地 NTFS 新目录'}
        New-Item -ItemType File -Path "$state/restricted" | Out-Null
    }
    if (!(Test-Path "$state/restricted")) {throw '运行目录权限初始化不完整'}
    $plain=@{}
    if ($Action -notin 'Check','Stop') {
        if (!(Test-Path $vault) -and $Action -in 'Start','Compare','Quick','Full') {
            if (Test-Path "$state/strict") {throw '原凭据丢失，保留原目录，请准备新副本'}
            $names=@('console')
            foreach ($s in 'education','research') {
                foreach ($n in 'student01','teacher01','member01','member02','admin01') {$names+="$s-$n"}
            }
            $client=@{}
            foreach ($n in $names) {
                $secret=[Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
                $client[$n]=ConvertTo-SecureString $secret -AsPlainText -Force
            }
            $client | Export-Clixml -NoClobber -LiteralPath $vault
        }
        if (Test-Path $vault) {
            (Import-Clixml -LiteralPath $vault).GetEnumerator() | ForEach-Object {
                $plain[$_.Key]=[Net.NetworkCredential]::new('', $_.Value).Password
            }
        }
        if ($Action -eq 'SetupUser') {
            $plain['_newName']=Read-Host '新建管理账号，英文字母开头，3–48 位'
            $secret=Read-Host '登录密码，14–128 字符' -AsSecureString
            $plain['_newSecret']=[Net.NetworkCredential]::new('', $secret).Password
        }
    }
    $opts=@()
    if ($Auto) {
        if ($Action -notin 'Quick','Full') {throw '-Auto 只适用于 Quick 或 Full'}
        $opts+='--auto'
    }
    ($plain | ConvertTo-Json -Compress) | & $python -B -u -X utf8 $entry $Action @opts
    if ($LASTEXITCODE) {throw "$Action 未完成，请核对上方提示与私有日志"}
} finally {
    $env:JAVA_HOME=$oldJava
    $env:Path=$oldPath
}

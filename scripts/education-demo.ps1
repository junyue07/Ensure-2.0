#requires -Version 7.2
[CmdletBinding()]
param(
    [ValidateSet('All','Build','Init','Start','Stop','Compare','Verify','Benchmark','Read','Rebuild','PermissionDemo')]
    [string]$Action='All',
    [ValidateSet('A','B','C')] [string]$Mode='B',
    [string]$ModelDirectory='models',
    [string]$DjlCache=$env:DJL_CACHE_DIR,
    [string]$Jdk=$env:JAVA_HOME,
    [string]$Repository,
    [ValidateSet('student01','teacher01','member01','member02','admin01')] [string]$User='student01',
    [ValidateSet('students','projects')] [string]$Resource='projects',
    [ValidateRange(1,8)] [int]$Size=4
)
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot
$local=Join-Path $root 'config/local/education'
$school=Join-Path $root 'examples/education-server/local'
$vault=Join-Path $local 'clients.xml'

function New-EducationSecrets {
    if (Test-Path $vault) {
        foreach ($file in "$school/accounts.json","$school/service.key","$local/origin.key") {
            if (!(Test-Path $file)) { throw 'Incomplete initialization. Restore the existing files.' }
        }
        if ($Mode -eq 'C' -or (Test-Path "$local/accounts.json")) { return }
        $client=Import-Clixml $vault
        if ($client.ContainsKey('gateway-admin01')) { throw 'Restore the existing local account file.' }
        $scopes=@('gateway')
    } else {
        foreach ($path in $local,$school) {
            if ((Test-Path $path) -and (Get-ChildItem $path -Force)) { throw "Refusing to overwrite local files: $path" }
            New-Item -ItemType Directory -Path $path -Force | Out-Null
            $sid=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value
            icacls $path /inheritance:r /grant:r "*$($sid):(OI)(CI)F" | Out-Null
            if ($LASTEXITCODE) { throw 'Cannot restrict local credentials' }
        }
        $client=@{}
        $scopes=@('customer')
        if ($Mode -ne 'C') { $scopes+='gateway' }
    }
    if ($scopes -contains 'gateway') { $accounts=Get-Content config/accounts.example.json -Raw | ConvertFrom-Json }
    $customer=@{}
    foreach ($scope in $scopes) {
        foreach ($name in @('student01','teacher01','member01','member02','admin01')) {
            $password=[Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
            $client["$scope-$name"]=ConvertTo-SecureString $password -AsPlainText -Force
            $salt=[Security.Cryptography.RandomNumberGenerator]::GetBytes(16)
            $hash=[Security.Cryptography.Rfc2898DeriveBytes]::Pbkdf2($password,$salt,600000,'SHA256',32)
            $encoded=[Convert]::ToBase64String($salt)
            $derived=[Convert]::ToBase64String($hash)
            if ($scope -eq 'customer') {
                $customer[$name]=@{salt=$encoded;verifier=$derived}
            } else {
                $entry=$accounts.users | Where-Object username -eq $name
                $entry | Add-Member -NotePropertyName passwordHash -NotePropertyValue @{
                    algorithm='PBKDF2WithHmacSHA256';iterations=600000;salt=$encoded;derived=$derived
                }
            }
        }
    }
    if ($scopes -contains 'customer') {
        $customer | ConvertTo-Json | Set-Content "$school/accounts.json" -Encoding utf8NoBOM
        $key=[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)).TrimEnd('=').Replace('+','-').Replace('/','_')
        Set-Content "$school/service.key" $key -Encoding ascii
        Set-Content "$local/origin.key" @('http://127.0.0.1:19093',$key) -Encoding ascii
    }
    if ($scopes -contains 'gateway') {
        $accounts | ConvertTo-Json -Depth 8 | Set-Content "$local/accounts.json" -Encoding utf8NoBOM
    }
    $client | Export-Clixml $vault
}

$oldHome=$env:JAVA_HOME
$oldPath=$env:Path
Push-Location $root
try {
    if (!$IsWindows) { throw 'The local credential vault requires Windows DPAPI.' }
    if (!$PSBoundParameters.ContainsKey('Jdk') -and (Test-Path 'G:\JDK21\bin\java.exe')) { $Jdk='G:\JDK21' }
    if ($Jdk) { $env:JAVA_HOME=$Jdk; $env:Path="$Jdk\bin;$oldPath" }
    if ($Action -in 'All','Build') {
        if (!$Repository -and (Test-Path 'G:\MAVEN_REPOSITORY')) { $Repository='G:\MAVEN_REPOSITORY' }
        $opts=@('-gs',"$root/.mvn/central-settings.xml",'-B','-ntp')
        if ($Repository) { $opts+="-Dmaven.repo.local=$Repository" }
        mvn @opts -f examples/education-server/pom.xml clean verify
        if ($LASTEXITCODE) { throw 'School build failed' }
        $profile=if ($Mode -ne 'A') {'-Pai'} else {'-P!ai'}
        mvn @opts $profile clean verify
        if ($LASTEXITCODE) { throw 'Proxy build failed' }
        if ($Action -eq 'Build') { return }
    }
    if ($Action -in 'All','Init') { New-EducationSecrets }
    if (!$DjlCache) { $DjlCache='ml/runs/onnx-11c/djl' }
    $plain=@{}
    if ($Action -in 'All','Read','Compare','Verify','Benchmark','PermissionDemo') {
        (Import-Clixml $vault).GetEnumerator() | ForEach-Object {
            if ($Mode -ne 'C' -or $Action -eq 'Benchmark' -or $_.Key.StartsWith('customer-')) {
                $plain[$_.Key]=[Net.NetworkCredential]::new('', $_.Value).Password
            }
        }
    }
    ($plain | ConvertTo-Json -Compress) | python -X utf8 scripts/education_demo.py $Action $Mode $ModelDirectory $DjlCache $User $Resource $Size
    if ($LASTEXITCODE) { throw 'Education demo failed. Check local logs.' }
} finally {
    $env:JAVA_HOME=$oldHome
    $env:Path=$oldPath
    Pop-Location
}

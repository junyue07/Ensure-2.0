# Windows PowerShell 5.1 / PowerShell 7. Requires the AI jar and local models.
param([ValidateSet('Demo','Init','Start','Compare')][string]$Action = 'Demo')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$cp = 'ensure-proxy/target/test-classes;ensure-proxy/target/ensure-proxy-2.0.0-SNAPSHOT.jar'
$main = 'com.ensure.proxy.AuthDemo'
$secrets = @{}
$credentials = [Collections.Generic.List[string]]::new()

function Invoke-AuthRequest([string]$Method, [string]$Path, [string]$Token, $Payload, [int]$Expected=200) {
    $req = [Net.Http.HttpRequestMessage]::new([Net.Http.HttpMethod]::new($Method), "http://127.0.0.1:18082$Path")
    try {
        if ($Token) { $req.Headers.Authorization = [Net.Http.Headers.AuthenticationHeaderValue]::new('Bearer',$Token) }
        if ($Payload) {
            $req.Content = [Net.Http.StringContent]::new(($Payload | ConvertTo-Json -Compress),[Text.Encoding]::UTF8,'application/json')
        }
        $response = $client.SendAsync($req).GetAwaiter().GetResult()
        try {
            if ([int]$response.StatusCode -ne $Expected) { throw "Unexpected HTTP status $([int]$response.StatusCode) on $Path" }
            $response.Content.ReadAsStringAsync().GetAwaiter().GetResult() | ConvertFrom-Json
        } finally { $response.Dispose() }
    } finally { $req.Dispose() }
}

function Show-AuthComparison {
    $projects = '/api/research/projects'
    $null = Invoke-AuthRequest GET $projects '' $null 401
    foreach ($name in $names) {
        if ($Action -eq 'Compare') {
            $secure = Read-Host -Prompt "$name password" -AsSecureString
            $secret = [Net.NetworkCredential]::new('', $secure).Password
        } else { $secret = $secrets[$name] }
        $login = Invoke-AuthRequest POST '/auth/login' '' @{username=$name;password=$secret}
        $token = $login.accessToken
        if (!$token) { throw 'Login failed' }
        $credentials.Add($token)
        try {
            $me = Invoke-AuthRequest GET '/auth/me' $token
            if ($me.username -ne $name) { throw 'Unexpected identity' }
            $me | ConvertTo-Json -Compress
            (Invoke-AuthRequest GET $projects $token).data | Format-Table projectId,description
            (Invoke-AuthRequest GET '/api/student' $token).data | ConvertTo-Json -Compress
            foreach ($path in '/api/research/export','/api/research/share') {
                $permission = if ($path.EndsWith('export')) {'project.export'} else {'project.share'}
                if ($me.permissions -contains $permission) {
                    $result = Invoke-AuthRequest GET $path $token
                    "$path " + ($result.data | ConvertTo-Json -Compress)
                } else {
                    $null = Invoke-AuthRequest GET $path $token $null 403
                    "$path 403"
                }
            }
        } finally {
            $null = Invoke-AuthRequest POST '/auth/logout' $token
            $null = Invoke-AuthRequest GET $projects $token $null 401
            'Logout verified (401)'
        }
    }
}

Push-Location $root
$previous = @($env:DJL_OFFLINE,$env:RUST_FLAVOR,$env:DJL_CACHE_DIR)
$process = $null
try {
    Add-Type -AssemblyName System.Net.Http
    $env:DJL_OFFLINE = 'true'
    $env:RUST_FLAVOR = 'cpu'
    $env:DJL_CACHE_DIR = Join-Path $root 'ml/runs/onnx-11c/djl'
    if ($Action -eq 'Init') {
        java -cp $cp $main init
        if ($LASTEXITCODE) { throw 'Account initialization failed' }
        return
    }
    if ($Action -eq 'Start') {
        java -cp $cp $main
        if ($LASTEXITCODE) { throw 'Check AI jar, local accounts, ports and models' }
        return
    }
    $names = (Get-Content -Raw -Encoding UTF8 config/accounts.example.json | ConvertFrom-Json).users.username
    if ($Action -eq 'Demo') {
        $si = [Diagnostics.ProcessStartInfo]::new()
        $si.FileName = (Get-Command java.exe).Source
        $si.Arguments = "-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp ""$cp"" $main temporary"
        $si.WorkingDirectory = $root
        $si.UseShellExecute = $false
        $si.CreateNoWindow = $true
        $si.RedirectStandardInput = $si.RedirectStandardOutput = $si.RedirectStandardError = $true
        $si.StandardOutputEncoding = $si.StandardErrorEncoding = [Text.Encoding]::UTF8
        $process = [Diagnostics.Process]::Start($si)
        $log = $process.StandardError.ReadToEndAsync()
        $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
        try {
            foreach ($name in $names) {
                $bytes = [byte[]]::new(24)
                $rng.GetBytes($bytes)
                $secrets[$name] = [Convert]::ToBase64String($bytes)
                $process.StandardInput.WriteLine($secrets[$name])
            }
        } finally { $rng.Dispose() }
        $ready = $process.StandardOutput.ReadLineAsync()
        if (!$ready.Wait(60000) -or $ready.Result -notlike 'READY *') { throw 'Check AI jar, ports and models' }
    }
    $handler = [Net.Http.HttpClientHandler]::new()
    $handler.AllowAutoRedirect = $handler.UseProxy = $handler.UseCookies = $false
    $client = [Net.Http.HttpClient]::new($handler)
    try { Show-AuthComparison } finally { $client.Dispose() }
} finally {
    $env:DJL_OFFLINE,$env:RUST_FLAVOR,$env:DJL_CACHE_DIR = $previous
    Pop-Location
    if ($process) {
        try {
            if (!$process.HasExited) { $process.StandardInput.WriteLine('q'); $process.StandardInput.Close() }
            if (!$process.WaitForExit(30000) -or $process.ExitCode) { throw 'Demo process did not exit cleanly' }
            $logs = $log.Result + $process.StandardOutput.ReadToEnd()
            foreach ($value in (@($secrets.Values) + @($credentials))) {
                if ($logs.Contains($value)) { throw 'Credential found in local logs' }
            }
            if ($logs -match '202300123456|student@example\.com|Authorization:|Bearer |passwordHash') {
                throw 'Unexpected private data in local logs'
            }
            'Demo stopped. No issued credentials found in logs.'
        } finally { $process.Dispose() }
    }
}

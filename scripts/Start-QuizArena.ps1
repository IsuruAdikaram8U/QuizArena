[CmdletBinding(DefaultParameterSetName = 'Start')]
param(
    [Parameter(Mandatory = $true, ParameterSetName = 'Initialize')]
    [switch]$InitializeDatabase,
    [Parameter(ParameterSetName = 'Start')]
    [switch]$Inspector,
    [Parameter(Mandatory = $true, ParameterSetName = 'Reset')]
    [switch]$ResetQuizData,
    [Parameter(Mandatory = $true, ParameterSetName = 'Configure')]
    [switch]$ConfigureDatabase
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$defaultDatabaseUrl = 'jdbc:mysql://127.0.0.1:3306/quizarena'
$databaseProfile = $null
if ([Environment]::OSVersion.Platform -eq [PlatformID]::Win32NT -and $env:LOCALAPPDATA) {
    $databaseProfile = Join-Path $env:LOCALAPPDATA 'QuizArena\database.clixml'
}

function Save-DatabaseProfile([string]$Path, [string]$Url, [PSCredential]$Credential) {
    $directory = Split-Path -Parent $Path
    New-Item -ItemType Directory -Force -Path $directory | Out-Null
    $temporary = Join-Path $directory ("database-" + [Guid]::NewGuid().ToString('N') + '.tmp')
    try {
        [pscustomobject]@{ Url = $Url; Credential = $Credential } |
            Export-Clixml -LiteralPath $temporary
        if ([IO.File]::Exists($Path)) {
            [IO.File]::Replace($temporary, $Path, [NullString]::Value)
        } else {
            [IO.File]::Move($temporary, $Path)
        }
    } finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary }
    }
}

function Reset-LocalQuizData([string[]]$ClientArgs, [string]$Database) {
    $backupDir = Join-Path $repoRoot 'out/database-backups'
    New-Item -ItemType Directory -Path $backupDir -Force | Out-Null
    $stamp = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss')
    $backup = Join-Path $backupDir ("quizarena-" + $stamp + "-" + [Guid]::NewGuid().ToString('N') + '.sql')
    $backupArgs = @($ClientArgs | Where-Object { $_ -notin @('--batch', '--skip-column-names') })
    $backupArgs += @('--single-transaction', '--no-tablespaces', '--no-create-info', '--complete-insert',
        "--result-file=$backup", $Database, 'quizzes', 'questions', 'question_bank', 'quiz_sessions', 'quiz_results')
    & mysqldump @backupArgs
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $backup -PathType Leaf)) {
        throw 'Quiz data was preserved because the backup could not be written.'
    }
    Write-Host "Backup saved to $backup"
    @'
START TRANSACTION;
DELETE FROM quiz_results;
DELETE FROM quiz_sessions;
DELETE FROM question_bank;
DELETE FROM questions;
DELETE FROM quizzes;
COMMIT;
SELECT 'hosts retained', COUNT(*) FROM hosts
UNION ALL SELECT 'saved questions', COUNT(*) FROM question_bank
UNION ALL SELECT 'old quiz questions', COUNT(*) FROM questions
UNION ALL SELECT 'old quizzes', COUNT(*) FROM quizzes
UNION ALL SELECT 'quiz sessions', COUNT(*) FROM quiz_sessions
UNION ALL SELECT 'quiz results', COUNT(*) FROM quiz_results;
'@ | & mysql @ClientArgs "--database=$Database"
    if ($LASTEXITCODE -ne 0) { throw 'The quiz data reset did not complete successfully.' }
}

$localFiles = $null
$settings = @('QUIZ_DB_URL', 'QUIZ_DB_USER', 'QUIZ_DB_PASSWORD', 'QUIZ_LOCAL_HOST',
    'QUIZ_LOCAL_PUBLIC_CERT', 'QUIZ_LOCAL_INSPECTOR', 'QUIZ_TLS_KEYSTORE_PATH',
    'QUIZ_TLS_KEYSTORE_PASSWORD', 'QUIZ_TLS_KEY_PASSWORD', 'MYSQL_PWD')
$original = @{}
foreach ($name in $settings) {
    $original[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}

Push-Location -LiteralPath $repoRoot
try {
    if ($ConfigureDatabase) {
        if (-not $databaseProfile) {
            throw 'Saving the local MySQL login requires a Windows user profile.'
        }
        if (-not $env:QUIZ_DB_URL) { $env:QUIZ_DB_URL = $defaultDatabaseUrl }
        $username = (Read-Host 'MySQL username').Trim()
        if (-not $username) { throw 'Enter a MySQL username.' }
        $password = Read-Host 'MySQL password' -AsSecureString
        if (-not $password.Length) { throw 'Enter a MySQL password.' }
        $credential = [PSCredential]::new($username, $password)
        $env:QUIZ_DB_USER = $credential.UserName
        $env:QUIZ_DB_PASSWORD = $credential.GetNetworkCredential().Password
        & mvn -q compile exec:java '-Dexec.mainClass=com.quizarena.db.DatabaseConnectionCheck' '-Dexec.cleanupDaemonThreads=false'
        if ($LASTEXITCODE -ne 0) {
            throw 'MySQL connection check failed. Re-run -ConfigureDatabase once the connection works.'
        }
        Save-DatabaseProfile $databaseProfile $env:QUIZ_DB_URL $credential
        Write-Host 'MySQL login saved for this Windows user. Run Start-QuizArena.ps1 to open QuizArena.'
        return
    }

    if (-not $InitializeDatabase -and -not $env:QUIZ_DB_USER -and -not $env:QUIZ_DB_PASSWORD -and
            $databaseProfile -and (Test-Path -LiteralPath $databaseProfile -PathType Leaf)) {
        try {
            $saved = Import-Clixml -LiteralPath $databaseProfile
            if ($saved.Url -isnot [string] -or -not $saved.Url -or
                    $saved.Credential -isnot [PSCredential] -or -not $saved.Credential.Password.Length) {
                throw 'Invalid database profile.'
            }
        } catch {
            throw 'The saved MySQL login could not be read. Run Start-QuizArena.ps1 -ConfigureDatabase to replace it.'
        }
        if (-not $env:QUIZ_DB_URL -or $env:QUIZ_DB_URL -ceq $saved.Url) {
            $env:QUIZ_DB_URL = $saved.Url
            $env:QUIZ_DB_USER = $saved.Credential.UserName
            $env:QUIZ_DB_PASSWORD = $saved.Credential.GetNetworkCredential().Password
        }
    }

    if (-not $env:QUIZ_DB_URL) { $env:QUIZ_DB_URL = $defaultDatabaseUrl }
    if ($ResetQuizData) {
        if ($env:QUIZ_DB_URL -notmatch '^jdbc:mysql://(?:127\.0\.0\.1|localhost):3306/quizarena(?:\?.*)?$') {
            throw 'Quiz data reset targets the local quizarena schema on MySQL port 3306.'
        }
        $tcpPort = if ($env:QUIZ_TCP_PORT -match '^[0-9]+$') { [int]$env:QUIZ_TCP_PORT } else { 5000 }
        if (Get-NetTCPConnection -State Listen -LocalPort $tcpPort -ErrorAction SilentlyContinue) {
            throw "Close the running QuizArena host (TCP port $tcpPort) before resetting its quiz data."
        }
    }
    if (-not $env:QUIZ_DB_USER) { $env:QUIZ_DB_USER = Read-Host 'MySQL username' }
    if (-not $env:QUIZ_DB_PASSWORD) {
        $env:QUIZ_DB_PASSWORD = [Net.NetworkCredential]::new(
            '', (Read-Host 'MySQL password' -AsSecureString)
        ).Password
    }

    if ($InitializeDatabase -or $ResetQuizData) {
        if ($env:QUIZ_DB_URL -notmatch '^jdbc:mysql://(?<server>[A-Za-z0-9.-]+)(?::(?<port>[0-9]+))?/(?<schema>[A-Za-z][A-Za-z0-9_]{0,63})(?:\?.*)?$') {
            throw 'Database setup needs a JDBC URL such as jdbc:mysql://127.0.0.1:3306/quizarena.'
        }
        $database = $Matches['schema']
        if ($database -in @('mysql', 'sys', 'information_schema', 'performance_schema')) {
            throw 'Choose a QuizArena application database for initialization.'
        }
        $quotedDatabase = '`' + $database + '`'
        $port = if ($Matches['port']) { $Matches['port'] } else { '3306' }
        $clientArgs = @('--no-defaults', '--protocol=TCP', "--host=$($Matches['server'])", "--port=$port",
            "--user=$env:QUIZ_DB_USER", '--batch', '--skip-column-names')
        $env:MYSQL_PWD = $env:QUIZ_DB_PASSWORD
        try {
            if ($ResetQuizData) {
                Reset-LocalQuizData $clientArgs $database
                return
            }
            $schema = Get-Content -LiteralPath 'sql/schema.sql' -Raw
            ("CREATE DATABASE IF NOT EXISTS $quotedDatabase CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;" +
                "`nUSE $quotedDatabase;`n" + $schema) | & mysql @clientArgs
            if ($LASTEXITCODE -ne 0) { throw 'Could not initialize the QuizArena MySQL schema.' }
            $hostCount = & mysql @clientArgs "--database=$database" --execute "SELECT COUNT(*) FROM hosts"
            if ($LASTEXITCODE -ne 0) { throw 'Could not check the QuizArena host accounts.' }
        } finally {
            [Environment]::SetEnvironmentVariable('MYSQL_PWD', $original['MYSQL_PWD'], 'Process')
        }
        if ("$hostCount".Trim() -eq '0') {
            & mvn compile exec:java "-Dexec.mainClass=com.quizarena.security.HostAccountProvisioner" "-Dexec.args=host-admin"
            if ($LASTEXITCODE -ne 0) { throw 'Could not create the QuizArena host account.' }
        }
        Write-Host 'Database initialization completed. Next, run -ConfigureDatabase with your QuizArena MySQL app login, then run Start-QuizArena.ps1.'
        return
    }

    $tlsRoot = if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'QuizArena\tls' } else { Join-Path $repoRoot 'out' }
    New-Item -ItemType Directory -Path $tlsRoot -Force | Out-Null
    Get-ChildItem -LiteralPath $tlsRoot -Directory -Filter 'local-host-*' -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTimeUtc -lt [DateTime]::UtcNow.AddDays(-1) } |
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue
    $localFiles = Join-Path $tlsRoot ('local-host-' + [Guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $localFiles -Force | Out-Null
    $env:QUIZ_LOCAL_HOST = 'true'
    $env:QUIZ_LOCAL_INSPECTOR = "$([bool]$Inspector)".ToLowerInvariant()
    $env:QUIZ_TLS_KEYSTORE_PATH = Join-Path $localFiles 'server.p12'
    $env:QUIZ_LOCAL_PUBLIC_CERT = Join-Path $localFiles 'server.crt'
    $env:QUIZ_TLS_KEYSTORE_PASSWORD = [Guid]::NewGuid().ToString('N')
    Remove-Item Env:QUIZ_TLS_KEY_PASSWORD -ErrorAction SilentlyContinue

    & keytool -genkeypair -alias quizarena -keyalg RSA -keysize 2048 -validity 2 -storetype PKCS12 `
        -keystore $env:QUIZ_TLS_KEYSTORE_PATH -dname 'CN=localhost' -ext 'SAN=dns:localhost,ip:127.0.0.1' `
        '-storepass:env' QUIZ_TLS_KEYSTORE_PASSWORD -noprompt
    if ($LASTEXITCODE -ne 0) { throw 'Could not create the local Host Console certificate.' }
    & keytool -exportcert -alias quizarena -rfc -keystore $env:QUIZ_TLS_KEYSTORE_PATH `
        '-storepass:env' QUIZ_TLS_KEYSTORE_PASSWORD -file $env:QUIZ_LOCAL_PUBLIC_CERT
    if ($LASTEXITCODE -ne 0) { throw 'Could not export the local Host Console certificate.' }

    Write-Host 'Starting the QuizArena server and Host Console. Sign in with your QuizArena host account.'
    & mvn javafx:run
    if ($LASTEXITCODE -ne 0) { throw 'QuizArena stopped with an error. Check the Maven output above.' }
} finally {
    foreach ($name in $settings) {
        [Environment]::SetEnvironmentVariable($name, $original[$name], 'Process')
    }
    if ($localFiles -and (Test-Path -LiteralPath $localFiles -PathType Container)) {
        foreach ($file in @('server.p12', 'server.crt')) {
            $path = Join-Path $localFiles $file
            if (Test-Path -LiteralPath $path -PathType Leaf) { Remove-Item -LiteralPath $path -Force }
        }
        if (-not (Get-ChildItem -LiteralPath $localFiles -Force)) {
            Remove-Item -LiteralPath $localFiles -Force
        }
    }
    Pop-Location
}

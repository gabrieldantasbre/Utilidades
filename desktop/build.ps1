param(
    [string]$Python = 'python',
    [string]$Maven = 'mvn.cmd',
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$InstallerCompiler
)

$ErrorActionPreference = 'Stop'
$dist = Join-Path $PSScriptRoot 'dist'
$bundle = Join-Path $dist 'PlannerPro'
$stage = Join-Path $dist ('.build-' + [guid]::NewGuid().ToString('N'))
$stagedBundle = Join-Path $stage 'PlannerPro'
$previousBundle = Join-Path $stage 'previous'
$backend = Join-Path $PSScriptRoot 'backend'
$frontend = Join-Path $PSScriptRoot 'frontend'

if (-not $JavaHome) {
    throw 'Informe o caminho do JDK 21 ou superior pelo parametro -JavaHome.'
}
$jlink = Join-Path $JavaHome 'bin\jlink.exe'
if (-not (Test-Path -LiteralPath $jlink -PathType Leaf)) {
    throw 'jlink.exe nao encontrado no JDK informado.'
}
$resolvedParent = (Resolve-Path -LiteralPath $PSScriptRoot).Path
foreach ($directory in @($dist, $bundle)) {
    if (Test-Path -LiteralPath $directory) {
        $item = Get-Item -LiteralPath $directory -Force
        if (($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
            -not $item.FullName.StartsWith($resolvedParent + '\', [StringComparison]::OrdinalIgnoreCase)) {
            throw 'Caminho inesperado para a pasta de saida.'
        }
    }
}
function Assert-BundleClosed {
    if (Get-Process -Name PlannerPro,java,javaw -ErrorAction SilentlyContinue |
        Where-Object { $_.Path -and $_.Path.StartsWith($bundle + '\', [StringComparison]::OrdinalIgnoreCase) }) {
        throw 'Feche a janela do Planner para atualizar o executavel.'
    }
}
Assert-BundleClosed

$previousJavaHome = $env:JAVA_HOME
$env:JAVA_HOME = $JavaHome
try {
    & $Maven -B -ntp -f (Join-Path $backend 'pom.xml') clean package
    if ($LASTEXITCODE) { throw 'A compilacao ou os testes do Java falharam.' }
} finally {
    $env:JAVA_HOME = $previousJavaHome
}

$preserveStage = $false
if (-not (Test-Path -LiteralPath $dist)) {
    New-Item -ItemType Directory -Path $dist | Out-Null
}
New-Item -ItemType Directory -Path $stage | Out-Null
try {
    $pythonArgs = @(
        '-m', 'PyInstaller', '--windowed', '--name', 'PlannerPro',
        '--distpath', $stage, '--workpath', (Join-Path $stage 'work'), '--specpath', $stage,
        '--add-data', ((Join-Path $frontend 'style.qss') + ';.'), (Join-Path $frontend 'main.py')
    )
    & $Python @pythonArgs
    if ($LASTEXITCODE) { throw 'O empacotamento do Python falhou.' }
    Copy-Item -LiteralPath (Join-Path $backend 'target\planner-backend.jar') -Destination $stagedBundle

    $runtimeArgs = @(
        '--add-modules', 'java.se,jdk.unsupported,jdk.crypto.ec,jdk.zipfs',
        '--strip-debug', '--no-header-files', '--no-man-pages', '--output', (Join-Path $stagedBundle 'java')
    )
    & $jlink @runtimeArgs
    if ($LASTEXITCODE) { throw 'A criacao do ambiente Java falhou.' }

    Assert-BundleClosed
    if (Test-Path -LiteralPath $bundle) {
        Move-Item -LiteralPath $bundle -Destination $previousBundle
    }
    try {
        Move-Item -LiteralPath $stagedBundle -Destination $bundle
    } catch {
        if (Test-Path -LiteralPath $previousBundle) {
            $preserveStage = $true
            Move-Item -LiteralPath $previousBundle -Destination $bundle
            $preserveStage = $false
        }
        throw
    }
    if ($InstallerCompiler) {
        & $InstallerCompiler "/DBundleDir=$bundle" (Join-Path $PSScriptRoot 'installer.iss')
        if ($LASTEXITCODE) { throw 'A criacao do instalador falhou.' }
    }
} finally {
    $folder = Get-Item -LiteralPath $stage -Force
    $distPath = (Resolve-Path -LiteralPath $dist).Path
    if (-not $preserveStage -and $folder.FullName -eq $stage -and $folder.Parent.FullName -eq $distPath -and
        -not ($folder.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        Remove-Item -LiteralPath $stage -Recurse -Force
    }
}
Write-Output (Join-Path $bundle 'PlannerPro.exe')

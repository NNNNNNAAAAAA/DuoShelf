$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
$base = Join-Path $PWD '.local\ref'
New-Item -ItemType Directory -Force -Path $base | Out-Null
# Test-only LGPL-3.0-or-later source. Never linked into an Android APK.
$rev = '3c84fd86c0bad908265e84767a8b4921f188663d'
$pkg = Join-Path $base "SMBLibrary-$rev.zip"
if (!(Test-Path -LiteralPath $pkg)) {
    Invoke-WebRequest "https://codeload.github.com/TalAloni/SMBLibrary/zip/$rev" -OutFile $pkg
}
if ((Get-FileHash -LiteralPath $pkg).Hash -ne '6FA7CDB5E0A63DC4CD4B543FB1CB6716E6E0EC05E603845CF58EED057EBB5B39') { throw 'Unexpected SMBLibrary source archive' }
$dir = Join-Path $PWD '.local\fixture'
New-Item -ItemType Directory -Force -Path $dir | Out-Null
$csc = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
# PowerShell 7 embeds Roslyn. Target the Windows .NET Framework so Fixture.exe
# runs without a machine-wide SDK install or changes to the runtime configuration.
function Build-TestLibrary([string]$name,[string[]]$references) {
    $files = $archive.Entries | Where-Object { $_.FullName -like "SMBLibrary-$rev/$name/*.cs" }
    $parse = [Microsoft.CodeAnalysis.CSharp.CSharpParseOptions]::Default.WithPreprocessorSymbols([string[]]@('NET40','NETFRAMEWORK'))
    $trees = [Microsoft.CodeAnalysis.SyntaxTree[]]@(foreach ($file in $files) {
        $reader = [IO.StreamReader]::new($file.Open())
        try { $source = $reader.ReadToEnd() } finally { $reader.Dispose() }
        # The final CHANGE_NOTIFY response needs the originating request ID. Keep the
        # library's own serialization, signing, authentication and transport intact.
        if ($file.FullName.EndsWith('/SMBLibrary/Utilities/SocketUtils.cs')) {
            # No socket reuse in this fixture. On concurrent teardown, .NET Framework
            # can throw in DisconnectEx between Shutdown and Close. Keep those two calls.
            $source = $source.Replace('socket.Disconnect(false);', '')
        } elseif ($file.FullName.EndsWith('/Server/ConnectionState/SMB2AsyncContext.cs')) {
            $source = $source.Replace('public ulong AsyncID;', 'public ulong AsyncID; public ulong OriginalMessageID;')
        } elseif ($file.FullName.EndsWith('/Server/SMB2/ChangeNotifyHelper.cs')) {
            $source = $source -replace '(SMB2AsyncContext asyncContext = state\.CreateAsyncContext\([^\n]+?;)', '$1 asyncContext.OriginalMessageID = request.Header.MessageID;'
            $source = $source.Replace('SMBServer.EnqueueResponse(connection, response);', 'response.Header.MessageID = asyncContext.OriginalMessageID; SMBServer.EnqueueResponse(connection, response);')
            if (([regex]::Matches($source, 'OriginalMessageID')).Count -ne 3) {throw 'Test source layout changed'}
        }
        [Microsoft.CodeAnalysis.CSharp.CSharpSyntaxTree]::ParseText($source, $parse, $file.FullName)
    })
    $refs = [Microsoft.CodeAnalysis.MetadataReference[]]@(foreach ($file in $references) {
        [Microsoft.CodeAnalysis.MetadataReference]::CreateFromFile($file)
    })
    $options = [Microsoft.CodeAnalysis.CSharp.CSharpCompilationOptions]::new([Microsoft.CodeAnalysis.OutputKind]::DynamicallyLinkedLibrary).
        WithConcurrentBuild($false).WithOptimizationLevel([Microsoft.CodeAnalysis.OptimizationLevel]::Release)
    $assembly = [Microsoft.CodeAnalysis.CSharp.CSharpCompilation]::Create($name, $trees, $refs, $options)
    $out = [IO.MemoryStream]::new()
    try {
        $compiled = $assembly.Emit($out)
        if (!$compiled.Success) {
            $compiled.Diagnostics | Where-Object Severity -EQ 'Error' | Select-Object -First 12 | ForEach-Object { Write-Host $_.ToString() }
            throw "Test dependency compilation failed: $name"
        }
        [IO.File]::WriteAllBytes("$dir\$name.dll", $out.ToArray())
    } finally { $out.Dispose() }
}
$refs = @('mscorlib','System','System.Core','System.Xml','System.Data','System.Security','System.Numerics') |
    ForEach-Object { Join-Path (Split-Path $csc) "$_.dll" }
$archive = [IO.Compression.ZipFile]::OpenRead($pkg)
try {
    Build-TestLibrary 'Utilities' $refs
    Build-TestLibrary 'SMBLibrary' ($refs + "$dir\Utilities.dll")
} finally { $archive.Dispose() }
& $csc /nologo /codepage:65001 /optimize+ "/out:$dir\Fixture.exe" "/reference:$dir\SMBLibrary.dll" qa\Fixture.cs qa\Scratch.cs
if ($LASTEXITCODE) {throw 'Fixture compilation failed'}

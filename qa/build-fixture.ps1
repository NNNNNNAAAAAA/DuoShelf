$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
$base = Join-Path $PWD '.local\ref'
New-Item -ItemType Directory -Force -Path $base | Out-Null
$pkg = Join-Path $base 'smbserver.nupkg'
if (!(Test-Path -LiteralPath $pkg)) {
    Invoke-WebRequest 'https://api.nuget.org/v3-flatcontainer/smblibrary/1.5.8.1/smblibrary.1.5.8.1.nupkg' -OutFile $pkg
}
if ((Get-FileHash -LiteralPath $pkg).Hash -ne 'EFF7895157D672C8823D350F0D79514ED8911BDE45C253476EAD61227095D372') { throw 'Unexpected NuGet package' }
if (!(Test-Path -LiteralPath "$base\smbserver")) {
    [IO.Compression.ZipFile]::ExtractToDirectory($pkg,"$base\smbserver")
}
$dir = Join-Path $PWD '.local\fixture'
New-Item -ItemType Directory -Force -Path $dir | Out-Null
Copy-Item -LiteralPath "$base\smbserver\lib\net40\SMBLibrary.dll" -Destination $dir -Force
& "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /codepage:65001 /optimize+ "/out:$dir\Fixture.exe" "/reference:$dir\SMBLibrary.dll" qa\Fixture.cs qa\Scratch.cs
if ($LASTEXITCODE) {throw 'Fixture compilation failed'}

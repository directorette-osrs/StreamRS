$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..')
if (!$env:JAVA_HOME) { $env:JAVA_HOME = "$HOME\.jdks\temurin-11.0.26" }
$openssl = "$env:ProgramFiles\Git\mingw64\bin\openssl.exe"
New-Item -ItemType Directory -Force build | Out-Null
py -3 -m pip install --target build/ws-python aiohttp==3.13.3
if ($LASTEXITCODE) { throw 'Could not install the loopback receiver dependencies.' }
& $openssl req -quiet -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=localhost -addext 'subjectAltName=IP:127.0.0.1' -keyout build/ws-key.pem -out build/ws-cert.pem
if ($LASTEXITCODE) { throw 'Could not generate a loopback certificate.' }
& "$env:JAVA_HOME\bin\keytool.exe" -importcert -noprompt -keystore build/ws-trust.p12 -file build/ws-cert.pem -storepass changeit -alias ([guid]::NewGuid().ToString())
if ($LASTEXITCODE) { throw 'Could not prepare the test trust store.' }
.\gradlew.bat --console=plain "-PruneliteCache=$HOME\.runelite\repository2" test liveCheck
if ($LASTEXITCODE) { throw 'StreamRS verification failed.' }

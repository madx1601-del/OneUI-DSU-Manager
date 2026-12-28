$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$Sdk = "D:\Android\Sdk"
$BuildTools = "$Sdk\build-tools\36.0.0"
$AndroidJar = "$Sdk\platforms\android-36\android.jar"

$Aapt2 = "$BuildTools\aapt2.exe"
$D8 = "$BuildTools\d8.bat"
$ZipAlign = "$BuildTools\zipalign.exe"
$ApkSigner = "$BuildTools\apksigner.bat"
$Javac = "C:\Program Files\Java\jdk-21\bin\javac.exe"
$Jar = "C:\Program Files\Java\jdk-21\bin\jar.exe"
$Keytool = "C:\Program Files\Java\jdk-21\bin\keytool.exe"

$Build = "$Root\build"
$Assets = "$Root\assets"
$OutApk = "$Root\OneUI-DSU-Manager.apk"
$Keystore = "$Root\dsu-debug.keystore"

Write-Host "==> Cleaning build directory..."
if (Test-Path $Build) { Remove-Item -Recurse -Force $Build }
New-Item -ItemType Directory -Force -Path "$Build\helper_cls", "$Build\helper_dex", "$Build\app_cls", "$Build\app_dex", "$Build\gen", "$Build\res_zip", "$Assets" | Out-Null

# 1. Compile root helper dex (assets/dsu_helper.dex)
Write-Host "==> Compiling DsuHelper + PayloadParser -> assets/dsu_helper.dex..."
$XzJar = "$Root\libs\xz-1.10.jar"
$CcJar = "$Root\libs\commons-compress-1.21.jar"
& $Javac --release 11 -cp "$AndroidJar;$XzJar;$CcJar" -d "$Build\helper_cls" `
    "$Root\src\com\oneui\dsumanager\root\PayloadParser.java" `
    "$Root\src\com\oneui\dsumanager\root\DsuHelper.java"
if ($LASTEXITCODE -ne 0) { throw "javac DsuHelper failed" }
$helperClasses = Get-ChildItem -Recurse "$Build\helper_cls" -Filter "*.class" | ForEach-Object { $_.FullName }
& $D8 --min-api 29 --lib $AndroidJar --output "$Build\helper_dex" $helperClasses $XzJar $CcJar
if ($LASTEXITCODE -ne 0) { throw "d8 DsuHelper failed" }
Copy-Item -Force "$Build\helper_dex\classes.dex" "$Assets\dsu_helper.dex"
Copy-Item -Force "$Build\helper_dex\classes.dex" "$Root\app\src\main\assets\dsu_helper.dex"

# 2. Compile & link resources with aapt2
Write-Host "==> Compiling resources with aapt2..."
& $Aapt2 compile --dir "$Root\res" -o "$Build\res_compiled.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

& $Aapt2 link `
    -I $AndroidJar `
    --manifest "$Root\AndroidManifest.xml" `
    --java "$Build\gen" `
    -A $Assets `
    -o "$Build\unsigned.apk" `
    "$Build\res_compiled.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# 3. Compile app sources (MainActivity + R.java)
Write-Host "==> Compiling MainActivity.java -> classes.dex..."
$appSources = @(
    "$Root\src\com\oneui\dsumanager\MainActivity.java"
) + (Get-ChildItem -Recurse "$Build\gen" -Filter "*.java" | ForEach-Object { $_.FullName })
& $Javac --release 11 -cp $AndroidJar -d "$Build\app_cls" $appSources
if ($LASTEXITCODE -ne 0) { throw "javac app failed" }

$appClasses = Get-ChildItem -Recurse "$Build\app_cls" -Filter "*.class" | ForEach-Object { $_.FullName }
& $D8 --min-api 29 --lib $AndroidJar --output "$Build\app_dex" $appClasses
if ($LASTEXITCODE -ne 0) { throw "d8 app failed" }

# 4. Inject classes.dex into APK
Write-Host "==> Packaging classes.dex..."
Push-Location "$Build\app_dex"
& $Jar uf "$Build\unsigned.apk" "classes.dex"
Pop-Location
if ($LASTEXITCODE -ne 0) { throw "jar uf failed" }

# 5. Zipalign
Write-Host "==> Aligning APK..."
& $ZipAlign -f -p 4 "$Build\unsigned.apk" "$Build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

# 6. Generate keystore if missing & sign
if (-not (Test-Path $Keystore)) {
    Write-Host "==> Generating signing keystore..."
    & $Keytool -genkeypair -v -keystore $Keystore -storepass android -alias dsumanager `
        -keypass android -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=OneUI DSU Manager,O=PipaPort,C=IN" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

Write-Host "==> Signing APK..."
& $ApkSigner sign --ks $Keystore --ks-pass pass:android --key-pass pass:android `
    --out $OutApk "$Build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& $ApkSigner verify $OutApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

$info = Get-Item $OutApk
Write-Host "BUILD SUCCESS: $($info.FullName) ($($info.Length) bytes)"

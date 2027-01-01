# 默认只校验清单和摘要。-Online 额外读取公开发布信息，不下载 APK 或操作设备。
param([switch]$Online)
$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$cache = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $HOME '.gradle' }
$modules = Join-Path $cache 'caches/modules-2/files-2.1'
$version = '2.5.0'
$compiler = "$modules/org.jetbrains.kotlin/kotlin-compiler-embeddable/$version"
$pom = [xml](Get-Content "$compiler/*/kotlin-compiler-embeddable-$version.pom" -Raw)
$jars = @(
    (Get-Item "$compiler/*/kotlin-compiler-embeddable-$version.jar").FullName
    (Get-Item "$modules/org.jetbrains/annotations/13.0/*/annotations-13.0.jar").FullName
    foreach ($dep in $pom.project.dependencies.dependency) {
        $name = $dep.artifactId
        $v = $dep.version
        (Get-Item "$modules/$($dep.groupId)/$name/$v/*/$name-$v.jar").FullName
    }
)
$stdlib = (Get-Item "$modules/org.jetbrains.kotlin/kotlin-stdlib/$version/*/kotlin-stdlib-$version.jar").FullName
$json = (Get-Item "$modules/org.json/json/20220320/*/json-20220320.jar").FullName
$classpath = "$stdlib;$json"
$dir = New-Item -ItemType Directory -Path "$project/.stage/release-update-check" -Force
$jar = Join-Path $dir.FullName 'check.jar'
& java -cp ($jars -join ';') org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath $classpath -d $jar "$project/app/src/main/kotlin/dev/asl/ng/ReleaseUpdate.kt" "$PSScriptRoot/ReleaseUpdateCheck.kt"
if ($LASTEXITCODE) { throw "Kotlin compilation failed ($LASTEXITCODE)" }
$options = @()
if ($Online) { $options += '--online' }
& java -cp "$jar;$classpath" dev.asl.ng.ReleaseUpdateCheckKt @options
if ($LASTEXITCODE) { throw "Release update regression failed ($LASTEXITCODE)" }

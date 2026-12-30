# 离线执行纯 Kotlin 日志回归，使用应用构建已缓存的编译器，不启动 Gradle 或设备。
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
$dir = New-Item -ItemType Directory -Path "$project/.stage/package-output-check" -Force
$jar = Join-Path $dir.FullName 'check.jar'
& java -cp ($jars -join ';') org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -classpath $stdlib -d $jar "$project/app/src/main/kotlin/dev/asl/ng/PackageOutput.kt" "$PSScriptRoot/PackageOutputCheck.kt"
if ($LASTEXITCODE) { throw "Kotlin compilation failed ($LASTEXITCODE)" }
& java -cp "$jar;$stdlib" dev.asl.ng.PackageOutputCheckKt
if ($LASTEXITCODE) { throw "PackageOutput regression failed ($LASTEXITCODE)" }

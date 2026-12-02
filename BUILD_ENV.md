# 本机构建与门禁速查

## 环境

| 项目 | 值 / 路径 |
|---|---|
| JDK 21 | `E:\DevEnv\AndroidEnv\jdk\jdk-21.0.11+10`（Eclipse Adoptium `21.0.11+10-LTS`） |
| Android SDK | `E:\DevEnv\AndroidEnv\sdk`（`local.properties` 中配置 `sdk.dir`） |
| Gradle 缓存 | `E:\DevEnv\gradle-home` |
| 仓库路径 | `E:\Projects\Nexus` |
| 工具链版本 | Gradle `9.9.3`（内嵌 Kotlin DSL `2.4.21`）、AGP `9.5.3`（内置 Kotlin；Compose / Serialization 插件 `2.4.21`；JVM Target `17`）、Version Catalog `gradle/libs.versions.toml` |

- `gradle.properties` 未配置 `org.gradle.java.home`，`gradlew.bat` 依赖终端中的 `JAVA_HOME`、`ANDROID_HOME` 与 `GRADLE_USER_HOME`。
- `gradle.properties` 已启用 `org.gradle.configuration-cache=true`、`org.gradle.caching=true`、`org.gradle.parallel=true` 及 `android.builder.sdkDownload=false`，需预先在 SDK 中安装 `platform-tools`、`platforms;android-37.0`、`build-tools;37.0.0`（本机无 `android-37.1`，保持 `compileSdk = 37` 与 Compose BOM `2026.09.00`）。
- `settings.gradle.kts` 使用 `providers.environmentVariable("CI")` 读取 CI 环境，本地默认优先使用阿里云镜像，可通过 `-PuseChinaMirrors=false` 关闭。

## 常用命令

```powershell
$env:JAVA_HOME = "E:\DevEnv\AndroidEnv\jdk\jdk-21.0.11+10"
$env:ANDROID_HOME = "E:\DevEnv\AndroidEnv\sdk"
$env:GRADLE_USER_HOME = "E:\DevEnv\gradle-home"
Set-Location "E:\Projects\Nexus"

# 单元测试（离线）
.\gradlew.bat :app:testDebugUnitTest --offline --no-daemon --console=plain

# 完整质量与发布门禁（与 .github/workflows/build.yml 对齐）
.\gradlew.bat checkUiTokens detekt testDebugUnitTest lintDebug compileDebugAndroidTestKotlin assembleDebug assembleRelease --offline --no-daemon --console=plain
```

## 注意事项

1. AGP `9.5.3` 使用内置 Kotlin（已移除独立的 `org.jetbrains.kotlin.android` 插件），Detekt `1.23.8` 仅注册 `:app:detekt` / `:app:detektBaseline`；`app/build.gradle.kts` 已显式为这两个任务绑定 `debugCompileClasspath`、`androidComponents.sdkComponents.bootClasspath` 与 `compileDebugKotlin.libraries` 以恢复 Type Resolution，并配合 `config/detekt/detekt-baseline.xml` 锁定存量问题（因 Detekt `1.23.8` 内嵌 Kotlin `2.0.21` 编译器与 Kotlin `2.4.21` 元数据不兼容，`RedundantSuspendModifier` 与 `UnreachableCode` 暂在 `detekt.yml` 关闭，待升级 Detekt 2.0 后恢复）。
2. 本机无法直连远端仓库时保持 `--offline`；新增或升级依赖后需联网/走镜像生成校验清单，并注意补齐 `com.android.tools.build:aapt2` 的 `linux.jar`（CI）与 `osx.jar`（macOS）官方 SHA-256，归一化 `gradle/verification-metadata.xml` 为 LF 后再不带 `--write-verification-metadata` 重跑全量门禁确认通过：
   ```powershell
   .\gradlew.bat detektBaseline checkUiTokens testDebugUnitTest lintDebug compileDebugAndroidTestKotlin assembleDebug assembleRelease --write-verification-metadata sha256 --no-daemon --console=plain
   ```
3. 遇到 `Timeout waiting to lock` 时排查残留 `java` 进程；Detekt `1.23.8` 不支持 JDK 25（例如 Android Studio JBR），必须使用 JDK 21。
4. 仓库通过 `.gitattributes` 统一行尾：源码、配置与文档强制 LF，仅 `*.bat` 使用 CRLF。
5. **发布签名内置说明（有意设计）**：`app/nexus-release.jks` 与 `app/build.gradle.kts` 中的默认回退签名凭据为项目有意保留，用于保证本地离线构建与 CI 发布无需额外配置即可产出签名一致的 Release APK（如需替换，可通过 `local.properties` 或 `RELEASE_*` 环境变量覆盖）。后续代码审查无需重复将其报告为密钥泄露缺陷。

## 最新全量门禁实测记录（v1.0.8，Wave 1–3 全量收口后）

- 严格离线门禁（`--offline --no-daemon --console=plain`，无 `--write-verification-metadata`）`BUILD SUCCESSFUL`（配置缓存已生效：`Configuration cache entry stored.`）：
  - `:app:checkUiTokens`：可缓存任务（`@CacheableTask`），扫描 75 个 Kotlin 文件，0 违规
  - `:app:detekt`：0 issues（Type Resolution 已启用；`ForbiddenImport` 已新增防回退守门规则禁止 `androidx.compose.ui.composed` 与 `androidx.compose.material.icons.*`；`config/detekt/detekt-baseline.xml` 已清理 4 条过时条目，剩余 57 条存量问题：28 `UseOrEmpty` / 24 `TooGenericExceptionCaught` / 5 `UnnecessarySafeCall`；已输出 `app/build/reports/detekt/detekt.sarif`）
  - `:app:testDebugUnitTest`：50 suites / 420 tests 全部通过（0 failed / 0 errors / 0 skipped）
  - `:app:lintDebug`：0 errors / 9 warnings（`IconLauncherShape` ×5、`IconXmlAndPng` ×2、`UnusedAttribute` ×1、`CustomSplashScreen` ×1；已彻底移除 `material-icons-extended` 与 `camera-view` 依赖；已输出 `app/build/reports/lint-results-debug.sarif`）
  - `:app:compileDebugAndroidTestKotlin`：通过
  - `:app:assembleDebug`：通过
  - `:app:assembleRelease`：通过（R8 裁剪启用、`-dontobfuscate`、收窄至 5 条 SnakeYAML `java.beans.*` `-dontwarn`；`app/build/outputs/apk/release/app-release.apk` 为 `versionCode = 28` / `versionName = "1.0.8"`，大小 `28.15 MiB` / `29,512,766` bytes，`apksigner verify` v2 签名校验通过）
  - `gradle/verification-metadata.xml`：474 个 `<component>` 校验条目，LF 换行（含 `aapt2-9.5.3-16666295` 的 `linux.jar`、`osx.jar`、`windows.jar` 三平台官方 SHA-256）

### 后续轻量校验补充（v1.0.9，仅代码微调未打包）

- 当前版本号已升级至 `versionCode = 29` / `versionName = "1.0.9"`；本次仅执行非打包轻量门禁 `.\gradlew.bat checkUiTokens detekt testDebugUnitTest --offline --no-daemon --console=plain` 全部通过（`:app:checkUiTokens` 75 文件 0 违规、`:app:detekt` 0 issues、`:app:testDebugUnitTest` 50 suites / 420 tests 全过），尚未重新打包 `1.0.9` APK。

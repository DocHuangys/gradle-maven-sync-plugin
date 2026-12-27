# gradle-maven-sync-plugin

通用的 Gradle 私有 Maven 仓库辅助插件，兼容 **Nexus、Artifactory、Reposilite、Gitea/GitLab Maven Registry** 等任意标准 Maven2 HTTP 私有仓库，解决团队“优先内网拉取 + 外地自动回退公网 + 依赖分仓同步”问题。

## 核心能力

| 插件 ID | 挂载位置 | 职责 |
| :--- | :--- | :--- |
| `io.github.dochuangys.maven-settings` | `settings.gradle.kts` | 自动执行 800ms TCP 快速探测：内网私有仓库可达时置顶为首选源；外地或私服停服时自动回退公网仓库，不中断构建。 |
| `io.github.dochuangys.maven-sync` | 根 `build.gradle.kts` | 支持在 `libs.versions.toml` 的 `[bundles]`（`sync-<mavenName>`）或模块 `build.gradle.kts` 中显式指定 `mavenName`，自动将依赖连同传递依赖、Parent POM、BOM、`.module`（含 KMP `name->url` 映射）按仓增量推送至私有 Maven；当 `gradle/maven-upload.properties` 存在时执行强制 `mavenName` 合法性校验。 |

## 快速接入

### 1. 配置 `gradle.properties`（提交 Git，全员生效）
```properties
# 内网免代理（防止本机 HTTP 代理拦截内网私服）
systemProp.http.nonProxyHosts=localhost|127.0.0.1|192.168.*|10.*
systemProp.https.nonProxyHosts=localhost|127.0.0.1|192.168.*|10.*

# 私有 Maven 公共拉取地址（全工程唯一拉取入口）
mavenSync.publicUrl=http://your-maven-host:8081/repository/maven-public/
```

### 2. 配置 `settings.gradle.kts`
```kotlin
pluginManagement {
    val privateMavenUrl = java.util.Properties().apply {
        settingsDir.resolve("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
    }.getProperty("mavenSync.publicUrl")?.trim()
        ?: providers.gradleProperty("mavenSync.publicUrl").orNull?.trim().orEmpty()
    repositories {
        if (privateMavenUrl.isNotEmpty()) {
            maven {
                name = "PrivatePluginRepo"
                url = uri(privateMavenUrl)
                isAllowInsecureProtocol = privateMavenUrl.startsWith("http://")
                content {
                    includeGroupByRegex("io\\.github\\.dochuangys.*")
                }
            }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("io.github.dochuangys.maven-settings") version "1.0.0"
}
```

### 3. 配置根 `build.gradle.kts`
```kotlin
plugins {
    id("io.github.dochuangys.maven-sync")
}
```

### 4. 配置目标仓库白名单 `gradle/maven-upload.properties`（提交 Git）
只要存在本文件，插件会在配置阶段严格校验所有声明的 `mavenName`，未匹配将立即报错阻断构建：
```properties
repo.maven-thirdparty=http://your-maven-host:8081/repository/maven-thirdparty/
repo.maven-github=http://your-maven-host:8081/repository/maven-github/

# 可选：私有 Gradle 发行包上传仓库地址（raw hosted 仓库）；
# 若远端尚未包含当前项目的 gradle-xx-bin.zip，插件会自动获取并 PUT 推送，成功后打印可替换的 distributionUrl 提示
gradleDist.uploadUrl=http://your-maven-host:8081/repository/gradle-distributions/
```

### 5. 在上传机本机配置 `local.properties`（不提交 Git）
仅负责向私有 Maven 推送依赖的电脑配置凭证与自动同步开关；其他同事无需配置即可正常校验与拉取：
```properties
mavenSync.username=admin
mavenSync.password=your-password
mavenSync.autoSync=true
```

### 6. 指定需要推送的依赖（两种方式，支持混用）

#### 方式一（推荐，零修改子模块 `build.gradle.kts`）：在 `gradle/libs.versions.toml` 的 `[bundles]` 中声明 `sync-<mavenName>`
```toml
[bundles]
sync-maven-github = ["xpopup", "easywindow", "toaster"]
sync-maven-thirdparty = ["lottie", "coil3"]
```

#### 方式二：在子模块 `build.gradle.kts` 中显式传 `mavenName`（免 `import`，优先级高于 `[bundles]`）
```kotlin
dependencies {
    implementation(libs.easywindow, mavenName = "maven-github")
    implementation(libs.lottie, mavenName = "maven-thirdparty", includeTransitive = false)
}
```

### 7. 手动推送命令
```bash
# 增量推送所有已标注依赖及其传递依赖
./gradlew syncDepsToMaven

# 演练统计（不实际上传）
./gradlew syncDepsToMaven -PdryRun=true

# 忽略本地已同步索引，强制向远端核对补传
./gradlew syncDepsToMaven -PforceReupload=true
```

## 插件开发与发布

在本地 `local.properties`（不提交 Git）中配置发布目标仓库与凭证：
```properties
publish.releaseUrl=http://your-maven-host:8081/repository/maven-releases/
publish.snapshotUrl=http://your-maven-host:8081/repository/maven-snapshots/
publish.username=admin
publish.password=your-password
```
执行发布：
```bash
./gradlew publish
```

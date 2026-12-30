# gradle-maven-sync-plugin

A general-purpose Gradle plugin suite for standard Maven2 HTTP private repositories (**Nexus, Artifactory, Reposilite, Gitea/GitLab Maven Registry**, etc.). It enables private-first artifact resolution with automatic public fallback, and incremental multi-repository syncing of dependencies, build plugins, and Gradle wrapper distributions.

## Overview (English)

- **`io.github.dochuangys.maven-settings`** (applied in `settings.gradle.kts`): Reads `publicUrl` from `gradle/maven-upload.properties` (overridable via `local.properties`), performs a fast 800ms TCP reachability probe, and prepends the private repository when reachable or falls back seamlessly to public repositories when offline/off-network. Supports strict private-only mode via `only=true` / `mavenSync.only=true`.
- **`io.github.dochuangys.maven-sync`** (applied in root `build.gradle.kts`): Validates declared `mavenName` targets against `gradle/maven-upload.properties`, and incrementally publishes selected dependencies (declared via `libs.versions.toml` `[bundles]` `sync-<mavenName>` or Kotlin DSL `mavenName` parameter), transitive dependencies (with optional `route.<mavenName>` group routing), build plugins (`pluginsRepo`), and Gradle distributions (`gradleDist.uploadUrl`) via `./gradlew mavenSync`.

```kotlin
// settings.gradle.kts
plugins {
    id("io.github.dochuangys.maven-settings") version "1.0.0"
}

// root build.gradle.kts
plugins {
    id("io.github.dochuangys.maven-sync")
}
```

---

## 中文文档

通用的 Gradle 私有 Maven 仓库辅助插件，兼容 **Nexus、Artifactory、Reposilite、Gitea/GitLab Maven Registry** 等任意标准 Maven2 HTTP 私有仓库，解决团队“优先内网拉取 + 外地自动回退公网 + 依赖/构建插件分仓同步”问题。

## 核心能力

| 插件 ID | 挂载位置 | 职责 |
| :--- | :--- | :--- |
| `io.github.dochuangys.maven-settings` | `settings.gradle.kts` | 读取 `gradle/maven-upload.properties` 中的 `publicUrl`（支持 `local.properties` 覆写/禁用），执行 800ms TCP 快速探测：私服可达时自动置顶为首选源；外地或私服停服时自动回退公网源；可选开启 `only=true` 进入纯私服强制模式。 |
| `io.github.dochuangys.maven-sync` | 根 `build.gradle.kts` | 当 `gradle/maven-upload.properties` 存在时强制校验所有 `mavenName` 合法性；支持通过 `libs.versions.toml` `[bundles]`（`sync-<mavenName>`）或依赖 DSL 参数 `mavenName` 将业务依赖连同传递依赖、Parent POM、BOM、`.module`（含 KMP 映射）按仓增量推送；支持通过 `pluginsRepo` 一键同步全工程构建插件（`[plugins]` / `buildscript` / 编译器与 KAPT/KSP 处理器 / 插件隐式注入伴生库 / AGP `aapt2`）；并支持通过 `gradleDist.uploadUrl` 自动同步 Gradle 发行包。 |

## 快速接入（只需 1 个配置文件 + 2 处插件引入）

### 1. 创建唯一仓库配置文件 `gradle/maven-upload.properties`（提交 Git）
所有拉取地址、推送分仓白名单、构建插件仓库和 Gradle 发行包地址统一收口于此：
```properties
# 公共拉取地址（全员默认生效；本机可在 local.properties 用 mavenSync.publicUrl 覆写或置空禁用）
publicUrl=http://your-maven-host:8081/repository/maven-public/
# 可选：是否强制仅使用私服（清空所有公网源，不再回退公网），默认 false
# only=false

# 分仓推送白名单（只要本文件存在，所有声明的 mavenName 必须在此匹配，否则构建报错）
repo.maven-google=http://your-maven-host:8081/repository/maven-google/
repo.maven-kotlin=http://your-maven-host:8081/repository/maven-kotlin/
repo.maven-jitpack=http://your-maven-host:8081/repository/maven-jitpack/
repo.maven-third=http://your-maven-host:8081/repository/maven-third/
repo.maven-plugins=http://your-maven-host:8081/repository/maven-plugins/

# 可选：传递依赖按 groupId 自动分仓规则（逗号分隔，支持 prefix.* / prefix* / 精确匹配，最长前缀优先）
route.maven-google=androidx.*,com.google.*
route.maven-kotlin=org.jetbrains.kotlin*,org.jetbrains
route.maven-jitpack=com.github.*,com.gitee.*
# 可选：未匹配上述规则的其余传递依赖统一归口仓库（不配则跟随父依赖仓库）
defaultTransitiveRepo=maven-third

# 可选：构建插件（[plugins] / buildscript classpath / 编译器与 KAPT 处理器 / 隐式伴生库 / aapt2）推送的目标仓库
pluginsRepo=maven-plugins
# 可选：构建插件是否应用 route.<mavenName> 分仓规则，默认 false（全部统一放进 pluginsRepo）
# pluginsApplyRoute=false

# 可选：私有 Gradle 发行包上传/检查地址（raw hosted 自动下载并 PUT 推送，raw proxy 自动触发缓存，成功后打印可替换的 distributionUrl 提示）
gradleDist.uploadUrl=http://your-maven-host:8081/repository/gradle-distributions/
```

> 若开发机启用了本地 HTTP 代理，插件会自动将私服主机加入 JVM `nonProxyHosts`，也建议在 `gradle.properties` 中显式配置免代理规则：
> ```properties
> systemProp.http.nonProxyHosts=localhost|127.0.0.1|192.168.*|10.*
> systemProp.https.nonProxyHosts=localhost|127.0.0.1|192.168.*|10.*
> ```

### 2. 在 `settings.gradle.kts` 启用 `maven-settings`
```kotlin
plugins {
    id("io.github.dochuangys.maven-settings") version "1.0.0"
}
```
> 若你将插件自行发布到了公司私有 Maven 而未通过 Gradle Plugin Portal 拉取，只需在 `pluginManagement.repositories` 中额外添加该私有仓库（建议加 `content { includeGroupByRegex("io\\.github\\.dochuangys.*") }` 限定范围）。

### 3. 在根 `build.gradle.kts` 启用 `maven-sync`
```kotlin
plugins {
    id("io.github.dochuangys.maven-sync")
}
```

### 4. 仅在负责上传的电脑配置 `local.properties`（不提交 Git）
其他同事无需配置任何内容即可自动拉取与校验；仅上传机配置凭证与开关：
```properties
mavenSync.username=admin
mavenSync.password=your-password
mavenSync.autoSync=true

# 可选本机覆写项：
# mavenSync.publicUrl=               # 置空可临时禁用本机私服，强制走公网
# mavenSync.only=true                # 本机进入纯私服强制模式（清空公网源，适合纯断网环境或验收私服完整性）
```

### 5. 标注需要推送的依赖（两种方式，支持混用）

> **核心命名对应关系**：**`repo.<名字>` ↔ `sync-<名字>` ↔ `route.<名字>` ↔ `mavenName = "<名字>"`**
>
> | 所在文件 | 写法示例 | 前缀说明 | 对应的 `mavenName` |
> | :--- | :--- | :--- | :--- |
> | `gradle/maven-upload.properties` | `repo.maven-jitpack=http://...` | 固定前缀 `repo.`（标识仓库地址） | `maven-jitpack` |
> | `gradle/maven-upload.properties` | `route.maven-google=androidx.*,com.google.*` | 固定前缀 `route.`（可选，传递依赖按 group 分流） | `maven-google` |
> | `gradle/libs.versions.toml` `[bundles]` | `sync-maven-jitpack = ["xpopup"]` | 固定前缀 `sync-`（标识同步分组） | `maven-jitpack` |
> | 模块 `build.gradle.kts` | `mavenName = "maven-jitpack"` | 无前缀，直接写仓库名 | `maven-jitpack` |
>
> 只要 `gradle/maven-upload.properties` 存在，所有引用到的名称都必须与 `repo.*` 严格一致，未配置会在配置阶段立即报错阻断。

#### 方式一（推荐，不改子模块 `build.gradle.kts`）：在 `gradle/libs.versions.toml` `[bundles]` 中声明 `sync-<mavenName>`
```toml
[bundles]
sync-maven-jitpack = ["xpopup", "easywindow", "toaster"]
sync-maven-third = ["lottie", "coil3"]
```

#### 方式二：在子模块 `build.gradle.kts` 显式传 `mavenName`（免 `import`，优先级高于 `[bundles]`）
```kotlin
dependencies {
    implementation(libs.easywindow, mavenName = "maven-jitpack")
    implementation(libs.lottie, mavenName = "maven-third", includeTransitive = false)
}
```

### 6. 手动推送命令（Gradle 面板分组：`maven-sync`）
```bash
# 增量推送所有已标注依赖、构建插件（若配置 pluginsRepo）及其传递依赖 + 同步 Gradle 发行包
./gradlew mavenSync

# 演练统计（不实际上传）
./gradlew mavenSync -PdryRun=true

# 忽略本地索引，强制向远端核对补传
./gradlew mavenSync -PforceReupload=true
```

## 完整配置项参考

### `gradle/maven-upload.properties`（提交 Git，全员生效）

| 配置键 | 必填 | 默认值 | 说明 |
| :--- | :---: | :---: | :--- |
| `publicUrl` | 否 | 无 | 私有 Maven 公共聚合仓拉取地址（如 `maven-public`），可达时自动置顶。 |
| `only` | 否 | `false` | 设为 `true` 时清空全部公网源，仅保留私有仓且不回退公网（适合纯断网环境或私服完整性验收）。 |
| `repo.<mavenName>` | 按需 | 无 | 逻辑仓库名对应的 hosted 仓库上传地址，同时作为严格校验白名单。 |
| `route.<mavenName>` | 否 | 无 | 传递依赖按 `groupId` 自动分仓规则（逗号分隔，支持精确匹配、`prefix.*`、`prefix*`，最长前缀优先）。 |
| `defaultTransitiveRepo` | 否 | 跟随父依赖 | 未命中显式标注与 `route.*` 的传递依赖统一归口仓库名（须在 `repo.*` 中定义）。 |
| `pluginsRepo` | 否 | 无 | 启用后自动同步全工程构建插件（Settings/Project `buildscript`、Marker POM、编译器/KAPT/KSP 处理器、ViewBinding/DataBinding/Parcelize 伴生库与 AGP `aapt2`）至指定仓库。 |
| `pluginsApplyRoute` | 否 | `false` | 设为 `true` 时构建插件及其传递依赖也按 `route.<mavenName>` 分流，未命中项再落入 `pluginsRepo`。 |
| `gradleDist.uploadUrl` | 否 | 无 | 私有 Gradle 发行包仓库地址，支持 `raw (hosted)` 自动下载并 PUT 上传以及 `raw (proxy)` 自动预热，成功后提示可替换的 `distributionUrl`。 |

### `local.properties`（不提交 Git，仅本机生效）

| 配置键 | 默认值 | 说明 |
| :--- | :---: | :--- |
| `mavenSync.publicUrl` | 继承 `publicUrl` | 覆写本机私服拉取地址；**置空**（`mavenSync.publicUrl=`）可临时禁用本机私服改走公网。 |
| `mavenSync.only` | 继承 `only` | 覆写本机纯私服强制模式开关（`true` / `false`），优先级高于 `gradle/maven-upload.properties`。 |
| `mavenSync.username` | 无 | 私有 Maven 上传用户名（仅负责上传的机器配置）。 |
| `mavenSync.password` | 无 | 私有 Maven 上传密码（仅负责上传的机器配置）。 |
| `mavenSync.autoSync` | `false` | 设为 `true` 且已配凭证时，在 Sync/构建结束后自动增量推送新增依赖。 |

## 插件开发与发布

### 发布至私有 Maven 仓库
在插件工程本地 `local.properties`（不提交 Git）中配置发布目标仓库与凭证：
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

### 发布至 Gradle 官方插件市场（Gradle Plugin Portal）
在本地 `local.properties` 中追加从 `https://plugins.gradle.org` 获取的 API Key：
```properties
gradle.publish.key=your-portal-key
gradle.publish.secret=your-portal-secret
```
执行发布：
```bash
./gradlew publishPlugins
```

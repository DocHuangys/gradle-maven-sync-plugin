package io.github.dochuangys.mavensync

import java.io.File
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * 私有 Maven 上传白名单（gradle/maven-upload.properties，可提交 Git）与本机上传凭证（local.properties，不提交 Git）的聚合配置。
 *
 * 规则：
 * 1. 当 gradle/maven-upload.properties 存在时，插件进入强制校验模式：所有在 build.gradle.kts 或
 *    libs.versions.toml 中声明的 mavenName 必须与其中的 repo.<mavenName> 严格匹配，否则直接报错；
 * 2. 上传凭证与自动同步开关（mavenSync.username / mavenSync.password / mavenSync.autoSync）
 *    优先从不提交 Git 的 local.properties 读取，同时兼容写在 gradle/maven-upload.properties 中。
 *
 * @property configFileExists gradle/maven-upload.properties 文件是否存在
 * @property enabled 是否启用 Sync/构建完成自动推送
 * @property username 私有 Maven 上传用户名
 * @property password 私有 Maven 上传密码
 * @property repoUrls 逻辑仓库名到上传 URL 的映射（配置键格式：repo.<mavenName>=http://...）
 * @property defaultTransitiveRepo 可选公共传递依赖归口仓库名；留空时传递依赖默认跟随父依赖的 mavenName
 * @property gradleDistUploadUrl 可选私有 Gradle 发行包上传地址（位于 gradle/maven-upload.properties 的 gradleDist.uploadUrl，支持 raw hosted 推送与 raw proxy 预热）
 * @property warmupGradleDistUrl 可选私有 Gradle 发行包只读预热地址（位于 gradle.properties 的 mavenSync.gradleDistUrl）
 */
data class MavenUploadConfig(
    val configFileExists: Boolean,
    val enabled: Boolean,
    val username: String,
    val password: String,
    val repoUrls: Map<String, String>,
    val defaultTransitiveRepo: String?,
    val gradleDistUploadUrl: String?,
    val warmupGradleDistUrl: String?,
) {
    /**
     * 判断当前机器是否具备实际执行 HTTP PUT 上传的条件（具备账号密码，且配置了至少一个依赖仓库或 Gradle 发行包上传地址）。
     *
     * @return 具备完整上传条件返回 true
     */
    fun isReady(): Boolean = username.isNotBlank() && password.isNotBlank() &&
        (repoUrls.isNotEmpty() || !gradleDistUploadUrl.isNullOrBlank())

    /**
     * 根据逻辑仓库名查找对应的上传 URL（末尾自动补齐斜杠）。
     *
     * @param mavenName 依赖声明中传入的逻辑仓库名（如 maven-github）
     * @return 已配置的上传 URL；若未配置则返回 null
     */
    fun resolveUploadUrl(mavenName: String): String? = repoUrls[mavenName]
}

/**
 * 单条通过 DSL 或 libs.versions.toml 显式登记的待推送依赖规则。
 *
 * @property group Maven groupId
 * @property module Maven artifactId
 * @property version 版本号（若声明时未显式写死版本，可为空，由依赖图匹配 group:module）
 * @property mavenName 目标逻辑仓库名（对应 gradle/maven-upload.properties 中的 repo.<mavenName>）
 * @property includeTransitive 是否连同传递依赖一并推送，默认为 true
 * @property source 规则来源说明（如 "libs.versions.toml [bundles] sync-xxx" 或 "build.gradle.kts (implementation)"），用于报错定位
 */
data class RegisteredMavenDependency(
    val group: String,
    val module: String,
    val version: String?,
    val mavenName: String,
    val includeTransitive: Boolean = true,
    val source: String = "build.gradle.kts",
) {
    /**
     * 返回无版本号的 group:module 键，便于在 Gradle ResolutionResult 依赖图中定位解析后的最终版本节点。
     *
     * @return 格式为 "group:module" 的字符串
     */
    fun groupModuleKey(): String = "$group:$module"

    /**
     * 返回完整 GAV 坐标（若存在版本号）。
     *
     * @return 格式为 "group:module:version"；若版本号为空则返回 null
     */
    fun gavOrNull(): String? = version?.takeIf { it.isNotBlank() }?.let { "$group:$module:$it" }
}

/**
 * 待上传至指定私有 Maven 仓库的单个制品文件条目。
 *
 * @property mavenName 目标逻辑仓库名
 * @property uploadUrl 目标仓库根 URL（以 / 结尾）
 * @property group Maven groupId
 * @property artifact Maven artifactId
 * @property version 版本号
 * @property file 本地缓存或元数据补齐目录中的实际文件
 * @property relativeMavenPath 标准 Maven 相对路径（groupPath/artifact/version/fileName）
 */
data class MavenArtifactEntry(
    val mavenName: String,
    val uploadUrl: String,
    val group: String,
    val artifact: String,
    val version: String,
    val file: File,
    val relativeMavenPath: String,
) {
    /**
     * 本地已同步索引中的唯一键（包含仓库名，支持不同仓库独立记录已上传状态）。
     *
     * @return 格式为 "<mavenName>|<relativeMavenPath>" 的索引键
     */
    fun indexKey(): String = "$mavenName|$relativeMavenPath"
}

/**
 * 单个仓库的批量推送汇总结果。
 *
 * @property mavenName 逻辑仓库名
 * @property uploadUrl 目标仓库上传 URL
 * @property total 待检查文件总数
 * @property skippedLocal 本地索引已记录而跳过的文件数
 * @property skippedRemote 远端 HEAD 已存在而跳过的文件数
 * @property uploaded 本次成功 PUT 上传的文件数
 * @property failed 上传失败的文件数
 * @property errorSamples 失败明细摘要（最多前 10 条）
 */
data class RepoUploadSummary(
    val mavenName: String,
    val uploadUrl: String,
    val total: Int,
    val skippedLocal: Int,
    val skippedRemote: Int,
    val uploaded: Int,
    val failed: Int,
    val errorSamples: List<String>,
)

/**
 * 进程内线程安全的依赖登记表，用于收集全项目所有模块在 dependencies {} 块中通过 mavenName 注册的依赖。
 */
object MavenSyncRegistry {
    private val registrations = ConcurrentHashMap<String, RegisteredMavenDependency>()

    /**
     * 每次新构建开始时清空旧登记记录，防止 Gradle Daemon 复用时残留历史模块配置。
     */
    fun reset() {
        registrations.clear()
    }

    /**
     * 登记一条显式指定 mavenName 的外部依赖。
     *
     * @param entry 待登记的依赖规则对象
     */
    fun register(entry: RegisteredMavenDependency) {
        val key = "${entry.group}:${entry.module}:${entry.version.orEmpty()}->${entry.mavenName}"
        registrations[key] = entry
    }

    /**
     * 返回当前构建中所有已登记的显式推送依赖规则快照。
     *
     * @return 不可变依赖规则列表
     */
    fun snapshot(): List<RegisteredMavenDependency> = registrations.values.toList()
}

/**
 * 读取 gradle/maven-upload.properties（仓库白名单，可提交 Git）以及 local.properties（本机凭证与开关，不提交 Git）。
 *
 * @param rootDir 工程根目录
 * @return 解析后的 [MavenUploadConfig]
 */
fun loadMavenUploadConfig(rootDir: File): MavenUploadConfig {
    val gradleProps = Properties().apply {
        val gp = File(rootDir, "gradle.properties")
        if (gp.isFile) gp.inputStream().use { load(it) }
    }
    val localProps = Properties().apply {
        val lp = File(rootDir, "local.properties")
        if (lp.isFile) lp.inputStream().use { load(it) }
    }

    val rawGradleDist = localProps.getProperty("mavenSync.gradleDistUrl")?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: gradleProps.getProperty("mavenSync.gradleDistUrl")?.trim().orEmpty()
    val gradleDistUrl = rawGradleDist.takeIf { it.isNotEmpty() }?.let { if (it.endsWith("/")) it else "$it/" }

    val uploadPropsFile = File(rootDir, "gradle/maven-upload.properties")
    if (!uploadPropsFile.isFile) {
        return MavenUploadConfig(
            configFileExists = false,
            enabled = false,
            username = "",
            password = "",
            repoUrls = emptyMap(),
            defaultTransitiveRepo = null,
            gradleDistUploadUrl = null,
            warmupGradleDistUrl = gradleDistUrl,
        )
    }

    val uploadProps = Properties().apply {
        uploadPropsFile.inputStream().use { load(it) }
    }

    // 凭证与自动同步开关优先取本机 local.properties（避免密码进入 Git），未配时兼容读取 maven-upload.properties
    val username = localProps.getProperty("mavenSync.username")?.trim()?.takeIf { it.isNotEmpty() }
        ?: uploadProps.getProperty("username")?.trim().orEmpty()
    val password = localProps.getProperty("mavenSync.password")?.trim()?.takeIf { it.isNotEmpty() }
        ?: uploadProps.getProperty("password")?.trim().orEmpty()
    val enabledRaw = localProps.getProperty("mavenSync.autoSync")?.trim()?.takeIf { it.isNotEmpty() }
        ?: uploadProps.getProperty("enabled")?.trim().orEmpty()
    val enabled = enabledRaw.equals("true", ignoreCase = true)

    val defaultTransitive = uploadProps.getProperty("defaultTransitiveRepo")?.trim()?.takeIf { it.isNotEmpty() }
    val rawGradleDistUpload = uploadProps.getProperty("gradleDist.uploadUrl")?.trim().orEmpty()
    val gradleDistUploadUrl = rawGradleDistUpload.takeIf { it.isNotEmpty() }?.let { if (it.endsWith("/")) it else "$it/" }

    val repos = linkedMapOf<String, String>()
    for (name in uploadProps.stringPropertyNames()) {
        if (!name.startsWith("repo.")) continue
        val mavenName = name.removePrefix("repo.").trim()
        val rawUrl = uploadProps.getProperty(name)?.trim().orEmpty()
        if (mavenName.isNotEmpty() && rawUrl.isNotEmpty()) {
            repos[mavenName] = if (rawUrl.endsWith("/")) rawUrl else "$rawUrl/"
        }
    }

    return MavenUploadConfig(
        configFileExists = true,
        enabled = enabled,
        username = username,
        password = password,
        repoUrls = repos,
        defaultTransitiveRepo = defaultTransitive,
        gradleDistUploadUrl = gradleDistUploadUrl,
        warmupGradleDistUrl = gradleDistUrl,
    )
}

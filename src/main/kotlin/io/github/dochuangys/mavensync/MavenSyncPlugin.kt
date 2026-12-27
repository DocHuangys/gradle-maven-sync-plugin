package io.github.dochuangys.mavensync

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import java.io.File

/**
 * 私有 Maven 依赖分仓自动推送插件（插件 ID：io.github.dochuangys.maven-sync）。
 *
 * 核心能力：
 * 1. 当 gradle/maven-upload.properties 存在时，在配置阶段强制校验所有声明的 mavenName 是否均有对应 repo.<mavenName>，
 *    不匹配立即报错阻断构建；
 * 2. 收集 libs.versions.toml ([bundles] sync-*) 与各子模块 build.gradle.kts 中显式标注的依赖，
 *    按需连同传递依赖一并路由至对应私有 Maven 仓库；
 * 3. 在本机配置了上传凭证且开启自动同步时，于 AS Sync 或常规构建结束自动增量推送新依赖；
 * 4. 提供手动全量同步任务 `./gradlew mavenSync`（分组：maven-sync，支持 -PforceReupload=true / -PdryRun=true）。
 */
class MavenSyncPlugin : Plugin<Project> {

    /**
     * 将插件挂载至根工程，注册强制校验钩子、手动同步任务与 Sync/Build 结束自动增量推送回调。
     *
     * @param target 根工程 [Project] 实例
     */
    override fun apply(target: Project) {
        if (target != target.rootProject) {
            throw GradleException("插件 io.github.dochuangys.maven-sync 只需应用在根工程 build.gradle.kts 中。")
        }

        // 每次新构建清空进程内注册表，避免 Gradle Daemon 复用残留旧模块配置
        MavenSyncRegistry.reset()

        val rootDir = target.rootDir
        val gradleFilesCacheDir = File(target.gradle.gradleUserHomeDir, "caches/modules-2/files-2.1")
        val syncedIndexFile = File(rootDir, ".gradle/maven-sync-index.txt")
        val backfillDir = File(rootDir, ".gradle/maven-meta-backfill")

        // 0. 强制校验钩子：只要 gradle/maven-upload.properties 存在，配置阶段立即校验所有 mavenName 合法性
        target.gradle.projectsEvaluated {
            val config = loadMavenUploadConfig(rootDir)
            if (config.configFileExists) {
                val registrations = collectEffectiveRegistrations(rootDir)
                validateRegistrationsOrThrow(config, registrations)
            }
        }

        // 1. 注册手动一键推送任务（归属独立分组 maven-sync，与插件名保持一致）
        target.tasks.register("mavenSync") { task ->
            task.group = "maven-sync"
            task.description = "将已标注的依赖、构建插件（若配置 pluginsRepo）及其传递依赖按仓推送至私有 Maven，并检查同步 Gradle 发行包"

            task.doLast {
                val config = loadMavenUploadConfig(rootDir)
                if (!config.configFileExists) {
                    throw GradleException("未找到 gradle/maven-upload.properties 配置文件，无法执行推送。")
                }
                val registrations = collectEffectiveRegistrations(rootDir)
                validateRegistrationsOrThrow(config, registrations)
                if (!config.isReady()) {
                    throw GradleException(
                        "未检测到有效的私有 Maven 上传凭证或仓库配置：请在 gradle/maven-upload.properties 配置 repo.<mavenName>，并在 local.properties 配置 mavenSync.username 与 mavenSync.password。",
                    )
                }
                val forceReupload = target.providers.gradleProperty("forceReupload").orNull.equals("true", ignoreCase = true)
                val skipMetadataBackfill = target.providers.gradleProperty("skipMetadataBackfill").orNull.equals("true", ignoreCase = true)
                val dryRun = target.providers.gradleProperty("dryRun").orNull.equals("true", ignoreCase = true)
                val hasPluginSync = !config.pluginsRepo.isNullOrBlank()

                if (registrations.isEmpty() && !hasPluginSync) {
                    println("[MavenSync] 当前工程没有任何已标注的业务依赖（libs.versions.toml [bundles] sync-* / build.gradle.kts）且未配置 pluginsRepo，跳过依赖推送。")
                } else {
                    val repoToGavs = MavenSyncUploader.resolveGavsByRepo(
                        projects = target.allprojects,
                        registrations = registrations,
                        config = config,
                        onlyAlreadyResolved = false,
                    )
                    if (repoToGavs.isEmpty()) {
                        println("[MavenSync] 已登记 ${registrations.size} 条规则，但未能匹配到可解析依赖，已跳过。")
                    } else {
                        val startMs = System.currentTimeMillis()
                        val summaries = MavenSyncUploader.syncRepos(
                            config = config,
                            repoToGavs = repoToGavs,
                            gradleFilesCacheDir = gradleFilesCacheDir,
                            syncedIndexFile = syncedIndexFile,
                            backfillDir = backfillDir,
                            forceReupload = forceReupload,
                            skipMetadataBackfill = skipMetadataBackfill,
                            dryRun = dryRun,
                        )
                        val elapsedSec = String.format("%.1f", (System.currentTimeMillis() - startMs) / 1000.0)
                        printSummaries("MavenSync", summaries, elapsedSec)
                    }
                }

                // 同步/检查当前项目所需的 Gradle 发行包（gradle-xx-bin.zip），成功或已存在时打印可切换的 distributionUrl
                MavenSyncUploader.syncGradleDistributionIfNeeded(
                    rootDir = rootDir,
                    gradleUserHome = target.gradle.gradleUserHomeDir,
                    config = config,
                    forceCheck = true,
                    dryRun = dryRun,
                )
            }
        }

        // 2. 仅在本机明确开启自动上传且具备上传凭证（且非离线/非手动执行 mavenSync）时注册构建结束钩子；
        //    对普通拉取成员与开启 Gradle Configuration Cache 的工程完全零回调、零兼容风险
        val isManualSync = target.gradle.startParameter.taskNames.any {
            it.equals("mavenSync", ignoreCase = true) || it.endsWith(":mavenSync", ignoreCase = true)
        }
        val initialConfig = loadMavenUploadConfig(rootDir)
        val shouldRegisterAutoSync = !isManualSync &&
            !target.gradle.startParameter.isOffline &&
            initialConfig.enabled &&
            initialConfig.isReady()

        if (shouldRegisterAutoSync) {
            @Suppress("DEPRECATION")
            target.gradle.buildFinished {
                runCatching {
                    val config = loadMavenUploadConfig(rootDir)
                    if (!config.enabled || !config.isReady()) return@buildFinished

                    if (!config.gradleDistUploadUrl.isNullOrBlank()) {
                        MavenSyncUploader.syncGradleDistributionIfNeeded(
                            rootDir = rootDir,
                            gradleUserHome = target.gradle.gradleUserHomeDir,
                            config = config,
                            forceCheck = false,
                            dryRun = false,
                        )
                    }
                    val registrations = collectEffectiveRegistrations(rootDir)
                    if (registrations.isEmpty() && config.pluginsRepo.isNullOrBlank()) return@buildFinished

                    val repoToGavs = MavenSyncUploader.resolveGavsByRepo(
                        projects = target.allprojects,
                        registrations = registrations,
                        config = config,
                        onlyAlreadyResolved = true,
                    )
                    if (repoToGavs.isEmpty()) return@buildFinished

                    val startMs = System.currentTimeMillis()
                    val summaries = MavenSyncUploader.syncRepos(
                        config = config,
                        repoToGavs = repoToGavs,
                        gradleFilesCacheDir = gradleFilesCacheDir,
                        syncedIndexFile = syncedIndexFile,
                        backfillDir = backfillDir,
                        forceReupload = false,
                        skipMetadataBackfill = false,
                        dryRun = false,
                    )
                    val meaningful = summaries.filter { it.uploaded > 0 || it.failed > 0 }
                    if (meaningful.isNotEmpty()) {
                        val elapsedSec = String.format("%.1f", (System.currentTimeMillis() - startMs) / 1000.0)
                        printSummaries("MavenAutoSync", meaningful, elapsedSec)
                    }
                }.onFailure { err ->
                    println("[MavenAutoSync] 自动推送已跳过（${err.javaClass.simpleName}: ${err.message}）")
                }
            }
        }
    }

    /**
     * 严格校验所有已声明的 mavenName（以及可选 defaultTransitiveRepo）是否均已在 gradle/maven-upload.properties 中配置了对应 repo.<mavenName>；
     * 若存在任何不匹配项，立即抛出 [GradleException] 阻断配置。
     *
     * @param config 已加载的私有 Maven 上传配置
     * @param registrations 汇总后的全部依赖推送规则
     */
    private fun validateRegistrationsOrThrow(
        config: MavenUploadConfig,
        registrations: List<RegisteredMavenDependency>,
    ) {
        val allowedNames = config.repoUrls.keys
        val errors = mutableListOf<String>()

        val defaultRepo = config.defaultTransitiveRepo
        if (!defaultRepo.isNullOrBlank() && config.resolveUploadUrl(defaultRepo) == null) {
            errors.add("gradle/maven-upload.properties 中的 defaultTransitiveRepo=\"$defaultRepo\" 未配置对应的 repo.$defaultRepo")
        }

        val pluginsRepo = config.pluginsRepo
        if (!pluginsRepo.isNullOrBlank() && config.resolveUploadUrl(pluginsRepo) == null) {
            errors.add("gradle/maven-upload.properties 中的 pluginsRepo=\"$pluginsRepo\" 未配置对应的 repo.$pluginsRepo")
        }

        for (routeRepo in config.transitiveRoutes.keys) {
            if (config.resolveUploadUrl(routeRepo) == null) {
                errors.add("gradle/maven-upload.properties 中的 route.$routeRepo 未配置对应的 repo.$routeRepo")
            }
        }

        for (reg in registrations) {
            if (config.resolveUploadUrl(reg.mavenName) == null) {
                errors.add(
                    "依赖 ${reg.group}:${reg.module}（来源：${reg.source}）指定的 mavenName=\"${reg.mavenName}\" " +
                        "未在 gradle/maven-upload.properties 中配置对应的 repo.${reg.mavenName}",
                )
            }
        }

        if (errors.isNotEmpty()) {
            val allowedHint = if (allowedNames.isEmpty()) {
                "（当前 gradle/maven-upload.properties 尚未配置任何 repo.<mavenName>）"
            } else {
                "当前允许的 mavenName：${allowedNames.joinToString(", ")}"
            }
            val detail = errors.joinToString(separator = "\n  - ", prefix = "  - ")
            throw GradleException(
                "[MavenSync] 检测到 mavenName 与 gradle/maven-upload.properties 配置不匹配，已终止构建：\n" +
                    "$detail\n" +
                    "$allowedHint\n" +
                    "请修正 mavenName 拼写，或在 gradle/maven-upload.properties 中补充对应的 repo.<mavenName>=<上传URL>。",
            )
        }
    }

    /**
     * 汇总来自 gradle/\*.versions.toml（[bundles] sync-* 与注释标注）及子模块 DSL 的全部推送规则；
     * 若同一 group:module 两处均有配置，子模块 DSL 显式标注优先于 TOML 配置。
     *
     * @param rootDir 工程根目录
     * @return 合并去重后的依赖规则列表
     */
    private fun collectEffectiveRegistrations(rootDir: File): List<RegisteredMavenDependency> {
        val merged = linkedMapOf<String, RegisteredMavenDependency>()
        for (entry in VersionCatalogMavenParser.parseFromProject(rootDir)) {
            merged[entry.groupModuleKey()] = entry
        }
        for (entry in MavenSyncRegistry.snapshot()) {
            merged[entry.groupModuleKey()] = entry
        }
        return merged.values.toList()
    }

    /**
     * 格式化打印各逻辑仓库的推送汇总与失败样本。
     *
     * @param tag 日志前缀标识
     * @param summaries 各仓库推送汇总列表
     * @param elapsedSec 总耗时秒数（格式化字符串）
     */
    private fun printSummaries(tag: String, summaries: List<RepoUploadSummary>, elapsedSec: String) {
        for (s in summaries) {
            println(
                "[$tag] 仓库 [${s.mavenName}] (${s.uploadUrl}) 耗时 ${elapsedSec}s -> " +
                    "总计 ${s.total}，本次上传 ${s.uploaded}，远端已有 ${s.skippedRemote}，" +
                    "本地跳过 ${s.skippedLocal}，失败 ${s.failed}",
            )
            s.errorSamples.forEach { println("[$tag] 警告: $it") }
        }
    }
}

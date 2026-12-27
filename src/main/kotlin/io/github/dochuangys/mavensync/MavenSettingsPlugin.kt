package io.github.dochuangys.mavensync

import org.gradle.api.Plugin
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.dsl.RepositoryHandler
import org.gradle.api.initialization.Settings
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Properties

/**
 * 私有 Maven 仓库自动注入 Settings 插件（插件 ID：io.github.dochuangys.maven-settings）。
 *
 * 作用：统一从 gradle/maven-upload.properties 读取 publicUrl（支持在 local.properties 通过 mavenSync.publicUrl 覆写，
 * 亦向后兼容 gradle.properties 中的 mavenSync.publicUrl），执行 800ms TCP 可达性探测并在 settings 评估完成后
 * 将私有仓库置顶为插件与业务依赖的首选源；若在外地或私服停服导致不可达，则自动跳过挂载，无缝回退公网仓库。
 */
class MavenSettingsPlugin : Plugin<Settings> {

    /**
     * 挂载至 Gradle [Settings]，在 settings 评估完成后统一注入私有 Maven 仓库。
     *
     * @param settings 当前 Gradle [Settings] 实例
     */
    override fun apply(settings: Settings) {
        MavenSyncRegistry.resetSettingsPlugins()

        val uploadProps = loadUtf8Properties(settings.settingsDir.resolve("gradle/maven-upload.properties"))
        val gradleProps = loadUtf8Properties(settings.settingsDir.resolve("gradle.properties"))
        val localProps = loadUtf8Properties(settings.settingsDir.resolve("local.properties"))

        // 读取优先级：local.properties (mavenSync.publicUrl，允许置空禁用) > gradle/maven-upload.properties (publicUrl) > gradle.properties (mavenSync.publicUrl)
        val publicUrl = (
            localProps.getProperty("mavenSync.publicUrl")
                ?: uploadProps.getProperty("publicUrl")
                ?: gradleProps.getProperty("mavenSync.publicUrl")
            )?.trim().orEmpty()

        val onlyRaw = localProps.getProperty("mavenSync.only")
            ?: uploadProps.getProperty("only")
            ?: gradleProps.getProperty("mavenSync.only")
        val onlyPrivate = onlyRaw?.trim().equals("true", ignoreCase = true)

        var shouldPrependPrivateRepo = false
        if (publicUrl.isNotEmpty()) {
            // 自动将私服主机加入当前 JVM 免代理列表，防止同事全局 ~/.gradle/gradle.properties 覆盖 nonProxyHosts 导致 502
            ensureHostBypassProxy(publicUrl)

            // 离线构建（--offline）时跳过网络探测，直接挂载私服以命中本地离线缓存
            val isOffline = settings.gradle.startParameter.isOffline
            val reachable = if (onlyPrivate || isOffline) {
                true
            } else {
                MavenSyncUploader.isEndpointReachable(publicUrl, 800)
            }
            if (reachable) {
                shouldPrependPrivateRepo = true
            } else {
                println("[MavenSettings] 私有仓库 $publicUrl 当前不可达（可能在外地或服务已关闭），已自动回退公网源")
            }
        }

        settings.gradle.settingsEvaluated {
            recordSettingsBuildscriptGavs(settings)
            if (shouldPrependPrivateRepo) {
                prependPrivateRepo(settings.pluginManagement.repositories, publicUrl, onlyPrivate)
                prependPrivateRepo(settings.dependencyResolutionManagement.repositories, publicUrl, onlyPrivate)
            }
        }
    }

    /**
     * 收集 settings.gradle.kts 阶段已解析的插件 GAV 坐标（供 maven-sync 配置 pluginsRepo 时一并推送）。
     *
     * @param settings 当前 Gradle [Settings] 实例
     */
    private fun recordSettingsBuildscriptGavs(settings: Settings) {
        runCatching {
            val gavs = linkedSetOf<String>()
            for (cfg in settings.buildscript.configurations) {
                if (!cfg.isCanBeResolved) continue
                val components = runCatching { cfg.incoming.resolutionResult.allComponents }.getOrNull() ?: continue
                for (comp in components) {
                    val id = comp.id as? ModuleComponentIdentifier ?: continue
                    gavs.add("${id.group}:${id.module}:${id.version}")
                }
            }
            if (gavs.isNotEmpty()) {
                MavenSyncRegistry.recordSettingsPluginGavs(gavs)
            }
        }
    }

    /**
     * 使用 UTF-8 编码安全读取 Java .properties 文件，避免默认 ISO-8859-1 读取中文路径/注释产生乱码。
     *
     * @param file 目标属性文件
     * @return 解析后的 [Properties] 实例
     */
    private fun loadUtf8Properties(file: java.io.File): Properties {
        return Properties().apply {
            if (file.isFile) {
                file.bufferedReader(StandardCharsets.UTF_8).use { load(it) }
            }
        }
    }

    /**
     * 确保目标私服主机位于当前 JVM 的 http.nonProxyHosts / https.nonProxyHosts 中，避免误走本机代理返回 502。
     *
     * @param urlString 私有仓库 URL
     */
    private fun ensureHostBypassProxy(urlString: String) {
        val host = runCatching { URI.create(urlString).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        for (propKey in listOf("http.nonProxyHosts", "https.nonProxyHosts")) {
            val current = System.getProperty(propKey)?.trim().orEmpty()
            val entries = current.split("|").map { it.trim() }.filter { it.isNotEmpty() }
            if (entries.none { it.equals(host, ignoreCase = true) }) {
                val updated = if (current.isEmpty()) host else "$current|$host"
                System.setProperty(propKey, updated)
            }
        }
    }

    /**
     * 将私有 Maven 仓库插入指定 [RepositoryHandler] 的首位；若启用 only，则移除其他公网仓库。
     *
     * @param repositories 目标仓库容器（插件仓库或业务依赖仓库）
     * @param publicUrl 私有 Maven 公共组仓库地址
     * @param onlyPrivate 是否仅允许使用私有仓库（屏蔽公网仓库）
     */
    private fun prependPrivateRepo(
        repositories: RepositoryHandler,
        publicUrl: String,
        onlyPrivate: Boolean,
    ) {
        if (onlyPrivate) {
            repositories.clear()
        }
        val repo = repositories.maven { mavenRepo ->
            mavenRepo.name = "PrivateMavenPublic"
            mavenRepo.url = URI.create(publicUrl)
            mavenRepo.isAllowInsecureProtocol = publicUrl.startsWith("http://")
        }
        repositories.remove(repo)
        repositories.addFirst(repo)
    }
}

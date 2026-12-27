package io.github.dochuangys.mavensync

import org.gradle.api.Plugin
import org.gradle.api.artifacts.dsl.RepositoryHandler
import org.gradle.api.initialization.Settings
import java.net.URI
import java.util.Properties

/**
 * 私有 Maven 仓库自动注入 Settings 插件（插件 ID：io.github.dochuangys.maven-settings）。
 *
 * 作用：统一读取 gradle.properties / local.properties 中的 mavenSync.publicUrl 与 mavenSync.only，
 * 执行 800ms TCP 可达性探测并在 settings 评估完成后将私有仓库置顶为插件与业务依赖的首选源；
 * 若在外地或私服停服导致不可达，则自动跳过挂载，无缝回退公网仓库。
 */
class MavenSettingsPlugin : Plugin<Settings> {

    /**
     * 挂载至 Gradle [Settings]，在 settings 评估完成后统一注入私有 Maven 仓库。
     *
     * @param settings 当前 Gradle [Settings] 实例
     */
    override fun apply(settings: Settings) {
        val mergedProps = Properties().apply {
            val gradleProps = settings.settingsDir.resolve("gradle.properties")
            if (gradleProps.isFile) gradleProps.inputStream().use { load(it) }
            val localProps = settings.settingsDir.resolve("local.properties")
            if (localProps.isFile) localProps.inputStream().use { load(it) }
        }

        val publicUrl = mergedProps.getProperty("mavenSync.publicUrl")?.trim().orEmpty()
        val onlyPrivate = mergedProps.getProperty("mavenSync.only")?.trim().equals("true", ignoreCase = true)
        if (publicUrl.isEmpty()) return

        val reachable = if (onlyPrivate) true else MavenSyncUploader.isEndpointReachable(publicUrl, 800)
        if (!reachable) {
            println("[MavenSettings] 私有仓库 $publicUrl 当前不可达（可能在外地或服务已关闭），已自动回退公网源")
            return
        }

        settings.gradle.settingsEvaluated {
            prependPrivateRepo(settings.pluginManagement.repositories, publicUrl, onlyPrivate)
            prependPrivateRepo(settings.dependencyResolutionManagement.repositories, publicUrl, onlyPrivate)
        }
    }

    /**
     * 将私有 Maven 仓库插入指定 [RepositoryHandler] 的首位；若启用 mavenSync.only，则移除其他公网仓库。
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

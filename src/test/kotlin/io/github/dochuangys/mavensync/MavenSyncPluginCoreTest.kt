package io.github.dochuangys.mavensync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 验证 VersionCatalogMavenParser 与 MavenUploadConfig 的核心解析、优先级与边界行为。
 */
class MavenSyncPluginCoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseTomlBundlesAndComments() {
        val rootDir = tempFolder.newFolder("sample-project")
        val gradleDir = File(rootDir, "gradle").apply { mkdirs() }
        File(gradleDir, "libs.versions.toml").writeText(
            """
            [versions]
            xpopup = "2.10.0"
            easywindow = "15.8"
            lottie = "6.7.1"
            coreKtx = "1.16.0"

            [libraries]
            # @maven-group=maven-google
            androidx-core-ktx = { group = "androidx.core", name = "core-ktx", version.ref = "coreKtx" }
            # @maven-group=none
            xpopup = { module = "com.github.li-xiaojun:XPopup", version.ref = "xpopup" }
            easywindow = { group = "com.github.getActivity", name = "EasyWindow", version.ref = "easywindow" }
            lottie = { group = "com.airbnb.android", name = "lottie", version.ref = "lottie" } # @maven=maven-third
            simple-str = "com.example:demo-lib:1.2.3"

            [bundles]
            sync-maven-github = ["xpopup", "easywindow"]
            sync-maven-third = [
                "simple-str",
            ]
            other-bundle = ["lottie"]
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val parsed = VersionCatalogMavenParser.parseFromProject(rootDir)
        val byKey = parsed.associateBy { it.groupModuleKey() }

        assertEquals(5, parsed.size)
        assertEquals("maven-google", byKey["androidx.core:core-ktx"]?.mavenName)
        assertEquals("1.16.0", byKey["androidx.core:core-ktx"]?.version)
        assertEquals("maven-github", byKey["com.github.li-xiaojun:XPopup"]?.mavenName)
        assertEquals("2.10.0", byKey["com.github.li-xiaojun:XPopup"]?.version)
        assertEquals("maven-github", byKey["com.github.getActivity:EasyWindow"]?.mavenName)
        assertEquals("maven-third", byKey["com.airbnb.android:lottie"]?.mavenName)
        assertEquals("maven-third", byKey["com.example:demo-lib"]?.mavenName)
        assertEquals("1.2.3", byKey["com.example:demo-lib"]?.version)
    }

    @Test
    fun loadMavenUploadConfigSupportsLocalCredentialsOverride() {
        val rootDir = tempFolder.newFolder("config-project")
        val gradleDir = File(rootDir, "gradle").apply { mkdirs() }
        File(gradleDir, "maven-upload.properties").writeText(
            """
            publicUrl=http://127.0.0.1:8081/repository/maven-public/
            repo.maven-github=http://127.0.0.1:8081/repository/maven-github
            gradleDist.uploadUrl=http://127.0.0.1:8081/repository/gradle-distributions
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        // 未配 local.properties 凭证时：configFileExists=true，但 isReady=false、enabled=false
        val withoutCreds = loadMavenUploadConfig(rootDir)
        assertTrue(withoutCreds.configFileExists)
        assertFalse(withoutCreds.enabled)
        assertFalse(withoutCreds.isReady())
        assertEquals("http://127.0.0.1:8081/repository/maven-github/", withoutCreds.resolveUploadUrl("maven-github"))
        assertEquals("http://127.0.0.1:8081/repository/gradle-distributions/", withoutCreds.gradleDistUploadUrl)

        // 配置 local.properties 后自动具备上传权限与自动开关
        File(rootDir, "local.properties").writeText(
            """
            mavenSync.username=deployer
            mavenSync.password=secret
            mavenSync.autoSync=true
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        val withCreds = loadMavenUploadConfig(rootDir)
        assertTrue(withCreds.enabled)
        assertTrue(withCreds.isReady())
        assertEquals("deployer", withCreds.username)
        assertEquals("secret", withCreds.password)
    }

    @Test
    fun resolveTransitiveRouteHonorsSpecificityAndPatterns() {
        val rootDir = tempFolder.newFolder("route-project")
        val gradleDir = File(rootDir, "gradle").apply { mkdirs() }
        File(gradleDir, "maven-upload.properties").writeText(
            """
            repo.maven-google=http://127.0.0.1:8081/repository/maven-google/
            repo.maven-jitpack=http://127.0.0.1:8081/repository/maven-jitpack/
            repo.maven-third=http://127.0.0.1:8081/repository/maven-third/
            route.maven-google=androidx.*,com.google.*
            route.maven-jitpack=com.github.*,com.gitee.*
            route.maven-third=com.google.code.gson,org.jetbrains.kotlin*
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val cfg = loadMavenUploadConfig(rootDir)
        assertEquals("maven-google", cfg.resolveTransitiveRoute("androidx.core"))
        assertEquals("maven-google", cfg.resolveTransitiveRoute("androidx.lifecycle.runtime"))
        assertEquals("maven-google", cfg.resolveTransitiveRoute("com.google.android.material"))
        // 精确匹配优先于 com.google.* 通配
        assertEquals("maven-third", cfg.resolveTransitiveRoute("com.google.code.gson"))
        // 通用前缀通配
        assertEquals("maven-third", cfg.resolveTransitiveRoute("org.jetbrains.kotlin"))
        assertEquals("maven-third", cfg.resolveTransitiveRoute("org.jetbrains.kotlinx"))
        assertEquals("maven-jitpack", cfg.resolveTransitiveRoute("com.github.getActivity"))
        assertEquals(null, cfg.resolveTransitiveRoute("com.squareup.okhttp3"))
    }

    @Test
    fun loadMavenUploadConfigReadsPluginsRepoAndRouteFlag() {
        val rootDir = tempFolder.newFolder("plugins-config-project")
        val gradleDir = File(rootDir, "gradle").apply { mkdirs() }
        File(gradleDir, "maven-upload.properties").writeText(
            """
            repo.maven-plugins=http://127.0.0.1:8081/repository/maven-plugins/
            pluginsRepo=maven-plugins
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        val defaultCfg = loadMavenUploadConfig(rootDir)
        assertEquals("maven-plugins", defaultCfg.pluginsRepo)
        assertFalse(defaultCfg.pluginsApplyRoute)

        File(gradleDir, "maven-upload.properties").writeText(
            """
            repo.maven-plugins=http://127.0.0.1:8081/repository/maven-plugins/
            pluginsRepo=maven-plugins
            pluginsApplyRoute=true
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        val routeCfg = loadMavenUploadConfig(rootDir)
        assertEquals("maven-plugins", routeCfg.pluginsRepo)
        assertTrue(routeCfg.pluginsApplyRoute)
    }
}

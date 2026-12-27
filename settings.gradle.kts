import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.Properties

pluginManagement {
    // 可选从本机 local.properties 读取镜像仓库地址（不提交 Git），默认直连官方源
    val localProps = java.util.Properties().apply {
        val file = settingsDir.resolve("local.properties")
        if (file.isFile) file.inputStream().use { load(it) }
    }
    val mirrorUrl = localProps.getProperty("publish.mirrorUrl")?.trim().orEmpty()
    val mirrorReachable = mirrorUrl.isNotEmpty() && runCatching {
        val uri = java.net.URI.create(mirrorUrl)
        val host = uri.host ?: return@runCatching false
        val port = if (uri.port > 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 800) }
        true
    }.getOrDefault(false)

    repositories {
        if (mirrorReachable) {
            maven {
                name = "LocalMirror"
                url = uri(mirrorUrl)
                isAllowInsecureProtocol = mirrorUrl.startsWith("http://")
            }
        }
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

val rootLocalProps = Properties().apply {
    val file = settingsDir.resolve("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}
val rootMirrorUrl = rootLocalProps.getProperty("publish.mirrorUrl")?.trim().orEmpty()
val rootMirrorReachable = rootMirrorUrl.isNotEmpty() && runCatching {
    val uri = URI.create(rootMirrorUrl)
    val host = uri.host ?: return@runCatching false
    val port = if (uri.port > 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
    Socket().use { it.connect(InetSocketAddress(host, port), 800) }
    true
}.getOrDefault(false)

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (rootMirrorReachable) {
            maven {
                name = "LocalMirror"
                url = uri(rootMirrorUrl)
                isAllowInsecureProtocol = rootMirrorUrl.startsWith("http://")
            }
        }
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

rootProject.name = "gradle-maven-sync-plugin"

package io.winping.desktop

/**
 * 开机自启动：写当前用户的注册表 Run 键（HKCU\...\Run），只影响本用户、不需要管理员。
 * 只对打包后的 WinPing.exe 有意义 —— `jpackage.app-path` 就是启动器路径。
 */
internal class AutoStart(private val log: (String) -> Unit) {

    private val exePath: String? = System.getProperty("jpackage.app-path")

    fun isEnabled(): Boolean = runCatching {
        ProcessBuilder("reg", "query", KEY, "/v", ENTRY_NAME).start().waitFor() == 0
    }.getOrDefault(false)

    fun setEnabled(enabled: Boolean) {
        val path = exePath
        if (path == null) {
            log("autostart: 开机自启只支持打包后的 WinPing.exe（jpackage.app-path 缺失）")
            return
        }
        runCatching {
            // /d 的值带引号落进 Run 键：路径含空格时才能原样启动。
            val cmd = if (enabled) {
                listOf("reg", "add", KEY, "/v", ENTRY_NAME, "/d", "\"$path\"", "/f")
            } else {
                listOf("reg", "delete", KEY, "/v", ENTRY_NAME, "/f")
            }
            val ok = ProcessBuilder(cmd).start().waitFor() == 0
            log(
                "autostart: " + when {
                    !ok -> "reg 命令失败"
                    enabled -> "已开启（$path）"
                    else -> "已关闭"
                },
            )
        }.onFailure { log("autostart: ${it.message}") }
    }

    private companion object {
        const val KEY = """HKCU\Software\Microsoft\Windows\CurrentVersion\Run"""
        const val ENTRY_NAME = "WinPing"
    }
}

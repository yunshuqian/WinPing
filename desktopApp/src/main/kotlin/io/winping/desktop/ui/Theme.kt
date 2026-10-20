package io.winping.desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.io.File
import java.util.prefs.Preferences
import androidx.compose.ui.text.platform.Font as platformFont

/**
 * 字体：汉字用开源宋体（Noto Serif SC / 思源宋体，OFL），拉丁与数字用 Times New Roman。
 * 刻意不碰微软雅黑，避免字体版权纠纷。
 */
private val cjkSerifCandidates = listOf("Noto Serif SC", "Source Han Serif SC", "Noto Serif CJK SC", "SimSun")
private val latinSerifCandidates = listOf("Times New Roman", "Liberation Serif", "DejaVu Serif")

private val installedFamilies: Set<String> by lazy {
    GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
}

private fun firstInstalled(candidates: List<String>, fallback: String): String =
    candidates.firstOrNull { it in installedFamilies } ?: fallback

/** Swing（托盘菜单）与 Compose 共用同一份族名，避免两处各挑各的字体。 */
val cjkSerifFamilyName: String = firstInstalled(cjkSerifCandidates, Font.SERIF)
val latinSerifFamilyName: String = firstInstalled(latinSerifCandidates, Font.SERIF)

/** 打包的宋体子集（数字字母 + 常用汉字），替代 25MB 系统字体；缺字由 skia 回退系统字体。 */
// 路径必须无前导斜杠：Compose 用 contextClassLoader.getResourceAsStream 加载，带斜杠会静默回退。
private const val BUNDLED_CJK_SUBSET = "fonts/NotoSerifSC-subset.ttf"

/** 中文宋体按文件加载（族名加载在 Windows 上会静默回退无衬线）；优先包子集，缺失才退回系统字体。 */
private val cjkSerif: FontFamily by lazy {
    val bundled = ClassLoader.getSystemResource(BUNDLED_CJK_SUBSET) != null
    val systemFile = if (bundled) null else findCjkSerifFile()
    @OptIn(ExperimentalTextApi::class)
    when {
        bundled -> FontFamily(platformFont(BUNDLED_CJK_SUBSET, FontWeight.Normal))
        systemFile != null -> FontFamily(platformFont(systemFile, FontWeight.Normal))
        else -> FontFamily(cjkSerifFamilyName)
    }
}

@OptIn(ExperimentalTextApi::class)
private val latinSerif = FontFamily(latinSerifFamilyName)

private val fontDirs: List<File> = listOfNotNull(
    System.getenv("WINDIR")?.let { File(it, "Fonts") },
    System.getenv("LOCALAPPDATA")?.let { File(it, "Microsoft/Windows/Fonts") },
).filter { it.isDirectory }

/** 按文件名前缀找开源宋体：Noto Serif SC（思源宋体）优先。 */
private fun findCjkSerifFile(): File? = fontDirs.asSequence()
    .flatMap { dir -> dir.listFiles()?.asSequence() ?: emptySequence() }
    .firstOrNull { file ->
        file.isFile && cjkSerifFilePrefixes.any { prefix -> file.name.startsWith(prefix, ignoreCase = true) }
    }

private val cjkSerifFilePrefixes = listOf("NotoSerifSC", "NotoSerifCJKsc", "SourceHanSerifSC", "SourceHanSerif")

/** 中文标点也算 CJK（否则标点会被切到拉丁字体，和汉字风格不一致）。 */
private fun isCjkCodePoint(codePoint: Int): Boolean = when (Character.UnicodeScript.of(codePoint)) {
    Character.UnicodeScript.HAN,
    Character.UnicodeScript.HIRAGANA,
    Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.HANGUL,
    -> true

    else -> codePoint in 0x3000..0x303F || codePoint in 0xFF00..0xFFEF || codePoint in 0xFE30..0xFE4F
}

/**
 * 按字符脚本切成「汉字」与「拉丁」两类，拉丁段套 Times New Roman。
 * Compose 的 FontFamily 不支持按脚本回退，只能在这里手工分段（混排文案很常见：`0.0.0.0:8870/sms`、密钥）。
 */
fun localizedText(text: String): AnnotatedString {
    if (text.isEmpty()) return AnnotatedString(text)
    val builder = AnnotatedString.Builder(text)
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        val cjk = isCjkCodePoint(codePoint)
        var end = index + Character.charCount(codePoint)
        while (end < text.length) {
            val next = text.codePointAt(end)
            if (isCjkCodePoint(next) != cjk) break
            end += Character.charCount(next)
        }
        if (!cjk) builder.addStyle(SpanStyle(fontFamily = latinSerif), index, end)
        index = end
    }
    return builder.toAnnotatedString()
}

/** 基础字体是宋体，拉丁段由 [localizedText] 覆写成 Times New Roman。 */
private fun Typography.withSerifFamily(family: FontFamily): Typography = Typography(
    displayLarge = displayLarge.copy(fontFamily = family),
    displayMedium = displayMedium.copy(fontFamily = family),
    displaySmall = displaySmall.copy(fontFamily = family),
    headlineLarge = headlineLarge.copy(fontFamily = family),
    headlineMedium = headlineMedium.copy(fontFamily = family),
    headlineSmall = headlineSmall.copy(fontFamily = family),
    titleLarge = titleLarge.copy(fontFamily = family),
    titleMedium = titleMedium.copy(fontFamily = family),
    titleSmall = titleSmall.copy(fontFamily = family),
    bodyLarge = bodyLarge.copy(fontFamily = family),
    bodyMedium = bodyMedium.copy(fontFamily = family),
    bodySmall = bodySmall.copy(fontFamily = family),
    labelLarge = labelLarge.copy(fontFamily = family),
    labelMedium = labelMedium.copy(fontFamily = family),
    labelSmall = labelSmall.copy(fontFamily = family),
)

private val themeTypography = Typography().withSerifFamily(cjkSerif)

/** 暖灰底 + 青墨主色：比 Material 默认紫更贴「桌面工具」，暗色下也不刺眼。 */
private val lightColors = lightColorScheme(
    primary = Color(0xFF2F6B66),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFB4E3DD),
    onPrimaryContainer = Color(0xFF06201E),
    secondary = Color(0xFF4E635F),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD0E8E3),
    onSecondaryContainer = Color(0xFF0A1F1D),
    background = Color(0xFFF7F5F1),
    onBackground = Color(0xFF1B1C1B),
    surface = Color(0xFFF7F5F1),
    onSurface = Color(0xFF1B1C1B),
    surfaceVariant = Color(0xFFDDE4E1),
    onSurfaceVariant = Color(0xFF414846),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF2F1ED),
    surfaceContainer = Color(0xFFECEAE6),
    surfaceContainerHigh = Color(0xFFE6E4E0),
    surfaceContainerHighest = Color(0xFFE0DEDA),
    outline = Color(0xFF717876),
    outlineVariant = Color(0xFFC1C8C5),
)

private val darkColors = darkColorScheme(
    primary = Color(0xFF8ED3CB),
    onPrimary = Color(0xFF003733),
    primaryContainer = Color(0xFF154F4A),
    onPrimaryContainer = Color(0xFFB0EFE8),
    secondary = Color(0xFFB2CCC6),
    onSecondary = Color(0xFF1D3532),
    secondaryContainer = Color(0xFF334B48),
    onSecondaryContainer = Color(0xFFCEE9E3),
    background = Color(0xFF141716),
    onBackground = Color(0xFFE1E3E1),
    surface = Color(0xFF141716),
    onSurface = Color(0xFFE1E3E1),
    surfaceVariant = Color(0xFF3F4947),
    onSurfaceVariant = Color(0xFFBFC9C6),
    surfaceContainerLowest = Color(0xFF0E1110),
    surfaceContainerLow = Color(0xFF1A1D1C),
    surfaceContainer = Color(0xFF1E2120),
    surfaceContainerHigh = Color(0xFF282B2A),
    surfaceContainerHighest = Color(0xFF333736),
    outline = Color(0xFF899390),
    outlineVariant = Color(0xFF3F4947),
)

/** 用户选择的主题模式；默认跟随系统。 */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** 主题选择落盘到用户级 Preferences，重启后保持上次选择。 */
object ThemePreference {

    private const val KEY_THEME_MODE = "themeMode"

    private val prefs = Preferences.userRoot().node("io/winping/desktop")

    var mode by mutableStateOf(
        runCatching { ThemeMode.valueOf(prefs.get(KEY_THEME_MODE, ThemeMode.SYSTEM.name)) }
            .getOrDefault(ThemeMode.SYSTEM),
    )
        private set

    fun select(next: ThemeMode) {
        mode = next
        runCatching { prefs.put(KEY_THEME_MODE, next.name) }
    }
}

/**
 * 系统深浅色：Windows 把偏好写在 HKCU\...\Themes\Personalize 的 AppsUseLightTheme（0 = 暗色）。
 * 只读注册表、不做配置项 —— 用户已经在系统里选过了。
 */
object SystemTheme {

    private const val THEME_KEY = """HKCU\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize"""
    private const val THEME_VALUE = "AppsUseLightTheme"

    /** 轮询间隔：主题切换很少发生，没必要盯得太紧。 */
    internal const val POLL_INTERVAL_MS = 5_000L

    /** 注意声明顺序：isDark 的初值要在 DARK_VALUE 之后算，否则读到 null 正则。 */
    private val darkValue = Regex("""AppsUseLightTheme\s+REG_DWORD\s+0x0\b""")

    @Volatile
    var isDark: Boolean = queryDark()
        private set

    private var lastCheckAt = System.currentTimeMillis()

    /** 多个窗口各有一条轮询，这里做节流，避免每 5 秒开好几遍 reg 进程。 */
    fun refresh() {
        synchronized(this) {
            val now = System.currentTimeMillis()
            if (now - lastCheckAt < POLL_INTERVAL_MS) return
            lastCheckAt = now
            isDark = queryDark()
        }
    }

    /** 刚切回「跟随系统」时立刻取一次，不等下一个轮询周期。 */
    fun forceRefresh() {
        synchronized(this) {
            lastCheckAt = System.currentTimeMillis()
            isDark = queryDark()
        }
    }

    private fun queryDark(): Boolean = runCatching {
        val process = ProcessBuilder("reg", "query", THEME_KEY, "/v", THEME_VALUE)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        // 读不到（非 Windows / 注册表被锁）按浅色处理，至少不会默认掉进暗色。
        process.waitFor() == 0 && darkValue.containsMatchIn(output)
    }.getOrDefault(false)
}

/** 全局主题：模式跟随 [ThemePreference]，字体统一走宋体 + Times New Roman。 */
@Composable
fun WinPingTheme(content: @Composable () -> Unit) {
    val mode = ThemePreference.mode
    var systemDark by remember { mutableStateOf(SystemTheme.isDark) }

    // 只有「跟随系统」才轮询，固定浅/深色时不做无用功。
    LaunchedEffect(mode) {
        if (mode != ThemeMode.SYSTEM) return@LaunchedEffect
        SystemTheme.forceRefresh()
        systemDark = SystemTheme.isDark
        while (true) {
            delay(SystemTheme.POLL_INTERVAL_MS)
            SystemTheme.refresh()
            systemDark = SystemTheme.isDark
        }
    }

    val dark = when (mode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> systemDark
    }
    MaterialTheme(
        colorScheme = if (dark) darkColors else lightColors,
        typography = themeTypography,
        content = content,
    )
}

/** 右上角的主题切换：三个选项（跟随系统 / 浅色 / 深色），默认跟随系统。 */
@Composable
fun ThemeModeSelector(modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    val labels = mapOf(
        ThemeMode.SYSTEM to Strings.THEME_SYSTEM,
        ThemeMode.LIGHT to Strings.THEME_LIGHT,
        ThemeMode.DARK to Strings.THEME_DARK,
    )

    Box(modifier) {
        TextButton(onClick = { expanded = true }) {
            AppText(labels.getValue(ThemePreference.mode), style = MaterialTheme.typography.labelLarge)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ThemeMode.entries.forEach { entry ->
                DropdownMenuItem(
                    text = { AppText(labels.getValue(entry)) },
                    onClick = {
                        ThemePreference.select(entry)
                        expanded = false
                    },
                    // 勾选当前项，避免用户反复点开确认。
                    trailingIcon = {
                        if (ThemePreference.mode == entry) {
                            Icon(Icons.Outlined.Check, contentDescription = null)
                        }
                    },
                )
            }
        }
    }
}

/** 界面统一入口：把混排文案按脚本拆开后再交给 Text，中文宋体 + 拉丁 Times New Roman。 */
@Composable
fun AppText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
) {
    Text(text = localizedText(text), modifier = modifier, style = style, color = color)
}

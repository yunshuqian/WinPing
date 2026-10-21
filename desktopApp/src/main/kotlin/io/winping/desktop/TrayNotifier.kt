package io.winping.desktop

import io.winping.desktop.ui.Strings
import io.winping.desktop.ui.SystemTheme
import io.winping.desktop.ui.cjkSerifFamilyName
import java.awt.Color
import java.awt.Font
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.ItemEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.BorderFactory
import javax.swing.JCheckBoxMenuItem
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JWindow
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.border.EmptyBorder

/**
 * 系统托盘：常驻入口 + 落地气泡。关窗隐藏后靠它回到主窗口 / 真正退出。
 *
 * 占用只有一枚托盘图标 —— 无常驻线程、无定时器；弹气泡只在落地那一刻。
 * 环境不支持托盘（远程桌面 / 精简系统）时静默降级，不影响收码主链路。
 */
internal class TrayNotifier(
    private val log: (String) -> Unit,
    private val isAutoStartEnabled: () -> Boolean,
    private val onShowWindow: () -> Unit,
    private val onToggleAutoStart: (Boolean) -> Unit,
    private val onExit: () -> Unit,
) {
    private var icon: TrayIcon? = null
    private var hideHintShown = false

    fun notifyLanded(seq: Long) {
        show(Strings.NOTIFY_LANDED_TITLE, Strings.notifyLanded(seq))
    }

    /** 首次关窗时提醒一句去向，免得用户以为程序退出了。 */
    fun notifyHideHint() {
        if (hideHintShown) return
        hideHintShown = true
        show(Strings.NOTIFY_HIDE_HINT_TITLE, Strings.NOTIFY_HIDE_HINT_BODY)
    }

    private fun show(title: String, text: String) {
        runCatching {
            val trayIcon = icon ?: createIcon() ?: return
            trayIcon.displayMessage(title, text, TrayIcon.MessageType.INFO)
        }.onFailure { log("ui/tray: ${it.message}") }
    }

    private fun createIcon(): TrayIcon? {
        if (!SystemTray.isSupported()) return null
        return runCatching {
            if (SwingUtilities.isEventDispatchThread()) {
                buildIcon()
            } else {
                var created: TrayIcon? = null
                SwingUtilities.invokeAndWait { created = buildIcon() }
                created
            }
        }.onFailure { log("ui/tray: ${it.message}") }.getOrNull()
    }

    /**
     * 托盘菜单必须用 Swing，不能用 AWT 原生菜单：Windows 下原生菜单给中文渲染成方块
     * （`MenuItem.setFont` 对原生菜单无效），Swing 显式指定中文字体才正常。
     */
    private fun buildIcon(): TrayIcon? = runCatching {
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }

        val menuFont = cjkMenuFont()
        val popup = JPopupMenu().apply {
            // 托盘弹出的是顶层窗口，不用轻量 popup，避免被窗口裁剪。
            isLightWeightPopupEnabled = false
            isOpaque = true
        }
        // 弹窗锚点按需创建：一枚 1x1 窗口，只在右键时才出现并挪到鼠标处。
        var invoker: JWindow? = null
        val showItem = JMenuItem(Strings.TRAY_SHOW_WINDOW).apply {
            font = menuFont
            addActionListener { onShowWindow() }
        }
        val autoStartItem = JCheckBoxMenuItem(Strings.TRAY_AUTO_START).apply {
            font = menuFont
            state = isAutoStartEnabled()
            addItemListener { event ->
                onToggleAutoStart(event.stateChange == ItemEvent.SELECTED)
            }
        }
        val exitItem = JMenuItem(Strings.TRAY_EXIT).apply {
            font = menuFont
            // 移除图标再退：托盘不支持时 onExit 里没有可移除的图标，先收干净。
            addActionListener {
                removeIcon()
                onExit()
            }
        }
        popup.add(showItem)
        popup.add(autoStartItem)
        popup.addSeparator()
        popup.add(exitItem)
        val styledItems = listOf(showItem, autoStartItem, exitItem)

        TrayIcon(drawEnvelopeIcon(), "WinPing").also { trayIcon ->
            trayIcon.isImageAutoSize = true
            trayIcon.addMouseListener(object : MouseAdapter() {
                override fun mouseReleased(e: MouseEvent) {
                    if (!e.isPopupTrigger) return
                    // 菜单是常驻对象，弹出前自查开关状态，否则勾选会停在创建那一刻。
                    autoStartItem.state = isAutoStartEnabled()
                    // 每次弹出都重新取系统深浅色：用户刚切过主题也能跟上。
                    SystemTheme.refresh()
                    applyMenuColors(popup, styledItems, SystemTheme.isDark)
                    if (popup.isVisible) popup.isVisible = false
                    // Swing 弹窗的 invoker 必须是「正在显示」的组件，TrayIcon 不是 Component；
                    // 用 1x1 窗口当锚点，挪到鼠标处，弹窗就落在鼠标位置。
                    val anchor = invoker ?: JWindow().also {
                        it.setSize(1, 1)
                        it.isVisible = true
                        invoker = it
                    }
                    anchor.setLocation(e.x, e.y)
                    popup.show(anchor, 0, 0)
                }

                // 左键单击 = 显示主窗口，与菜单首项一致。
                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) onShowWindow()
                }
            })
            SystemTray.getSystemTray().add(trayIcon)
            icon = trayIcon
        }
    }.onFailure { log("ui/tray: ${it.message}") }.getOrNull()

    /** 菜单字体跟随界面字体的中文族（开源宋体），不用微软雅黑以免版权问题。 */
    private fun cjkMenuFont(): Font = Font(cjkSerifFamilyName, Font.PLAIN, MENU_FONT_SIZE)

    /**
     * 托盘菜单配色：跟主界面同一套暖灰/青墨色，避免默认系统样式在暗色任务栏上突兀。
     * 选中色走 UIManager（BasicMenuItemUI 在绘制时现取），其余直接落在组件上。
     */
    private fun applyMenuColors(popup: JPopupMenu, items: List<JMenuItem>, dark: Boolean) {
        val bg = if (dark) Color(0xFF1E2120.toInt()) else Color(0xFFFFFFFF.toInt())
        val fg = if (dark) Color(0xFFE1E3E1.toInt()) else Color(0xFF1B1C1B.toInt())
        val border = if (dark) Color(0xFF3F4947.toInt()) else Color(0xFFC1C8C5.toInt())
        val selectionBg = if (dark) Color(0xFF334B48.toInt()) else Color(0xFFD0E8E3.toInt())
        val selectionFg = if (dark) Color(0xFFCEE9E3.toInt()) else Color(0xFF0A1F1D.toInt())

        UIManager.put("MenuItem.selectionBackground", selectionBg)
        UIManager.put("MenuItem.selectionForeground", selectionFg)
        UIManager.put("CheckBoxMenuItem.selectionBackground", selectionBg)
        UIManager.put("CheckBoxMenuItem.selectionForeground", selectionFg)

        popup.background = bg
        popup.border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(border),
            EmptyBorder(MENU_PADDING, 0, MENU_PADDING, 0),
        )
        items.forEach { item ->
            item.background = bg
            item.foreground = fg
            item.isOpaque = true
            // 默认菜单项又高又空；收成 8×16 的内边距更像现代菜单。
            item.border = EmptyBorder(MENU_ITEM_PADDING_Y, MENU_ITEM_PADDING_X, MENU_ITEM_PADDING_Y, MENU_ITEM_PADDING_X)
        }
    }

    fun removeIcon() {
        runCatching {
            icon?.let { SystemTray.getSystemTray().remove(it) }
            icon = null
        }
    }

    /** 程序画一枚信封小图标，不引入图片资源。 */
    private fun drawEnvelopeIcon(): BufferedImage {
        val img = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = Color(0x29, 0x62, 0xFF)
        g.fillRoundRect(1, 3, 14, 10, 4, 4)
        g.color = Color.WHITE
        g.drawLine(2, 5, 8, 9)
        g.drawLine(14, 5, 8, 9)
        g.dispose()
        return img
    }

    private companion object {
        const val MENU_FONT_SIZE = 12
        const val MENU_PADDING = 4
        const val MENU_ITEM_PADDING_X = 16
        const val MENU_ITEM_PADDING_Y = 8
    }
}

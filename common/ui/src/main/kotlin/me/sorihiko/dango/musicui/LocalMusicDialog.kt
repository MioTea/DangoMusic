package me.sorihiko.dango.musicui

import me.sorihiko.dango.DangoClient
import me.sorihiko.dango.i18n.I18n
import me.sorihiko.dango.music.LocalMusic
import me.sorihiko.dango.music.MusicScreen
import me.sorihiko.dango.platform.Keys
import me.sorihiko.dango.ui.LayoutBounds
import me.sorihiko.dango.ui.ShapeStyle
import me.sorihiko.dango.ui.Theme
import me.sorihiko.dango.utils.Color

/** 本地音乐目录管理：跨平台路径输入、移除、重新扫描；不依赖任何系统文件选择器。 */
internal class LocalMusicDialog(private val screen: MusicScreen) {
    private val ui = screen.ui
    private val hits = mutableListOf<Hit>()

    var visible = false
        private set
    var inputFocused = false

    private var pathInput = ""
    private var inputRect = LayoutBounds()
    private var panelRect = LayoutBounds()
    private var message = ""

    fun open() {
        LocalMusic.ensureLoaded()
        visible = true
        inputFocused = true
        pathInput = ""
        message = ""
        screen.blurTextFields()
        inputFocused = true
    }

    fun close() {
        visible = false
        inputFocused = false
        message = ""
    }

    private fun pillButton(b: LayoutBounds, fill: Color, label: String, glyph: String? = null, action: () -> Unit) {
        val before = ui.hits.size
        ui.pill(b, fill, label, glyph, action)
        if (ui.hits.size > before) hits += ui.hits.removeAt(ui.hits.size - 1)
    }

    private fun add() {
        message = when (LocalMusic.addFolder(pathInput)) {
            LocalMusic.AddResult.ADDED -> {
                pathInput = ""
                I18n.text("Folder added")
            }
            LocalMusic.AddResult.DUPLICATE -> I18n.text("Folder already added")
            LocalMusic.AddResult.EMPTY -> I18n.text("Enter a folder path first")
            LocalMusic.AddResult.NOT_FOUND -> I18n.text("Folder does not exist")
            LocalMusic.AddResult.NOT_DIRECTORY -> I18n.text("This path is not a folder")
            LocalMusic.AddResult.ERROR -> I18n.text("Unable to add this folder")
        }
    }

    fun draw() {
        if (!visible) return
        val ctx = ui.ctx
        hits.clear()
        ctx.drawShape(LayoutBounds(0f, 0f, ui.lw, ui.lh), ShapeStyle(Color(0f, 0f, 0f, 0.45f)))

        LocalMusic.ensureLoaded()
        val w = 580f
        val h = minOf(450f, ui.lh - 50f).coerceAtLeast(300f)
        val box = LayoutBounds((ui.lw - w) / 2f, (ui.lh - h) / 2f, w, h)
        panelRect = box
        Theme.drawPanel(ctx, box, Theme.WINDOW_RADIUS, shadow = Theme.DIALOG_SHADOW)

        ui.text(I18n.text("Local music folders"), box.x + 22f, box.y + 18f, 18f, Theme.TEXT_PRIMARY, Theme.FONT_SEMIBOLD)
        val closeB = LayoutBounds(box.right - 40f, box.y + 12f, 26f, 26f)
        ctx.drawShape(closeB, ShapeStyle(if (ui.hover(closeB)) Theme.CARD_HOVER else Theme.CARD, 13f))
        ui.icon("×", closeB.x + 13f, closeB.y + 13f, 11f, Theme.TEXT_PRIMARY)
        hits += closeB to { close() }

        val note = I18n.text("Supported formats: MP3, FLAC, Ogg Vorbis. Put a same-name .lrc file beside an audio file for lyrics.")
        var y = box.y + 52f
        ui.wrap2(note, w - 44f, 10.5f).forEachIndexed { i, line ->
            ui.text(line, box.x + 22f, y + i * 15f, 10.5f, Theme.TEXT_SECONDARY)
        }
        y += 34f

        // 路径输入框
        inputRect = LayoutBounds(box.x + 22f, y, w - 44f - 86f, 34f)
        ui.card(inputRect, if (inputFocused) Theme.CARD_HOVER else Theme.CARD, 10f)
        if (inputFocused) ctx.drawShape(inputRect, ShapeStyle(Color(0f, 0f, 0f, 0f), 10f, 1f, RED))
        val caret = if (inputFocused && caretVisible()) "|" else ""
        val shown = pathInput + caret
        if (pathInput.isEmpty() && !inputFocused) {
            ui.text(I18n.text("Folder path (e.g. ~/Music or D:\\Music)"), inputRect.x + 12f, inputRect.y + 10f, 11f, Theme.TEXT_TERTIARY, Theme.FONT_MEDIUM)
        } else {
            var visibleText = shown
            while (visibleText.length > 1 && ui.width(visibleText, 12f) > inputRect.width - 24f) visibleText = visibleText.substring(1)
            ui.text(visibleText, inputRect.x + 12f, inputRect.y + 10f, 12f, Theme.TEXT_PRIMARY, Theme.FONT_MEDIUM)
        }
        hits += inputRect to { inputFocused = true }
        val addB = LayoutBounds(inputRect.right + 10f, y, 76f, 34f)
        pillButton(addB, RED, I18n.text("Add")) { add() }
        y += 46f

        // 操作按钮 + 扫描状态
        fun smallButton(label: String, x: Float, action: () -> Unit): Float {
            val bw = ui.width(label, 11f, Theme.FONT_SEMIBOLD) + 26f
            pillButton(LayoutBounds(x, y, bw, 28f), Color(1f, 1f, 1f, 0.12f), label, null, action)
            return x + bw + 8f
        }
        var bx = box.x + 22f
        bx = smallButton(I18n.text("Scan now"), bx) { LocalMusic.rescan() }
        val info = when {
            LocalMusic.scanning -> I18n.text("Scanning...")
            LocalMusic.status.isNotEmpty() -> I18n.message(LocalMusic.status)
            else -> I18n.format("%d local songs", LocalMusic.tracks.size)
        }
        ui.text(ui.trim(info, box.right - bx - 22f, 10.5f, Theme.FONT_MEDIUM), bx + 4f, y + 8f, 10.5f,
            if (LocalMusic.status.isNotEmpty() && !LocalMusic.scanning) RED else Theme.TEXT_SECONDARY, Theme.FONT_MEDIUM)
        y += 38f

        // 目录列表
        val listTop = y
        val listBottom = box.bottom - 42f
        val rowH = 32f
        val folders = LocalMusic.folders
        if (folders.isEmpty()) {
            ui.text(I18n.text("No local music folders yet. Add a folder path below."), box.x + 22f, listTop + 8f, 11f, Theme.TEXT_TERTIARY)
        } else {
            val maxRows = maxOf(1, ((listBottom - listTop) / rowH).toInt())
            var ry = listTop
            for ((index, folder) in folders.withIndex()) {
                if (index >= maxRows) {
                    ui.text(I18n.text("And ") + (folders.size - index) + I18n.text(" more"), box.x + 26f, ry + 4f, 10f, Theme.TEXT_TERTIARY)
                    break
                }
                val row = LayoutBounds(box.x + 22f, ry, w - 44f, rowH - 4f)
                ui.card(row, Theme.CARD, 9f)
                ui.icon("♫", row.x + 15f, row.y + row.height / 2f, 12f, Theme.TEXT_SECONDARY)
                ui.text(ui.trim(folder, row.width - 58f, 11f, Theme.FONT_MEDIUM), row.x + 30f, row.y + 8f, 11f, Theme.TEXT_PRIMARY, Theme.FONT_MEDIUM)
                val remove = LayoutBounds(row.right - 26f, row.y + 2f, 22f, row.height - 4f)
                if (ui.hover(remove)) ctx.drawShape(remove, ShapeStyle(Theme.CARD_HOVER, 8f))
                ui.icon("×", remove.x + 11f, remove.y + remove.height / 2f, 10f, Theme.TEXT_SECONDARY)
                hits += remove to {
                    LocalMusic.removeFolder(folder)
                    message = ""
                }
                ry += rowH
            }
        }

        val foot = if (message.isNotEmpty()) message else I18n.text("Same-name .lrc lyrics are loaded automatically. Local music stays private and cannot be shared in Listen Together.")
        ui.text(ui.trim(foot, w - 44f, 10f, Theme.FONT_MEDIUM), box.x + 22f, box.bottom - 26f, 10f,
            if (message.isNotEmpty()) RED else Theme.TEXT_TERTIARY, Theme.FONT_MEDIUM)
        hits += box to {}
    }

    fun mouseClicked(mx: Int, my: Int, button: Int): Boolean {
        if (!visible) return false
        if (!panelRect.contains(mx, my)) {
            close()
            return true
        }
        if (button == 0) hits.firstOrNull { it.first.contains(mx, my) }?.second?.invoke()
        return true
    }

    fun keyTyped(typedChar: Char, keyCode: Int): Boolean {
        if (!visible) return false
        if (keyCode == Keys.ESCAPE) {
            if (inputFocused && pathInput.isNotEmpty()) inputFocused = false else close()
            return true
        }
        if (!inputFocused) return true
        when {
            keyCode == Keys.RETURN || keyCode == Keys.NUMPADENTER -> add()
            keyCode == Keys.BACK -> if (pathInput.isNotEmpty()) pathInput = pathInput.dropLast(1)
            DangoClient.platform.ctrlDown && keyCode == Keys.V ->
                pathInput = (pathInput + DangoClient.platform.clipboard.replace(Regex("[\\r\\n]"), "")).take(500)
            DangoClient.platform.ctrlDown && keyCode == Keys.A -> pathInput = ""
            Keys.isAllowedChar(typedChar) -> pathInput = (pathInput + typedChar).take(500)
        }
        return true
    }
}

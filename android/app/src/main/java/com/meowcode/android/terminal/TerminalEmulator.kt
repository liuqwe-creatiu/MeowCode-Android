package com.meowcode.android.terminal

/**
 * 轻量 VT100 / xterm 终端仿真器：UTF-8 解码、ANSI 转义（光标、擦除、滚动区、插入/删除行列）、
 * SGR 16/256/真彩色、备用屏幕（vim/nano/top）、DEC 线框字符、宽字符（中文）、回滚缓冲。
 * 所有访问都需持有 [lock]。
 */
class TerminalEmulator(cols: Int, rows: Int, private val scrollbackMax: Int = 3000) {

    class Line(cols: Int) {
        var chars = IntArray(cols) { ' '.code }
        var fg = IntArray(cols) { DEFAULT }
        var bg = IntArray(cols) { DEFAULT }
        var attr = IntArray(cols)
        val size get() = chars.size

        fun set(x: Int, c: Int, f: Int, b: Int, a: Int) {
            chars[x] = c; fg[x] = f; bg[x] = b; attr[x] = a
        }

        fun clear(from: Int, to: Int, b: Int) {
            for (i in from.coerceAtLeast(0) until to.coerceAtMost(size)) set(i, ' '.code, DEFAULT, b, 0)
        }

        fun resize(n: Int) {
            val old = size
            chars = chars.copyOf(n); fg = fg.copyOf(n); bg = bg.copyOf(n); attr = attr.copyOf(n)
            for (i in old until n) set(i, ' '.code, DEFAULT, DEFAULT, 0)
        }

        fun isBlank(): Boolean {
            for (i in 0 until size) if (chars[i] != ' '.code || bg[i] != DEFAULT) return false
            return true
        }
    }

    val lock = Any()

    var cols = cols; private set
    var rows = rows; private set

    private var mainScreen = ArrayList<Line>()
    private var altScreen = ArrayList<Line>()
    var screen: ArrayList<Line> = mainScreen; private set
    val scrollback = ArrayDeque<Line>()
    var altActive = false; private set

    var cursorX = 0; private set
    var cursorY = 0; private set
    var cursorVisible = true; private set
    var appCursorKeys = false; private set
    var bracketedPaste = false; private set
    var title: String = ""; private set

    private var wrapPending = false
    private var autowrap = true
    private var insertMode = false
    private var scrollTop = 0
    private var scrollBottom = rows - 1

    private var curFg = DEFAULT
    private var curBg = DEFAULT
    private var curAttr = 0
    private var lineDrawing = false

    private var savedX = 0
    private var savedY = 0
    private var savedFg = DEFAULT
    private var savedBg = DEFAULT
    private var savedAttr = 0

    /** 仿真器需要回写给程序的数据（DSR/DA 应答） */
    var onResponse: ((ByteArray) -> Unit)? = null

    // 解析器状态
    private var state = S_GROUND
    private val params = IntArray(32)
    private var paramCount = 0
    private var paramStarted = false
    private var privateMarker = 0
    private var charsetTarget = 0
    private val oscBuf = StringBuilder()

    private var utf8Remaining = 0
    private var utf8Cp = 0

    init {
        repeat(rows) { mainScreen.add(Line(cols)); altScreen.add(Line(cols)) }
    }

    fun reset() = synchronized(lock) {
        mainScreen = ArrayList(); altScreen = ArrayList()
        repeat(rows) { mainScreen.add(Line(cols)); altScreen.add(Line(cols)) }
        screen = mainScreen; altActive = false; scrollback.clear()
        cursorX = 0; cursorY = 0; wrapPending = false; autowrap = true; insertMode = false
        scrollTop = 0; scrollBottom = rows - 1
        curFg = DEFAULT; curBg = DEFAULT; curAttr = 0; lineDrawing = false
        cursorVisible = true; appCursorKeys = false; bracketedPaste = false
        state = S_GROUND; utf8Remaining = 0
    }

    // ------------------------------------------------------------------ 输入

    fun append(data: ByteArray, len: Int) = synchronized(lock) {
        for (i in 0 until len) {
            val b = data[i].toInt() and 0xff
            if (utf8Remaining > 0) {
                if ((b and 0xC0) == 0x80) {
                    utf8Cp = (utf8Cp shl 6) or (b and 0x3F)
                    utf8Remaining--
                    if (utf8Remaining == 0) process(utf8Cp)
                    continue
                } else {
                    utf8Remaining = 0
                    process(0xFFFD)
                }
            }
            when {
                b < 0x80 -> process(b)
                (b and 0xE0) == 0xC0 -> { utf8Cp = b and 0x1F; utf8Remaining = 1 }
                (b and 0xF0) == 0xE0 -> { utf8Cp = b and 0x0F; utf8Remaining = 2 }
                (b and 0xF8) == 0xF0 -> { utf8Cp = b and 0x07; utf8Remaining = 3 }
                else -> process(0xFFFD)
            }
        }
    }

    private fun process(c: Int) {
        when (state) {
            S_GROUND -> when {
                c == 0x1B -> state = S_ESC
                c < 0x20 || c == 0x7F -> control(c)
                else -> printChar(c)
            }
            S_ESC -> escape(c)
            S_CSI -> when {
                c == 0x1B -> state = S_ESC
                c < 0x20 -> control(c)
                else -> csiChar(c)
            }
            S_OSC -> when (c) {
                0x07 -> { oscEnd(); state = S_GROUND }
                0x1B -> state = S_OSC_ESC
                else -> if (oscBuf.length < 4096) oscBuf.appendCodePoint(c)
            }
            S_OSC_ESC -> { oscEnd(); state = if (c == '\\'.code) S_GROUND else S_GROUND }
            S_CHARSET -> {
                if (charsetTarget == 0) lineDrawing = c == '0'.code
                state = S_GROUND
            }
            S_ESC_SKIP -> state = S_GROUND
        }
    }

    private fun oscEnd() {
        val s = oscBuf.toString()
        oscBuf.setLength(0)
        val sep = s.indexOf(';')
        if (sep > 0) {
            val code = s.substring(0, sep)
            if (code == "0" || code == "2") title = s.substring(sep + 1)
        }
    }

    private fun control(c: Int) {
        when (c) {
            0x07 -> {}
            0x08 -> { if (cursorX > 0) cursorX--; wrapPending = false }
            0x09 -> { cursorX = ((cursorX / 8 + 1) * 8).coerceAtMost(cols - 1); wrapPending = false }
            0x0A, 0x0B, 0x0C -> lineFeed()
            0x0D -> { cursorX = 0; wrapPending = false }
            0x0E, 0x0F -> {}
        }
    }

    private fun escape(c: Int) {
        state = S_GROUND
        when (c.toChar()) {
            '[' -> {
                state = S_CSI; paramCount = 0; paramStarted = false; privateMarker = 0
                params.fill(-1)
            }
            ']' -> { state = S_OSC; oscBuf.setLength(0) }
            '(' -> { state = S_CHARSET; charsetTarget = 0 }
            ')', '*', '+' -> { state = S_CHARSET; charsetTarget = 1 }
            '#', '%' -> state = S_ESC_SKIP
            '7' -> saveCursor()
            '8' -> restoreCursor()
            'D' -> lineFeed()
            'E' -> { cursorX = 0; lineFeed() }
            'M' -> reverseIndex()
            'c' -> {
                val r = onResponse
                reset()
                onResponse = r
            }
            else -> {}
        }
    }

    // ------------------------------------------------------------------ 打印

    private fun printChar(cp: Int) {
        var c = cp
        if (lineDrawing && c in 0x60..0x7E) c = DEC_GRAPHICS[c - 0x60]
        val w = charWidth(c)
        if (w == 0) return
        if (wrapPending) {
            wrapPending = false
            if (autowrap) { cursorX = 0; lineFeed() }
        }
        if (w == 2 && cursorX == cols - 1) {
            screen[cursorY].clear(cursorX, cols, curBg)
            if (autowrap) { cursorX = 0; lineFeed() } else return
        }
        val line = screen[cursorY]
        if (insertMode) insertChars(w)
        line.set(cursorX, c, curFg, curBg, curAttr)
        if (w == 2 && cursorX + 1 < cols) line.set(cursorX + 1, WIDE_TAIL, curFg, curBg, curAttr)
        cursorX += w
        if (cursorX >= cols) { cursorX = cols - 1; wrapPending = true }
    }

    // ------------------------------------------------------------------ 滚动

    private fun blank() = Line(cols).also { if (curBg != DEFAULT) it.clear(0, cols, curBg) }

    private fun lineFeed() {
        wrapPending = false
        if (cursorY == scrollBottom) scrollUp(1)
        else if (cursorY < rows - 1) cursorY++
    }

    private fun reverseIndex() {
        wrapPending = false
        if (cursorY == scrollTop) scrollDown(1)
        else if (cursorY > 0) cursorY--
    }

    private fun scrollUp(n: Int) {
        repeat(n.coerceAtMost(scrollBottom - scrollTop + 1)) {
            val removed = screen.removeAt(scrollTop)
            if (!altActive && scrollTop == 0) {
                scrollback.addLast(removed)
                while (scrollback.size > scrollbackMax) scrollback.removeFirst()
            }
            screen.add(scrollBottom, blank())
        }
    }

    private fun scrollDown(n: Int) {
        repeat(n.coerceAtMost(scrollBottom - scrollTop + 1)) {
            screen.removeAt(scrollBottom)
            screen.add(scrollTop, blank())
        }
    }

    // ------------------------------------------------------------------ CSI

    private fun csiChar(c: Int) {
        when (c) {
            in '0'.code..'9'.code -> {
                if (!paramStarted) { paramStarted = true; if (paramCount == 0) paramCount = 1 }
                val idx = paramCount - 1
                if (idx < params.size) {
                    val cur = if (params[idx] < 0) 0 else params[idx]
                    params[idx] = (cur * 10 + (c - '0'.code)).coerceAtMost(99999)
                }
            }
            ';'.code, ':'.code -> {
                if (paramCount == 0) paramCount = 1
                if (paramCount < params.size) paramCount++
                paramStarted = true
            }
            '?'.code, '>'.code, '='.code, '<'.code -> privateMarker = c
            in 0x20..0x2F -> {} // 中间字符，忽略
            in 0x40..0x7E -> { state = S_GROUND; csiDispatch(c.toChar()) }
            else -> state = S_GROUND
        }
    }

    private fun raw(i: Int): Int = if (i < paramCount) params[i] else -1
    private fun pd(i: Int, def: Int): Int = raw(i).let { if (it <= 0) def else it }
    private fun pz(i: Int): Int = raw(i).let { if (it < 0) 0 else it }

    private fun csiDispatch(f: Char) {
        if (privateMarker == '?'.code) {
            when (f) {
                'h', 'l' -> {
                    val on = f == 'h'
                    for (i in 0 until maxOf(paramCount, 1)) when (pz(i)) {
                        1 -> appCursorKeys = on
                        7 -> autowrap = on
                        25 -> cursorVisible = on
                        47, 1047 -> setAlt(on, false)
                        1049 -> setAlt(on, true)
                        2004 -> bracketedPaste = on
                    }
                }
            }
            return
        }
        if (privateMarker == '>'.code) {
            if (f == 'c') respond("\u001b[>1;10;0c")
            return
        }
        wrapPending = false
        when (f) {
            'A' -> cursorY = (cursorY - pd(0, 1)).coerceAtLeast(if (cursorY >= scrollTop) scrollTop else 0)
            'B', 'e' -> cursorY = (cursorY + pd(0, 1)).coerceAtMost(if (cursorY <= scrollBottom) scrollBottom else rows - 1)
            'C', 'a' -> cursorX = (cursorX + pd(0, 1)).coerceAtMost(cols - 1)
            'D' -> cursorX = (cursorX - pd(0, 1)).coerceAtLeast(0)
            'E' -> { cursorX = 0; cursorY = (cursorY + pd(0, 1)).coerceAtMost(rows - 1) }
            'F' -> { cursorX = 0; cursorY = (cursorY - pd(0, 1)).coerceAtLeast(0) }
            'G', '`' -> cursorX = (pd(0, 1) - 1).coerceIn(0, cols - 1)
            'd' -> cursorY = (pd(0, 1) - 1).coerceIn(0, rows - 1)
            'H', 'f' -> {
                cursorY = (pd(0, 1) - 1).coerceIn(0, rows - 1)
                cursorX = (pd(1, 1) - 1).coerceIn(0, cols - 1)
            }
            'J' -> when (pz(0)) {
                0 -> {
                    screen[cursorY].clear(cursorX, cols, curBg)
                    for (y in cursorY + 1 until rows) screen[y].clear(0, cols, curBg)
                }
                1 -> {
                    for (y in 0 until cursorY) screen[y].clear(0, cols, curBg)
                    screen[cursorY].clear(0, cursorX + 1, curBg)
                }
                2 -> for (y in 0 until rows) screen[y].clear(0, cols, curBg)
                3 -> { scrollback.clear(); for (y in 0 until rows) screen[y].clear(0, cols, curBg) }
            }
            'K' -> when (pz(0)) {
                0 -> screen[cursorY].clear(cursorX, cols, curBg)
                1 -> screen[cursorY].clear(0, cursorX + 1, curBg)
                2 -> screen[cursorY].clear(0, cols, curBg)
            }
            'L' -> if (cursorY in scrollTop..scrollBottom) {
                repeat(pd(0, 1).coerceAtMost(scrollBottom - cursorY + 1)) {
                    screen.removeAt(scrollBottom); screen.add(cursorY, blank())
                }
                cursorX = 0
            }
            'M' -> if (cursorY in scrollTop..scrollBottom) {
                repeat(pd(0, 1).coerceAtMost(scrollBottom - cursorY + 1)) {
                    screen.removeAt(cursorY); screen.add(scrollBottom, blank())
                }
                cursorX = 0
            }
            '@' -> insertChars(pd(0, 1))
            'P' -> {
                val n = pd(0, 1).coerceAtMost(cols - cursorX)
                val l = screen[cursorY]
                for (x in cursorX until cols - n) l.set(x, l.chars[x + n], l.fg[x + n], l.bg[x + n], l.attr[x + n])
                l.clear(cols - n, cols, curBg)
            }
            'X' -> screen[cursorY].clear(cursorX, cursorX + pd(0, 1), curBg)
            'S' -> scrollUp(pd(0, 1))
            'T' -> scrollDown(pd(0, 1))
            'm' -> sgr()
            'r' -> {
                val top = pd(0, 1) - 1
                val bottom = pd(1, rows) - 1
                if (top < bottom && bottom < rows) { scrollTop = top; scrollBottom = bottom }
                cursorX = 0; cursorY = 0
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
            'h', 'l' -> if (pz(0) == 4) insertMode = f == 'h'
            'n' -> when (pz(0)) {
                5 -> respond("\u001b[0n")
                6 -> respond("\u001b[${cursorY + 1};${cursorX + 1}R")
            }
            'c' -> respond("\u001b[?62;22c")
            else -> {}
        }
    }

    private fun insertChars(n0: Int) {
        val n = n0.coerceAtMost(cols - cursorX)
        val l = screen[cursorY]
        for (x in cols - 1 downTo cursorX + n) l.set(x, l.chars[x - n], l.fg[x - n], l.bg[x - n], l.attr[x - n])
        l.clear(cursorX, cursorX + n, curBg)
    }

    private fun sgr() {
        if (paramCount == 0) { curFg = DEFAULT; curBg = DEFAULT; curAttr = 0; return }
        var i = 0
        while (i < paramCount) {
            when (val p = pz(i)) {
                0 -> { curFg = DEFAULT; curBg = DEFAULT; curAttr = 0 }
                1 -> curAttr = curAttr or A_BOLD
                2 -> curAttr = curAttr or A_DIM
                3 -> curAttr = curAttr or A_ITALIC
                4 -> curAttr = curAttr or A_UNDERLINE
                7 -> curAttr = curAttr or A_INVERSE
                8 -> curAttr = curAttr or A_HIDDEN
                9 -> curAttr = curAttr or A_STRIKE
                21, 22 -> curAttr = curAttr and (A_BOLD or A_DIM).inv()
                23 -> curAttr = curAttr and A_ITALIC.inv()
                24 -> curAttr = curAttr and A_UNDERLINE.inv()
                27 -> curAttr = curAttr and A_INVERSE.inv()
                28 -> curAttr = curAttr and A_HIDDEN.inv()
                29 -> curAttr = curAttr and A_STRIKE.inv()
                in 30..37 -> curFg = p - 30
                39 -> curFg = DEFAULT
                in 40..47 -> curBg = p - 40
                49 -> curBg = DEFAULT
                in 90..97 -> curFg = p - 90 + 8
                in 100..107 -> curBg = p - 100 + 8
                38, 48 -> {
                    var color = DEFAULT
                    when (pz(i + 1)) {
                        5 -> { color = pz(i + 2).coerceIn(0, 255); i += 2 }
                        2 -> {
                            color = TRUECOLOR or (pz(i + 2).coerceIn(0, 255) shl 16) or
                                (pz(i + 3).coerceIn(0, 255) shl 8) or pz(i + 4).coerceIn(0, 255)
                            i += 4
                        }
                    }
                    if (p == 38) curFg = color else curBg = color
                }
            }
            i++
        }
    }

    private fun setAlt(on: Boolean, saveRestore: Boolean) {
        if (on == altActive) return
        if (on) {
            if (saveRestore) saveCursor()
            altScreen.forEach { it.clear(0, it.size, DEFAULT) }
            screen = altScreen
        } else {
            screen = mainScreen
            if (saveRestore) restoreCursor()
        }
        altActive = on
        cursorX = cursorX.coerceIn(0, cols - 1); cursorY = cursorY.coerceIn(0, rows - 1)
    }

    private fun saveCursor() {
        savedX = cursorX; savedY = cursorY; savedFg = curFg; savedBg = curBg; savedAttr = curAttr
    }

    private fun restoreCursor() {
        cursorX = savedX.coerceIn(0, cols - 1); cursorY = savedY.coerceIn(0, rows - 1)
        curFg = savedFg; curBg = savedBg; curAttr = savedAttr; wrapPending = false
    }

    private fun respond(s: String) {
        onResponse?.invoke(s.toByteArray(Charsets.UTF_8))
    }

    // ------------------------------------------------------------------ 尺寸

    fun resize(newCols: Int, newRows: Int) = synchronized(lock) {
        if (newCols == cols && newRows == rows) return@synchronized
        if (newCols < 2 || newRows < 2) return@synchronized
        for (scr in listOf(mainScreen, altScreen)) {
            val isMain = scr === mainScreen
            scr.forEach { it.resize(newCols) }
            var excess = scr.size - newRows
            var cy = if (scr === screen) cursorY else scr.size - 1
            while (excess > 0 && scr.size - 1 > cy && scr.last().isBlank()) { scr.removeAt(scr.size - 1); excess-- }
            while (excess > 0) {
                val l = scr.removeAt(0)
                if (isMain) { scrollback.addLast(l); while (scrollback.size > scrollbackMax) scrollback.removeFirst() }
                cy--; excess--
            }
            while (scr.size < newRows) {
                if (isMain && scrollback.isNotEmpty() && scr === screen && cy >= 0) {
                    val l = scrollback.removeLast(); l.resize(newCols); scr.add(0, l); cy++
                } else scr.add(Line(newCols))
            }
            if (scr === screen) cursorY = cy
        }
        cols = newCols; rows = newRows
        cursorX = cursorX.coerceIn(0, cols - 1)
        cursorY = cursorY.coerceIn(0, rows - 1)
        scrollTop = 0; scrollBottom = rows - 1
        wrapPending = false
    }

    companion object {
        const val DEFAULT = -1
        const val TRUECOLOR = 0x1000000
        const val WIDE_TAIL = 0

        const val A_BOLD = 1
        const val A_UNDERLINE = 2
        const val A_INVERSE = 4
        const val A_ITALIC = 8
        const val A_DIM = 16
        const val A_STRIKE = 32
        const val A_HIDDEN = 64

        private const val S_GROUND = 0
        private const val S_ESC = 1
        private const val S_CSI = 2
        private const val S_OSC = 3
        private const val S_OSC_ESC = 4
        private const val S_CHARSET = 5
        private const val S_ESC_SKIP = 6

        private val DEC_GRAPHICS = intArrayOf(
            0x25C6, 0x2592, 0x2409, 0x240C, 0x240D, 0x240A, 0x00B0, 0x00B1,
            0x2424, 0x240B, 0x2518, 0x2510, 0x250C, 0x2514, 0x253C, 0x23BA,
            0x23BB, 0x2500, 0x23BC, 0x23BD, 0x251C, 0x2524, 0x2534, 0x252C,
            0x2502, 0x2264, 0x2265, 0x03C0, 0x2260, 0x00A3, 0x00B7,
        )

        fun charWidth(c: Int): Int {
            if (c in 0x0300..0x036F || c in 0x200B..0x200F || c == 0xFE0F) return 0
            if (c in 0x1100..0x115F || c in 0x2E80..0x303E || c in 0x3041..0x33FF ||
                c in 0x3400..0x4DBF || c in 0x4E00..0x9FFF || c in 0xA000..0xA4CF ||
                c in 0xAC00..0xD7A3 || c in 0xF900..0xFAFF || c in 0xFE30..0xFE4F ||
                c in 0xFF00..0xFF60 || c in 0xFFE0..0xFFE6 || c in 0x1F300..0x1F64F ||
                c in 0x1F900..0x1F9FF || c in 0x20000..0x3FFFD
            ) return 2
            return 1
        }
    }

    /** 回滚区 + 屏幕的纯文本 */
    fun screenText(): String = synchronized(lock) {
        val sb = StringBuilder()
        fun line(l: Line) {
            for (c in l.chars) sb.appendCodePoint(if (c == 0) ' '.code else c)
            sb.append('\n')
        }
        scrollback.forEach { line(it) }
        screen.forEach { line(it) }
        sb.toString()
    }
}

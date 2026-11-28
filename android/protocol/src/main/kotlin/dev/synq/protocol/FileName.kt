package dev.synq.protocol

/** File name sanitizing, PROTOCOL.md section 9. */
object FileName {
    private fun utf8Width(cp: Int) = when {
        cp < 0x80 -> 1
        cp < 0x800 -> 2
        cp < 0x10000 -> 3
        else -> 4
    }

    fun sanitize(input: String): String {
        var cps = input.codePoints().toArray().toMutableList()
        // 1. Last component after / or \.
        val slash = cps.indexOfLast { it == '/'.code || it == '\\'.code }
        if (slash >= 0) cps = cps.subList(slash + 1, cps.size).toMutableList()
        // 2. Control and bidirectional formatting characters.
        cps.removeAll {
            it < 0x20 || it in 0x7F..0x9F || it == 0x200E || it == 0x200F || it in 0x202A..0x202E || it in 0x2066..0x2069
        }
        // 3. ":" -> "_".
        cps = cps.map { if (it == ':'.code) '_'.code else it }.toMutableList()
        // 4. Trailing spaces and dots.
        fun trimEnd(l: MutableList<Int>) {
            while (l.isNotEmpty() && (l.last() == ' '.code || l.last() == '.'.code)) l.removeAt(l.size - 1)
        }
        trimEnd(cps)
        // 5. Leading spaces, then leading dots -> "_".
        while (cps.isNotEmpty() && cps.first() == ' '.code) cps.removeAt(0)
        var i = 0
        while (i < cps.size && cps[i] == '.'.code) { cps[i] = '_'.code; i++ }
        // 6. Empty -> "file".
        if (cps.isEmpty()) return "file"
        // 7. At most 255 UTF-8 bytes, keeping a short extension.
        fun bytes(l: List<Int>) = l.sumOf { utf8Width(it) }
        if (bytes(cps) > 255) {
            val dot = cps.lastIndexOf('.'.code)
            var stem: MutableList<Int> = cps
            var ext: List<Int> = emptyList()
            if (dot > 0 && bytes(cps.subList(dot, cps.size)) <= 32) {
                stem = cps.subList(0, dot).toMutableList()
                ext = cps.subList(dot, cps.size).toList()
            }
            var total = bytes(stem) + bytes(ext)
            while (total > 255 && stem.isNotEmpty()) total -= utf8Width(stem.removeAt(stem.size - 1))
            cps = (stem + ext).toMutableList()
            trimEnd(cps)
        }
        return String(cps.toIntArray(), 0, cps.size)
    }
}

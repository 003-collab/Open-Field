package com.openfield.core.survey

/**
 * Linework from point codes.
 *
 * A point's code is read as: `FEATURE [string number] [control]`, separated by spaces, for example `EP`, `EP 2`, `EP START`, `FENCE 3 END`, `BLDG CLOSE`.
 * The feature must be a LINE or AREA code in the feature library; point features never connect. Control words (any case):
 *   START (or BEGIN, B)  start a new string at this point, ending any open string with the same feature and number
 *   END   (or E)         add this point and end the string
 *   CLOSE (or C)         add this point, close back to the string's first point and end it
 * A coded point with no control word continues the open string of its feature and number, or starts one. AREA features always close.
 * Strings are built in the order the points were stored. These words are this app's own convention, not Trimble's.
 */
enum class LineControl { START, END, CLOSE }

data class ParsedCode(val feature: String, val stringId: String, val control: LineControl?)

object CodeParser {
    private val start = setOf("START", "BEGIN", "B")
    private val end = setOf("END", "E")
    private val close = setOf("CLOSE", "C")
    /** The code text for a feature, string number and control word, leaving the string number out when it is 1. */
    fun compose(feature: String, stringId: String, control: LineControl?): String =
        listOfNotNull(feature, stringId.takeIf { it != "1" }, control?.name).joinToString(" ")

    fun parse(raw: String): ParsedCode {
        val tokens = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return ParsedCode("", "1", null)
        var id = "1"; var control: LineControl? = null
        for (t in tokens.drop(1)) {
            val u = t.uppercase()
            when {
                u in start -> control = LineControl.START
                u in end -> control = LineControl.END
                u in close -> control = LineControl.CLOSE
                t.all { it.isDigit() } -> id = t
            }
        }
        return ParsedCode(tokens[0], id, control)
    }
}

data class LineworkString(val feature: String, val stringId: String, val pointNames: List<String>, val closed: Boolean, val type: FeatureType)

object Linework {
    fun build(points: List<SurveyPoint>, library: FeatureCodeLibrary): List<LineworkString> {
        val open = LinkedHashMap<Pair<String, String>, MutableList<String>>()
        val types = HashMap<String, FeatureType>()
        val out = ArrayList<LineworkString>()
        fun finish(key: Pair<String, String>, closed: Boolean) {
            val l = open.remove(key) ?: return
            val type = types[key.first] ?: FeatureType.LINE
            if (l.size >= 2) out.add(LineworkString(key.first, key.second, l.toList(), (closed || type == FeatureType.AREA) && l.size >= 3, type))
        }
        for (p in points) {
            val pc = CodeParser.parse(p.code)
            val fc = library.find(pc.feature) ?: continue
            if (fc.type == FeatureType.POINT) continue
            val key = fc.code.uppercase() to pc.stringId
            types[key.first] = fc.type
            when (pc.control) {
                LineControl.START -> { finish(key, false); open[key] = mutableListOf(p.name) }
                else -> {
                    open.getOrPut(key) { mutableListOf() }.add(p.name)
                    if (pc.control == LineControl.END) finish(key, false)
                    else if (pc.control == LineControl.CLOSE) finish(key, true)
                }
            }
        }
        for (k in open.keys.toList()) finish(k, false)
        return out
    }
}

/** Feature library as CSV so it can be edited in a spreadsheet: Code,Description,Type,Color,Layer,Attributes. */
object FeatureLibraryCsv {
    private fun splitLine(line: String): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder(); var q = false; var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                q && c == '"' && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                c == '"' -> q = !q
                c == ',' && !q -> { out.add(sb.toString()); sb.clear() }
                else -> sb.append(c)
            }
            i++
        }
        out.add(sb.toString()); return out
    }
    private fun quote(s: String) = if (s.any { it == ',' || it == '"' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

    fun export(lib: FeatureCodeLibrary): String {
        val sb = StringBuilder("Code,Description,Type,Color,Layer,Attributes\n")
        for (c in lib.codes) sb.append(quote(c.code)).append(',').append(quote(c.description)).append(',').append(c.type.name.lowercase()).append(',')
            .append(c.colorHex).append(',').append(quote(c.layer)).append(',').append(quote(AttributeDef.format(c.attributes))).append('\n')
        return sb.toString()
    }

    /** Header optional; columns are matched by name when a header is present, otherwise taken in the order above. */
    fun parse(text: String): Pair<List<FeatureCode>, List<String>> {
        val lines = text.lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() && !it.startsWith("#") }
        if (lines.isEmpty()) return emptyList<FeatureCode>() to listOf("The file is empty")
        val first = splitLine(lines[0]).map { it.trim().lowercase() }
        val hasHeader = "code" in first
        val idx = fun(name: String, fallback: Int) = if (hasHeader) first.indexOf(name) else fallback
        val iCode = idx("code", 0); val iDesc = idx("description", 1); val iType = idx("type", 2); val iColor = idx("color", 3); val iLayer = idx("layer", 4); val iAttr = idx("attributes", 5)
        val codes = ArrayList<FeatureCode>(); val errors = ArrayList<String>()
        lines.drop(if (hasHeader) 1 else 0).forEachIndexed { n, line ->
            val c = splitLine(line)
            fun cell(i: Int) = if (i >= 0) c.getOrNull(i)?.trim() ?: "" else ""
            val code = cell(iCode)
            if (code.isEmpty()) { errors.add("Row ${n + 1}: no code"); return@forEachIndexed }
            val type = when (cell(iType).lowercase()) { "line" -> FeatureType.LINE; "area", "polygon" -> FeatureType.AREA; "", "point" -> FeatureType.POINT
                else -> { errors.add("Row ${n + 1}: unknown type '${cell(iType)}', used point"); FeatureType.POINT } }
            val color = cell(iColor).let { if (Regex("#[0-9A-Fa-f]{6}").matches(it)) it else "#1565C0" }
            codes.add(FeatureCode(code, cell(iDesc), type, color, cell(iLayer), AttributeDef.parse(cell(iAttr))))
        }
        return codes to errors
    }
}

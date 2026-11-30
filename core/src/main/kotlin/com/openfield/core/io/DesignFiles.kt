package com.openfield.core.io

import com.openfield.core.geo.LinearUnit
import com.openfield.core.json.*
import com.openfield.core.survey.Alignment
import com.openfield.core.survey.ArcSegment
import com.openfield.core.survey.LineSegment
import com.openfield.core.survey.Segment
import kotlin.math.*

/** Design data brought in from CAD or LandXML, kept apart from the job's own points. Coordinates are in the job's unit (E, N, Z). */
data class DesignPoint(val name: String, val e: Double, val n: Double, val z: Double = 0.0, val code: String = "")
class DesignPath(val name: String, val alignment: Alignment, val closed: Boolean = false)
class DesignLayer(val name: String, var visible: Boolean = true, val points: MutableList<DesignPoint> = ArrayList(), val paths: MutableList<DesignPath> = ArrayList())
class DesignFile(val name: String, val layers: MutableList<DesignLayer> = ArrayList()) {
    val pointCount get() = layers.sumOf { it.points.size }
    val pathCount get() = layers.sumOf { it.paths.size }
    fun layer(name: String) = layers.firstOrNull { it.name == name } ?: DesignLayer(name).also { layers.add(it) }
}
class DesignImport(val file: DesignFile, val warnings: List<String>)

object DesignFilesJson {
    fun toJson(files: List<DesignFile>): String = Json.stringify(files.map { f ->
        mapOf("name" to f.name, "layers" to f.layers.map { l ->
            mapOf("name" to l.name, "visible" to l.visible,
                "points" to l.points.map { listOf(it.name, it.e, it.n, it.z, it.code) },
                "paths" to l.paths.map { mapOf("name" to it.name, "closed" to it.closed, "alignment" to JobJson.alignmentMap(it.alignment)) })
        })
    })

    fun fromJson(text: String): List<DesignFile> = Json.parse(text).asList().map { fv ->
        val fo = fv.asObj()
        DesignFile(fo["name"].asStr(), fo["layers"].asList().map { lv ->
            val lo = lv.asObj()
            DesignLayer(lo["name"].asStr(), lo["visible"].asBool(true),
                lo["points"].asList().map { pv -> val a = pv.asList(); DesignPoint(a[0].asStr(), a[1].asDouble(), a[2].asDouble(), a[3].asDouble(), a[4].asStr()) }.toMutableList(),
                lo["paths"].asList().map { pv -> val po = pv.asObj(); DesignPath(po["name"].asStr(), JobJson.alignmentFrom(po["alignment"].asObj()), po["closed"].asBool(false)) }.toMutableList())
        }.toMutableList())
    }
}

/** Reads the ENTITIES section of an ASCII DXF: POINT, LINE, LWPOLYLINE and POLYLINE (with bulges as arcs), ARC and CIRCLE. [factor] converts file units to the job unit. */
object DxfReader {
    private class Ent(val type: String, val codes: List<Pair<Int, String>>) {
        fun str(c: Int) = codes.firstOrNull { it.first == c }?.second
        fun num(c: Int) = str(c)?.trim()?.toDoubleOrNull()
        fun layer() = str(8)?.trim()?.ifEmpty { null } ?: "0"
    }

    fun read(text: String, fileName: String, factor: Double = 1.0): DesignImport {
        val lines = text.lines()
        val pairs = ArrayList<Pair<Int, String>>(lines.size / 2)
        var i = 0
        while (i + 1 < lines.size) { val c = lines[i].trim().toIntOrNull(); if (c != null) pairs.add(c to lines[i + 1].trim()); i += 2 }
        // find ENTITIES
        var start = -1
        for (k in 0 until pairs.size - 1) if (pairs[k] == (0 to "SECTION") && pairs[k + 1] == (2 to "ENTITIES")) { start = k + 2; break }
        val ents = ArrayList<Ent>()
        if (start >= 0) {
            var k = start
            while (k < pairs.size) {
                if (pairs[k].first == 0) {
                    if (pairs[k].second == "ENDSEC") break
                    val type = pairs[k].second; val body = ArrayList<Pair<Int, String>>(); k++
                    while (k < pairs.size && pairs[k].first != 0) { body.add(pairs[k]); k++ }
                    ents.add(Ent(type, body))
                } else k++
            }
        }
        val file = DesignFile(fileName); val skipped = LinkedHashMap<String, Int>()
        var counter = 0
        fun path(layer: String, label: String, segs: List<Segment>, closed: Boolean, z: Double?) {
            if (segs.isEmpty()) return
            counter++
            file.layer(layer).paths.add(DesignPath("$layer $label$counter", Alignment("$layer $label$counter", segs, 0.0, z, z), closed))
        }
        fun f(v: Double) = v * factor
        fun bulgeSeg(e1: Double, n1: Double, e2: Double, n2: Double, bulge: Double): Segment {
            if (abs(bulge) < 1e-9) return LineSegment(e1, n1, e2, n2)
            val theta = 4 * atan(abs(bulge)); val chord = hypot(e2 - e1, n2 - n1)
            val radius = chord / (2 * sin(theta / 2))
            return ArcSegment.fromEndpoints(e1, n1, e2, n2, radius, clockwise = bulge < 0, large = theta > PI) ?: LineSegment(e1, n1, e2, n2)
        }
        fun chain(vs: List<Triple<Double, Double, Double>>, closed: Boolean): List<Segment> {
            val out = ArrayList<Segment>(); val n = vs.size
            val last = if (closed) n else n - 1
            for (a in 0 until last) {
                val p = vs[a]; val q = vs[(a + 1) % n]
                if (hypot(q.first - p.first, q.second - p.second) < 1e-12) continue
                out.add(bulgeSeg(p.first, p.second, q.first, q.second, p.third))
            }
            return out
        }
        var idx = 0
        while (idx < ents.size) {
            val en = ents[idx]
            when (en.type) {
                "POINT" -> { val e = en.num(10); val n = en.num(20); if (e != null && n != null) { val l = file.layer(en.layer()); l.points.add(DesignPoint("${l.name}-${l.points.size + 1}", f(e), f(n), f(en.num(30) ?: 0.0))) } }
                "LINE" -> {
                    val a = en.num(10); val b = en.num(20); val c = en.num(11); val d = en.num(21)
                    if (a != null && b != null && c != null && d != null) path(en.layer(), "line ", listOf(LineSegment(f(a), f(b), f(c), f(d))), false, en.num(30)?.let { f(it) })
                }
                "LWPOLYLINE" -> {
                    val vs = ArrayList<DoubleArray>()   // x, y, bulge
                    for ((c, v) in en.codes) when (c) {
                        10 -> vs.add(doubleArrayOf(v.toDoubleOrNull() ?: 0.0, 0.0, 0.0))
                        20 -> vs.lastOrNull()?.let { it[1] = v.toDoubleOrNull() ?: 0.0 }
                        42 -> vs.lastOrNull()?.let { it[2] = v.toDoubleOrNull() ?: 0.0 }
                    }
                    val closed = ((en.num(70) ?: 0.0).toInt() and 1) == 1
                    path(en.layer(), "poly ", chain(vs.map { Triple(f(it[0]), f(it[1]), it[2]) }, closed), closed, en.num(38)?.let { f(it) })
                }
                "POLYLINE" -> {
                    val closed = ((en.num(70) ?: 0.0).toInt() and 1) == 1
                    val vs = ArrayList<Triple<Double, Double, Double>>(); var zSum = 0.0
                    var j = idx + 1
                    while (j < ents.size && ents[j].type == "VERTEX") {
                        val v = ents[j]; val x = v.num(10); val y = v.num(20)
                        if (x != null && y != null && ((v.num(70) ?: 0.0).toInt() and 16) == 0) { vs.add(Triple(f(x), f(y), v.num(42) ?: 0.0)); zSum += f(v.num(30) ?: 0.0) }
                        j++
                    }
                    if (j < ents.size && ents[j].type == "SEQEND") j++
                    path(en.layer(), "poly ", chain(vs, closed), closed, if (vs.isNotEmpty()) zSum / vs.size else null)
                    idx = j - 1
                }
                "ARC" -> {
                    val cx = en.num(10); val cy = en.num(20); val r = en.num(40); val a1 = en.num(50); val a2 = en.num(51)
                    if (cx != null && cy != null && r != null && a1 != null && a2 != null) {
                        var sweep = (a2 - a1) % 360.0; if (sweep <= 0) sweep += 360.0
                        val sx = cx + r * cos(Math.toRadians(a1)); val sy = cy + r * sin(Math.toRadians(a1))
                        path(en.layer(), "arc ", listOf(ArcSegment(f(sx), f(sy), f(cx), f(cy), -Math.toRadians(sweep))), false, en.num(30)?.let { f(it) })   // DXF arcs run anticlockwise
                    }
                }
                "CIRCLE" -> {
                    val cx = en.num(10); val cy = en.num(20); val r = en.num(40)
                    if (cx != null && cy != null && r != null) path(en.layer(), "circle ", listOf(
                        ArcSegment(f(cx + r), f(cy), f(cx), f(cy), -PI), ArcSegment(f(cx - r), f(cy), f(cx), f(cy), -PI)), true, en.num(30)?.let { f(it) })
                }
                "VERTEX", "SEQEND" -> {}
                else -> skipped[en.type] = (skipped[en.type] ?: 0) + 1
            }
            idx++
        }
        val warnings = ArrayList<String>()
        if (start < 0) warnings.add("No ENTITIES section found. Only ASCII DXF is read, not binary DXF.")
        if (skipped.isNotEmpty()) warnings.add("Not read: " + skipped.entries.joinToString(", ") { "${it.value} ${it.key}" })
        return DesignImport(file, warnings)
    }
}

/** Reads CgPoints, Alignments (lines and curves in CoordGeom) and Parcels from LandXML. Units come from the file; spirals are drawn straight and surfaces are not read. */
object LandXmlReader {
    private fun children(n: org.w3c.dom.Node, name: String): List<org.w3c.dom.Element> {
        val out = ArrayList<org.w3c.dom.Element>(); val c = n.childNodes
        for (i in 0 until c.length) { val e = c.item(i); if (e is org.w3c.dom.Element && (e.localName ?: e.nodeName).substringAfter(':') == name) out.add(e) }
        return out
    }
    private fun all(n: org.w3c.dom.Element, name: String): List<org.w3c.dom.Element> {
        val out = ArrayList<org.w3c.dom.Element>(); val l = n.getElementsByTagName("*")
        for (i in 0 until l.length) { val e = l.item(i) as org.w3c.dom.Element; if ((e.localName ?: e.nodeName).substringAfter(':') == name) out.add(e) }
        return out
    }
    private fun nums(e: org.w3c.dom.Element?): List<Double>? = e?.textContent?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toDoubleOrNull() }

    fun read(text: String, fileName: String, jobUnit: LinearUnit): DesignImport {
        val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            try { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (_: Exception) {}
        }
        val doc = dbf.newDocumentBuilder().parse(text.byteInputStream())
        val root = doc.documentElement
        val warnings = ArrayList<String>()
        val unitEl = all(root, "Units").firstOrNull()?.let { u -> children(u, "Metric").firstOrNull() ?: children(u, "Imperial").firstOrNull() }
        val linear = (unitEl?.getAttribute("linearUnit") ?: "meter").lowercase()
        val srcMetres = when (linear) { "meter", "metre" -> 1.0; "ussurveyfoot" -> LinearUnit.US_SURVEY_FOOT.metersPerUnit; "foot", "internationalfoot" -> LinearUnit.INTL_FOOT.metersPerUnit
            else -> { warnings.add("Unknown linear unit '$linear', assumed metres"); 1.0 } }
        val k = srcMetres / jobUnit.metersPerUnit
        val file = DesignFile(fileName)
        for (p in all(root, "CgPoint")) {
            val v = nums(p) ?: continue
            if (v.size < 2) continue
            val layer = file.layer("CgPoints")
            layer.points.add(DesignPoint(p.getAttribute("name").ifEmpty { "P${layer.points.size + 1}" }, v[1] * k, v[0] * k, (v.getOrNull(2) ?: 0.0) * k, p.getAttribute("code")))   // LandXML is N E Z
        }
        fun geom(cg: org.w3c.dom.Element, label: String): List<Segment> {
            val segs = ArrayList<Segment>()
            val c = cg.childNodes
            for (i in 0 until c.length) {
                val el = c.item(i) as? org.w3c.dom.Element ?: continue
                val kind = (el.localName ?: el.nodeName).substringAfter(':')
                val s = nums(children(el, "Start").firstOrNull()); val e = nums(children(el, "End").firstOrNull())
                if (s == null || e == null || s.size < 2 || e.size < 2) continue
                val sE = s[1] * k; val sN = s[0] * k; val eE = e[1] * k; val eN = e[0] * k
                when (kind) {
                    "Line" -> segs.add(LineSegment(sE, sN, eE, eN))
                    "Curve" -> {
                        val cw = el.getAttribute("rot").lowercase() == "cw"
                        val ctr = nums(children(el, "Center").firstOrNull())
                        val arc = if (ctr != null && ctr.size >= 2) {
                            val cE = ctr[1] * k; val cN = ctr[0] * k
                            val a0 = atan2(sE - cE, sN - cN); val a1 = atan2(eE - cE, eN - cN)
                            var sweep = if (cw) (a1 - a0) else (a0 - a1)
                            sweep %= 2 * PI; if (sweep < 0) sweep += 2 * PI
                            ArcSegment(sE, sN, cE, cN, if (cw) sweep else -sweep)
                        } else el.getAttribute("radius").toDoubleOrNull()?.let { ArcSegment.fromEndpoints(sE, sN, eE, eN, it * k, cw) }
                        segs.add(arc ?: LineSegment(sE, sN, eE, eN))
                    }
                    "Spiral" -> { segs.add(LineSegment(sE, sN, eE, eN)); if ("spiral" !in warnings.joinToString()) warnings.add("Spirals in $label are drawn as straight lines") }
                }
            }
            return segs
        }
        for (a in all(root, "Alignment")) {
            val cg = children(a, "CoordGeom").firstOrNull() ?: continue
            val segs = geom(cg, "alignment ${a.getAttribute("name")}")
            if (segs.isEmpty()) continue
            val name = a.getAttribute("name").ifEmpty { "Alignment ${file.pathCount + 1}" }
            val sta = a.getAttribute("staStart").toDoubleOrNull() ?: 0.0
            file.layer("Alignments").paths.add(DesignPath(name, Alignment(name, segs, sta * k)))
        }
        for (p in all(root, "Parcel")) {
            val cg = children(p, "CoordGeom").firstOrNull() ?: continue
            val segs = geom(cg, "parcel ${p.getAttribute("name")}")
            if (segs.isEmpty()) continue
            val name = p.getAttribute("name").ifEmpty { "Parcel ${file.pathCount + 1}" }
            file.layer("Parcels").paths.add(DesignPath(name, Alignment(name, segs), true))
        }
        val surfaces = all(root, "Surface").size
        if (surfaces > 0) warnings.add("$surfaces surface(s) were not read")
        return DesignImport(file, warnings)
    }
}

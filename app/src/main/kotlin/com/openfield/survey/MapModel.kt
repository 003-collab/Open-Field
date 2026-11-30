package com.openfield.survey

/** A line the map draws and the user can pick: a job line, an alignment or a path from a design file. [colorHex] null = the theme accent. */
data class MapPath(val name: String, val points: List<Pair<Double, Double>>, val colorHex: String? = null)

/** A design-file point shown on the map (diamond). */
data class MapMarker(val name: String, val e: Double, val n: Double, val z: Double, val code: String = "")

enum class HitKind { JOB_POINT, DESIGN_POINT, VERTEX, ON_LINE, FREE }
enum class MapAction { STAKE, MEASURE, ADD_POINT }

/** What a tap on the map snapped to. [path] is the line's name for VERTEX and ON_LINE hits. */
data class MapHit(val kind: HitKind, val name: String, val e: Double, val n: Double, val z: Double?, val path: String? = null, val code: String = "")

/** How a map tap snaps: only to points and line vertices, also to the nearest spot on a line, or to wherever you tapped. */
enum class SnapMode(val label: String) { POINTS("Snap to points and line ends"), LINE("Snap to points, ends and lines"), FREE("No snap (tapped location)") }

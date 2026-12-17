package com.ayashii.kuro.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/** Shared SVG paths on a 24 × 24 grid. Parse once, then tint with the local content color. */
internal object KuroIcons {
    private fun icon(name: String, width: Float, data: String) = lazy {
        val ink = SolidColor(Color.Black)
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            addPath(
                pathData = PathParser().parsePathString(data).toNodes(),
                pathFillType = PathFillType.EvenOdd,
                fill = ink.takeIf { width == 0f },
                stroke = ink.takeIf { width > 0f },
                strokeLineWidth = width,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            )
        }.build()
    }

    val Wave by icon("Wave", 3.3f,
        "M3 11v4 M7.5 6v13 M12 3v18 M16.5 7v10 M21 9v4")
    val Home by icon("Home", 1.85f,
        "M3 10Q3 8.5 4.2 7.6L10.2 3Q12 1.6 13.8 3L19.8 7.6Q21 8.5 21 10V18Q21 21 18 21H6Q3 21 3 18Z M9.5 16.5h5")
    val HomeActive by icon("HomeActive", 0f,
        "M2 10Q2 8 3.5 6.9L10 2Q12 0.5 14 2L20.5 6.9Q22 8 22 10V18Q22 22 18 22H6Q2 22 2 18Z M9.5 15.5C8 15.5 8 17.7 9.5 17.7H14.5C16 17.7 16 15.5 14.5 15.5Z")
    val Search by icon("Search", 1.9f,
        "M18 10.5A7.5 7.5 0 1 1 3 10.5A7.5 7.5 0 1 1 18 10.5Z M16.1 16.1L21 21")
    val SearchActive by icon("SearchActive", 2.6f,
        "M18 10.5A7.5 7.5 0 1 1 3 10.5A7.5 7.5 0 1 1 18 10.5Z M16.1 16.1L21 21 M8 10.5Q8 8 10.5 8")
    val Library by icon("Library", 1.85f,
        "M3 4v16 M8 4v16 M12.8 6.2L17.4 4.8 22 19 17.4 20.4Z M15.7 15.5l4.5-1.5")
    val LibraryActive by icon("LibraryActive", 0f,
        "M2 4Q3.5 2 5 4V20Q3.5 22 2 20Z M7 4Q8.5 2 10 4V20Q8.5 22 7 20Z M12 7Q11.5 5.5 13 5L16.7 3.8Q18.2 3.3 18.7 4.8L23 18.1Q23.5 19.6 22 20.1L18.3 21.3Q16.8 21.8 16.3 20.3Z M16.2 14.6L16.7 16.2 20.5 15 20 13.4Z")
    val History by icon("History", 1.85f,
        "M2.6 4.5v5h5 M3.2 9A9 9 0 1 1 4.1 16 M12 7.1V12l3.6 2.3")
    val Play by icon("Play", 0f,
        "M6 4.5C6 2.5 7.8 1.9 9.3 2.9L20.1 10Q22.8 12 20.1 14L9.3 21.1C7.8 22.1 6 21.5 6 19.5Z")
    val Pause by icon("Pause", 0f,
        "M5 5Q5 3 7 3H8Q10 3 10 5V19Q10 21 8 21H7Q5 21 5 19Z M14 5Q14 3 16 3H17Q19 3 19 5V19Q19 21 17 21H16Q14 21 14 19Z")
    val Next by icon("Next", 0f,
        "M3 5Q3 2.4 5.3 3.9L15 10.3Q17.3 12 15 13.7L5.3 20.1Q3 21.6 3 19Z M17.5 5C17.5 2.8 21 2.8 21 5V19C21 21.2 17.5 21.2 17.5 19Z")
    val Devices by icon("Devices", 1.8f,
        "M9 18H5Q2 18 2 15V6Q2 3 5 3H16Q19 3 19 6 M6 21H9 M13 11Q13 9 15 9H20Q22 9 22 11V19Q22 21 20 21H15Q13 21 13 19Z M17 18h1")
    val Heart by icon("Heart", 1.9f,
        "M12 21C10 19.6 2 14.2 2 8.6C2 2.5 9 1.5 12 6C15 1.5 22 2.5 22 8.6C22 14.2 14 19.6 12 21Z")
    val Spark by icon("Spark", 0f,
        "M10 3Q11 3 11.5 6Q12.3 10.6 17 11.6Q20 12.3 17 13.4Q12.3 14.3 11.5 19Q10 24 8.7 19Q7.7 14.2 3 13.4Q0 12.4 3 11.6Q7.7 10.5 8.7 6Q9.1 3 10 3Z M19 1L20.3 4.6 24 6 20.3 7.3 19 11 17.7 7.3 14 6 17.7 4.6Z")
    val Bolt by icon("Bolt", 1.9f,
        "M14 2L4 13H11L10 22L20 10H13Z")
    val Moon by icon("Moon", 1.9f,
        "M10 2.8C5.8 3.7 2.7 7.5 2.7 12C2.7 21.5 15.5 25 20.6 15C13.1 17.1 6.8 10.1 10 2.8Z M17 3v5 M14.5 5.5h5")
    val Focus by icon("Focus", 1.9f,
        "M3 8V5Q3 3 5 3H8 M16 3H19Q21 3 21 5V8 M21 16V19Q21 21 19 21H16 M8 21H5Q3 21 3 19V16 M16 12A4 4 0 1 1 8 12A4 4 0 1 1 16 12Z")
    val Workout by icon("Workout", 2.2f,
        "M2 12h20 M5 7v10 M8 5v14 M16 5v14 M19 7v10")
    val Smile by icon("Smile", 1.9f,
        "M21.5 12A9.5 9.5 0 1 1 2.5 12A9.5 9.5 0 1 1 21.5 12Z M9 9v1 M15 9v1 M8 14Q12 19 16 14")
    val Rain by icon("Rain", 1.9f,
        "M6 15A4.5 4.5 0 0 1 6 6A6 6 0 0 1 17.4 7.5A4 4 0 0 1 18 15 M10 13l-1 4 M15 13l-2 8")
    val More by icon("More", 3.3f,
        "M5 12h0.1 M12 12h0.1 M19 12h0.1")
    val Record by icon("Record", 1.8f,
        "M22 12A10 10 0 1 1 2 12A10 10 0 1 1 22 12Z M15 12A3 3 0 1 1 9 12A3 3 0 1 1 15 12Z M5.8 11Q6.4 6.7 11 5.8 M13 18.2Q17.4 17.4 18.2 13")
    val Chart by icon("Chart", 2.2f,
        "M4 20v-6 M9.3 20V9 M14.7 20V4 M20 20V12")
    val Grid by icon("Grid", 1.8f,
        "M3 3h7v7H3Z M14 14h7v7h-7Z M21 6.5a3.5 3.5 0 1 1-7 0a3.5 3.5 0 1 1 7 0Z M3 14h7v7H3Z")
    val Liked by icon("Liked", 0f,
        "M12 21C10 19.6 2 14.2 2 8.6C2 2.5 9 1.5 12 6C15 1.5 22 2.5 22 8.6C22 14.2 14 19.6 12 21Z")
}

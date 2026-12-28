package com.ayashii.kuro.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

private const val STROKE = 1.9f
private const val STROKE_SELECTED = 2.5f

private fun strokeIcon(
    name: String,
    width: Float = STROKE,
    block: PathBuilder.() -> Unit
): ImageVector = ImageVector.Builder(
    name = name,
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f
).apply {
    path(
        fill = null,
        stroke = SolidColor(Color.Black),
        strokeLineWidth = width,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
        pathFillType = PathFillType.NonZero,
        pathBuilder = block
    )
}.build()

private fun filledIcon(
    name: String,
    evenOdd: Boolean = false,
    block: PathBuilder.() -> Unit
): ImageVector = ImageVector.Builder(
    name = name,
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f
).apply {
    path(
        fill = SolidColor(Color.Black),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = STROKE,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
        pathFillType = if (evenOdd) PathFillType.EvenOdd else PathFillType.NonZero,
        pathBuilder = block
    )
}.build()

private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
    moveTo(cx - r, cy)
    arcTo(r, r, 0f, true, false, cx + r, cy)
    arcTo(r, r, 0f, true, false, cx - r, cy)
    close()
}

private fun PathBuilder.line(x1: Float, y1: Float, x2: Float, y2: Float) {
    moveTo(x1, y1)
    lineTo(x2, y2)
}

private fun PathBuilder.heart() {
    moveTo(12f, 20f)
    curveTo(6f, 16.2f, 3.8f, 13.2f, 3.8f, 9.9f)
    curveTo(3.8f, 7.2f, 5.8f, 5.2f, 8.3f, 5.2f)
    curveTo(9.9f, 5.2f, 11.3f, 6f, 12f, 7.3f)
    curveTo(12.7f, 6f, 14.1f, 5.2f, 15.7f, 5.2f)
    curveTo(18.2f, 5.2f, 20.2f, 7.2f, 20.2f, 9.9f)
    curveTo(20.2f, 13.2f, 18f, 16.2f, 12f, 20f)
    close()
}

object KuroIcons {

    val Home: ImageVector by lazy {
        strokeIcon("KuroHome") {
            moveTo(4f, 11f)
            lineTo(12f, 4f)
            lineTo(20f, 11f)
            moveTo(6.5f, 9.3f)
            lineTo(6.5f, 20f)
            lineTo(17.5f, 20f)
            lineTo(17.5f, 9.3f)
            moveTo(10f, 20f)
            lineTo(10f, 15f)
            curveTo(10f, 13.9f, 10.9f, 13f, 12f, 13f)
            curveTo(13.1f, 13f, 14f, 13.9f, 14f, 15f)
            lineTo(14f, 20f)
        }
    }

    val HomeFilled: ImageVector by lazy {
        filledIcon("KuroHomeFilled", evenOdd = true) {
            moveTo(12f, 3.6f)
            lineTo(20.6f, 11f)
            lineTo(18.2f, 11f)
            lineTo(18.2f, 20f)
            lineTo(5.8f, 20f)
            lineTo(5.8f, 11f)
            lineTo(3.4f, 11f)
            close()
            moveTo(10.1f, 20f)
            lineTo(10.1f, 15.2f)
            curveTo(10.1f, 14.2f, 10.9f, 13.4f, 12f, 13.4f)
            curveTo(13.1f, 13.4f, 13.9f, 14.2f, 13.9f, 15.2f)
            lineTo(13.9f, 20f)
            close()
        }
    }

    val Search: ImageVector by lazy {
        strokeIcon("KuroSearch") {
            circle(11f, 11f, 6.6f)
            line(15.9f, 15.9f, 20.4f, 20.4f)
        }
    }

    val SearchSelected: ImageVector by lazy {
        strokeIcon("KuroSearchSelected", STROKE_SELECTED) {
            circle(11f, 11f, 6.6f)
            line(15.9f, 15.9f, 20.4f, 20.4f)
        }
    }

    val Library: ImageVector by lazy {
        strokeIcon("KuroLibrary") {
            line(4f, 5.5f, 13.5f, 5.5f)
            line(4f, 10f, 13.5f, 10f)
            line(4f, 14.5f, 10f, 14.5f)
            circle(16.2f, 17.6f, 2.9f)
            moveTo(19.1f, 17.6f)
            lineTo(19.1f, 7f)
            curveTo(19.1f, 5.9f, 19.9f, 5.2f, 20.8f, 5f)
        }
    }

    val LibrarySelected: ImageVector by lazy {
        strokeIcon("KuroLibrarySelected", STROKE_SELECTED) {
            line(4f, 5.5f, 13.5f, 5.5f)
            line(4f, 10f, 13.5f, 10f)
            line(4f, 14.5f, 10f, 14.5f)
            circle(16.2f, 17.6f, 2.9f)
            moveTo(19.1f, 17.6f)
            lineTo(19.1f, 7f)
            curveTo(19.1f, 5.9f, 19.9f, 5.2f, 20.8f, 5f)
        }
    }

    val Close: ImageVector by lazy {
        strokeIcon("KuroClose") {
            line(6f, 6f, 18f, 18f)
            line(18f, 6f, 6f, 18f)
        }
    }

    val History: ImageVector by lazy {
        strokeIcon("KuroHistory") {
            moveTo(5.4f, 5.4f)
            lineTo(4.4f, 9f)
            lineTo(8f, 8f)
            moveTo(5.2f, 6.2f)
            arcTo(7.9f, 7.9f, 0f, true, true, 12f, 19.9f)
            arcTo(7.9f, 7.9f, 0f, false, true, 19.9f, 12f)
            arcTo(7.9f, 7.9f, 0f, false, true, 16.8f, 5.6f)
            moveTo(12f, 8.2f)
            lineTo(12f, 12f)
            lineTo(14.8f, 13.8f)
        }
    }

    val ChevronRight: ImageVector by lazy {
        strokeIcon("KuroChevronRight") {
            moveTo(9f, 5f)
            lineTo(16f, 12f)
            lineTo(9f, 19f)
        }
    }

    val ChevronDown: ImageVector by lazy {
        strokeIcon("KuroChevronDown") {
            moveTo(5f, 9f)
            lineTo(12f, 16f)
            lineTo(19f, 9f)
        }
    }

    val ArrowBack: ImageVector by lazy {
        strokeIcon("KuroArrowBack") {
            line(20f, 12f, 5f, 12f)
            moveTo(11f, 6f)
            lineTo(5f, 12f)
            lineTo(11f, 18f)
        }
    }

    val ArrowUpRight: ImageVector by lazy {
        strokeIcon("KuroArrowUpRight") {
            line(7f, 17f, 17f, 7f)
            moveTo(9.5f, 7f)
            lineTo(17f, 7f)
            lineTo(17f, 14.5f)
        }
    }

    val Play: ImageVector by lazy {
        filledIcon("KuroPlay") {
            moveTo(8f, 5.6f)
            lineTo(19f, 12f)
            lineTo(8f, 18.4f)
            close()
        }
    }

    val MoreVert: ImageVector by lazy {
        strokeIcon("KuroMoreVert", 3.1f) {
            line(12f, 5.4f, 12f, 5.6f)
            line(12f, 11.9f, 12f, 12.1f)
            line(12f, 18.4f, 12f, 18.6f)
        }
    }

    val Sparkle: ImageVector by lazy {
        strokeIcon("KuroSparkle") {
            moveTo(12f, 3.5f)
            curveTo(13f, 8f, 16f, 11f, 20.5f, 12f)
            curveTo(16f, 13f, 13f, 16f, 12f, 20.5f)
            curveTo(11f, 16f, 8f, 13f, 3.5f, 12f)
            curveTo(8f, 11f, 11f, 8f, 12f, 3.5f)
            close()
        }
    }

    val TrendingUp: ImageVector by lazy {
        strokeIcon("KuroTrendingUp") {
            moveTo(4f, 17f)
            lineTo(9.5f, 11.5f)
            lineTo(13f, 14.5f)
            lineTo(19.6f, 7.4f)
            moveTo(14.8f, 7f)
            lineTo(20f, 7f)
            lineTo(20f, 12.2f)
        }
    }

    val Mood: ImageVector by lazy {
        strokeIcon("KuroMood", STROKE) {
            circle(12f, 12f, 8.6f)
            moveTo(8.6f, 14.4f)
            curveTo(9.6f, 15.8f, 10.8f, 16.5f, 12f, 16.5f)
            curveTo(13.2f, 16.5f, 14.4f, 15.8f, 15.4f, 14.4f)
            line(9f, 9.6f, 9f, 9.8f)
            line(15f, 9.6f, 15f, 9.8f)
        }
    }

    val Mic: ImageVector by lazy {
        strokeIcon("KuroMic") {
            moveTo(9f, 6.5f)
            curveTo(9f, 4.8f, 10.3f, 3.5f, 12f, 3.5f)
            curveTo(13.7f, 3.5f, 15f, 4.8f, 15f, 6.5f)
            lineTo(15f, 11f)
            curveTo(15f, 12.7f, 13.7f, 14f, 12f, 14f)
            curveTo(10.3f, 14f, 9f, 12.7f, 9f, 11f)
            close()
            moveTo(6f, 11f)
            curveTo(6f, 14.3f, 8.7f, 17f, 12f, 17f)
            curveTo(15.3f, 17f, 18f, 14.3f, 18f, 11f)
            line(12f, 17f, 12f, 20.5f)
            line(8.8f, 20.5f, 15.2f, 20.5f)
        }
    }

    val SearchOff: ImageVector by lazy {
        strokeIcon("KuroSearchOff") {
            circle(10.8f, 10.8f, 6.4f)
            line(15.6f, 15.6f, 20.4f, 20.4f)
            line(8.2f, 8.2f, 13.4f, 13.4f)
        }
    }

    val Shuffle: ImageVector by lazy {
        strokeIcon("KuroShuffle") {
            moveTo(4f, 6f)
            lineTo(7f, 6f)
            curveTo(11f, 6f, 13f, 18f, 17f, 18f)
            lineTo(20f, 18f)
            moveTo(17.2f, 15.2f)
            lineTo(20f, 18f)
            lineTo(17.2f, 20.8f)
            moveTo(4f, 18f)
            lineTo(7f, 18f)
            curveTo(8.7f, 18f, 10f, 16.1f, 11.2f, 13.9f)
            moveTo(13.6f, 9.4f)
            curveTo(14.8f, 7.4f, 15.8f, 6f, 17f, 6f)
            lineTo(20f, 6f)
            moveTo(17.2f, 3.2f)
            lineTo(20f, 6f)
            lineTo(17.2f, 8.8f)
        }
    }

    val Radio: ImageVector by lazy {
        strokeIcon("KuroRadio") {
            circle(12f, 12f, 1.6f)
            moveTo(9.2f, 14.8f)
            arcTo(4f, 4f, 0f, false, true, 9.2f, 9.2f)
            moveTo(14.8f, 9.2f)
            arcTo(4f, 4f, 0f, false, true, 14.8f, 14.8f)
            moveTo(6.6f, 17.4f)
            arcTo(7.6f, 7.6f, 0f, false, true, 6.6f, 6.6f)
            moveTo(17.4f, 6.6f)
            arcTo(7.6f, 7.6f, 0f, false, true, 17.4f, 17.4f)
        }
    }

    val Sync: ImageVector by lazy {
        strokeIcon("KuroSync") {
            moveTo(19.6f, 9.5f)
            arcTo(8f, 8f, 0f, false, true, 12f, 20f)
            arcTo(8f, 8f, 0f, false, true, 5.6f, 16.2f)
            moveTo(4.4f, 14.5f)
            arcTo(8f, 8f, 0f, false, true, 12f, 4f)
            arcTo(8f, 8f, 0f, false, true, 18.4f, 7.8f)
            moveTo(18.6f, 3.6f)
            lineTo(18.6f, 7.8f)
            lineTo(14.4f, 7.8f)
            moveTo(5.4f, 20.4f)
            lineTo(5.4f, 16.2f)
            lineTo(9.6f, 16.2f)
        }
    }

    val GraphicEq: ImageVector by lazy {
        strokeIcon("KuroGraphicEq", 2.2f) {
            line(5f, 10f, 5f, 14f)
            line(9.7f, 6f, 9.7f, 18f)
            line(14.3f, 8.8f, 14.3f, 15.2f)
            line(19f, 11f, 19f, 13f)
        }
    }

    val Favorite: ImageVector by lazy {
        strokeIcon("KuroFavorite") { heart() }
    }

    val FavoriteFilled: ImageVector by lazy {
        filledIcon("KuroFavoriteFilled") { heart() }
    }

    val Bookmark: ImageVector by lazy {
        strokeIcon("KuroBookmark", 1.8f) {
            moveTo(6f, 3.5f)
            curveTo(6f, 2.7f, 6.7f, 2f, 7.5f, 2f)
            lineTo(16.5f, 2f)
            curveTo(17.3f, 2f, 18f, 2.7f, 18f, 3.5f)
            lineTo(18f, 21f)
            curveTo(18f, 21.6f, 17.4f, 22f, 16.9f, 21.6f)
            lineTo(12f, 17.8f)
            lineTo(7.1f, 21.6f)
            curveTo(6.6f, 22f, 6f, 21.6f, 6f, 21f)
            close()
        }
    }

    val Download: ImageVector by lazy {
        strokeIcon("KuroDownload") {
            line(12f, 4f, 12f, 15f)
            moveTo(6.8f, 10.2f)
            lineTo(12f, 15.4f)
            lineTo(17.2f, 10.2f)
            moveTo(4.5f, 16.5f)
            lineTo(4.5f, 19.5f)
            curveTo(4.5f, 20.3f, 5.2f, 21f, 6f, 21f)
            lineTo(18f, 21f)
            curveTo(18.8f, 21f, 19.5f, 20.3f, 19.5f, 19.5f)
            lineTo(19.5f, 16.5f)
        }
    }

    val Add: ImageVector by lazy {
        strokeIcon("KuroAdd") {
            line(12f, 5f, 12f, 19f)
            line(5f, 12f, 19f, 12f)
        }
    }

    val PushPin: ImageVector by lazy {
        strokeIcon("KuroPushPin") {
            line(9f, 4f, 15f, 4f)
            moveTo(10.2f, 4f)
            lineTo(10.2f, 9.5f)
            lineTo(7.5f, 13f)
            lineTo(16.5f, 13f)
            lineTo(13.8f, 9.5f)
            lineTo(13.8f, 4f)
            line(12f, 13f, 12f, 20f)
        }
    }

    val Delete: ImageVector by lazy {
        strokeIcon("KuroDelete") {
            line(5f, 7f, 19f, 7f)
            moveTo(10f, 7f)
            lineTo(10f, 5f)
            curveTo(10f, 4.4f, 10.4f, 4f, 11f, 4f)
            lineTo(13f, 4f)
            curveTo(13.6f, 4f, 14f, 4.4f, 14f, 5f)
            lineTo(14f, 7f)
            moveTo(7f, 7f)
            lineTo(8f, 19.5f)
            curveTo(8.1f, 20.4f, 8.8f, 21f, 9.7f, 21f)
            lineTo(14.3f, 21f)
            curveTo(15.2f, 21f, 15.9f, 20.4f, 16f, 19.5f)
            lineTo(17f, 7f)
            line(10.5f, 11f, 10.7f, 17f)
            line(13.5f, 11f, 13.3f, 17f)
        }
    }

    val Settings: ImageVector by lazy {
        strokeIcon("KuroSettings") {
            circle(12f, 12f, 3.2f)
            line(12f, 3.6f, 12f, 6f)
            line(12f, 18f, 12f, 20.4f)
            line(3.6f, 12f, 6f, 12f)
            line(18f, 12f, 20.4f, 12f)
            line(6.1f, 6.1f, 7.8f, 7.8f)
            line(16.2f, 16.2f, 17.9f, 17.9f)
            line(17.9f, 6.1f, 16.2f, 7.8f)
            line(7.8f, 16.2f, 6.1f, 17.9f)
        }
    }

    val AccountCircle: ImageVector by lazy {
        strokeIcon("KuroAccountCircle") {
            circle(12f, 12f, 8.6f)
            circle(12f, 10f, 3f)
            moveTo(5.9f, 18.9f)
            curveTo(7.1f, 16.4f, 9.3f, 15.2f, 12f, 15.2f)
            curveTo(14.7f, 15.2f, 16.9f, 16.4f, 18.1f, 18.9f)
        }
    }

    val Logout: ImageVector by lazy {
        strokeIcon("KuroLogout") {
            moveTo(15f, 4f)
            lineTo(7f, 4f)
            curveTo(5.9f, 4f, 5f, 4.9f, 5f, 6f)
            lineTo(5f, 18f)
            curveTo(5f, 19.1f, 5.9f, 20f, 7f, 20f)
            lineTo(15f, 20f)
            line(10f, 12f, 20f, 12f)
            moveTo(16.5f, 8.5f)
            lineTo(20f, 12f)
            lineTo(16.5f, 15.5f)
        }
    }

    val BarChart: ImageVector by lazy {
        strokeIcon("KuroBarChart") {
            moveTo(5f, 4f)
            lineTo(5f, 19f)
            curveTo(5f, 19.6f, 5.4f, 20f, 6f, 20f)
            lineTo(20f, 20f)
            line(9.5f, 16f, 9.5f, 11.5f)
            line(13.5f, 16f, 13.5f, 7.5f)
            line(17.5f, 16f, 17.5f, 13.5f)
        }
    }

    val Speaker: ImageVector by lazy {
        strokeIcon("KuroSpeaker") {
            moveTo(4f, 10f)
            lineTo(7.5f, 10f)
            lineTo(12f, 6f)
            lineTo(12f, 18f)
            lineTo(7.5f, 14f)
            lineTo(4f, 14f)
            close()
            moveTo(15.5f, 9.6f)
            arcTo(3.6f, 3.6f, 0f, false, true, 15.5f, 14.4f)
            moveTo(18f, 7.2f)
            arcTo(7f, 7f, 0f, false, true, 18f, 16.8f)
        }
    }

    val Check: ImageVector by lazy {
        strokeIcon("KuroCheck", 2.2f) {
            moveTo(5f, 12.5f)
            lineTo(9.5f, 17f)
            lineTo(19f, 7.5f)
        }
    }

    val FolderOpen: ImageVector by lazy {
        strokeIcon("KuroFolderOpen") {
            moveTo(3.5f, 18.5f)
            lineTo(3.5f, 7f)
            curveTo(3.5f, 6.2f, 4.2f, 5.5f, 5f, 5.5f)
            lineTo(9f, 5.5f)
            lineTo(11f, 8f)
            lineTo(19f, 8f)
            curveTo(19.8f, 8f, 20.5f, 8.7f, 20.5f, 9.5f)
            moveTo(3f, 19f)
            lineTo(5.2f, 11f)
            lineTo(21f, 11f)
            lineTo(18.8f, 19f)
            close()
        }
    }

    val Palette: ImageVector by lazy {
        strokeIcon("KuroPalette") {
            moveTo(12f, 3.6f)
            curveTo(16.9f, 3.6f, 20.4f, 7.1f, 20.4f, 11.6f)
            curveTo(20.4f, 15f, 18.2f, 17f, 15.4f, 17f)
            lineTo(14f, 17f)
            curveTo(12.8f, 17f, 12.2f, 18f, 12.7f, 19.1f)
            curveTo(13.1f, 20.1f, 12.4f, 21f, 11.3f, 21f)
            curveTo(7f, 21f, 3.6f, 17.2f, 3.6f, 12.3f)
            curveTo(3.6f, 7.5f, 7.4f, 3.6f, 12f, 3.6f)
            close()
            line(8f, 10f, 8f, 10.2f)
            line(12f, 7.8f, 12f, 8f)
            line(16f, 10f, 16f, 10.2f)
            line(8.4f, 14.4f, 8.4f, 14.6f)
        }
    }

    val Language: ImageVector by lazy {
        strokeIcon("KuroLanguage") {
            circle(12f, 12f, 8.6f)
            line(3.6f, 12f, 20.4f, 12f)
            moveTo(12f, 3.4f)
            curveTo(9.8f, 6f, 8.8f, 8.9f, 8.8f, 12f)
            curveTo(8.8f, 15.1f, 9.8f, 18f, 12f, 20.6f)
            curveTo(14.2f, 18f, 15.2f, 15.1f, 15.2f, 12f)
            curveTo(15.2f, 8.9f, 14.2f, 6f, 12f, 3.4f)
        }
    }

    val Translate: ImageVector by lazy {
        strokeIcon("KuroTranslate") {
            line(4f, 6f, 13f, 6f)
            moveTo(8.5f, 4f)
            lineTo(8.5f, 6f)
            curveTo(8.5f, 9.8f, 6.2f, 12.8f, 3.8f, 14.4f)
            moveTo(5.8f, 9.2f)
            curveTo(7f, 12f, 9.6f, 14.4f, 12.8f, 15.6f)
            moveTo(13f, 20f)
            lineTo(17f, 11f)
            lineTo(21f, 20f)
            line(14.8f, 16.6f, 19.2f, 16.6f)
        }
    }

    val Info: ImageVector by lazy {
        strokeIcon("KuroInfo") {
            circle(12f, 12f, 8.6f)
            line(12f, 11f, 12f, 16.2f)
            line(12f, 7.7f, 12f, 7.9f)
        }
    }

    val SkipNext: ImageVector by lazy {
        filledIcon("KuroSkipNext") {
            moveTo(6f, 6.2f)
            lineTo(15f, 12f)
            lineTo(6f, 17.8f)
            close()
            moveTo(17.2f, 6f)
            lineTo(17.2f, 18f)
        }
    }

    val PlaylistAdd: ImageVector by lazy {
        strokeIcon("KuroPlaylistAdd") {
            line(4f, 6f, 14f, 6f)
            line(4f, 10.5f, 14f, 10.5f)
            line(4f, 15f, 9.5f, 15f)
            line(16.5f, 14f, 16.5f, 20f)
            line(13.5f, 17f, 19.5f, 17f)
        }
    }

    val Share: ImageVector by lazy {
        strokeIcon("KuroShare") {
            circle(6f, 12f, 2.6f)
            circle(17.5f, 5.5f, 2.6f)
            circle(17.5f, 18.5f, 2.6f)
            line(8.3f, 10.8f, 15.2f, 6.7f)
            line(8.3f, 13.2f, 15.2f, 17.3f)
        }
    }

    val Refresh: ImageVector by lazy {
        strokeIcon("KuroRefresh") {
            moveTo(19.6f, 12f)
            curveTo(19.6f, 16.2f, 16.2f, 19.6f, 12f, 19.6f)
            curveTo(7.8f, 19.6f, 4.4f, 16.2f, 4.4f, 12f)
            curveTo(4.4f, 7.8f, 7.8f, 4.4f, 12f, 4.4f)
            lineTo(16.8f, 4.4f)
            moveTo(14.2f, 1.9f)
            lineTo(17f, 4.4f)
            lineTo(14.2f, 6.9f)
        }
    }

    val QueueMusic: ImageVector by lazy {
        strokeIcon("KuroQueueMusic") {
            line(4f, 6f, 13f, 6f)
            line(4f, 10.5f, 13f, 10.5f)
            line(4f, 15f, 9f, 15f)
            circle(15.8f, 17.8f, 2.8f)
            moveTo(18.6f, 17.8f)
            lineTo(18.6f, 9.5f)
            curveTo(18.6f, 8.4f, 19.4f, 7.7f, 20.3f, 7.5f)
        }
    }

    val ListBulleted: ImageVector by lazy {
        strokeIcon("KuroListBulleted") {
            line(9.5f, 6.5f, 20f, 6.5f)
            line(9.5f, 12f, 20f, 12f)
            line(9.5f, 17.5f, 20f, 17.5f)
            circle(5.2f, 6.5f, 0.7f)
            circle(5.2f, 12f, 0.7f)
            circle(5.2f, 17.5f, 0.7f)
        }
    }

    val Tune: ImageVector by lazy {
        strokeIcon("KuroTune") {
            line(4f, 7f, 20f, 7f)
            line(4f, 12f, 20f, 12f)
            line(4f, 17f, 20f, 17f)
            circle(15.5f, 7f, 2.2f)
            circle(8.5f, 12f, 2.2f)
            circle(13.5f, 17f, 2.2f)
        }
    }

    val Error: ImageVector by lazy {
        strokeIcon("KuroError") {
            circle(12f, 12f, 8.6f)
            line(12f, 7.8f, 12f, 13.4f)
            line(12f, 16.4f, 12f, 16.6f)
        }
    }

    val Bedtime: ImageVector by lazy {
        strokeIcon("KuroBedtime") {
            moveTo(19.5f, 15.5f)
            curveTo(17.8f, 18.3f, 15f, 20f, 11.8f, 20f)
            curveTo(7.4f, 20f, 4f, 16.4f, 4f, 12f)
            curveTo(4f, 8.8f, 5.7f, 6f, 8.5f, 4.3f)
            curveTo(7.6f, 6.2f, 7.2f, 8.2f, 7.6f, 10.2f)
            curveTo(8.3f, 13.9f, 11.2f, 16.4f, 14.9f, 16.6f)
            curveTo(16.6f, 16.7f, 18.2f, 16.3f, 19.5f, 15.5f)
            close()
        }
    }

    val AddCircle: ImageVector by lazy {
        strokeIcon("KuroAddCircle") {
            circle(12f, 12f, 8.6f)
            line(12f, 8.2f, 12f, 15.8f)
            line(8.2f, 12f, 15.8f, 12f)
        }
    }

    val DownloadDone: ImageVector by lazy {
        strokeIcon("KuroDownloadDone") {
            moveTo(8.2f, 10.5f)
            lineTo(11f, 13.3f)
            lineTo(16.2f, 7.6f)
            moveTo(4.5f, 16.5f)
            lineTo(4.5f, 19.5f)
            curveTo(4.5f, 20.3f, 5.2f, 21f, 6f, 21f)
            lineTo(18f, 21f)
            curveTo(18.8f, 21f, 19.5f, 20.3f, 19.5f, 19.5f)
            lineTo(19.5f, 16.5f)
        }
    }

    val DragIndicator: ImageVector by lazy {
        strokeIcon("KuroDragIndicator", 3f) {
            line(9f, 6.4f, 9f, 6.6f)
            line(15f, 6.4f, 15f, 6.6f)
            line(9f, 11.9f, 9f, 12.1f)
            line(15f, 11.9f, 15f, 12.1f)
            line(9f, 17.4f, 9f, 17.6f)
            line(15f, 17.4f, 15f, 17.6f)
        }
    }

    val LibraryAdd: ImageVector by lazy {
        strokeIcon("KuroLibraryAdd") {
            moveTo(5f, 4.5f)
            lineTo(5f, 19.5f)
            moveTo(9.5f, 4.5f)
            lineTo(9.5f, 19.5f)
            moveTo(14f, 5.2f)
            lineTo(17.5f, 18.8f)
            line(15.5f, 14.5f, 15.5f, 20f)
            line(12.8f, 17.2f, 18.2f, 17.2f)
        }
    }

    val Send: ImageVector by lazy {
        strokeIcon("KuroSend") {
            moveTo(20.5f, 3.5f)
            lineTo(10.8f, 13.2f)
            moveTo(20.5f, 3.5f)
            lineTo(14.2f, 20.5f)
            curveTo(14f, 21.1f, 13.2f, 21.2f, 12.8f, 20.7f)
            lineTo(10.8f, 13.2f)
            lineTo(3.3f, 11.2f)
            curveTo(2.8f, 10.8f, 2.9f, 10f, 3.5f, 9.8f)
            close()
        }
    }

    val ThumbUp: ImageVector by lazy {
        strokeIcon("KuroThumbUp") {
            moveTo(3.8f, 10.5f)
            lineTo(7f, 10.5f)
            lineTo(7f, 20f)
            lineTo(3.8f, 20f)
            close()
            moveTo(7f, 20f)
            lineTo(16.8f, 20f)
            curveTo(17.7f, 20f, 18.5f, 19.4f, 18.8f, 18.5f)
            lineTo(20.3f, 11.8f)
            curveTo(20.5f, 10.7f, 19.7f, 9.7f, 18.6f, 9.7f)
            lineTo(12.4f, 9.7f)
            lineTo(13.4f, 5.6f)
            curveTo(13.6f, 4.4f, 12.7f, 3.4f, 11.5f, 3.6f)
            curveTo(10.8f, 3.7f, 10.2f, 4.2f, 9.9f, 4.9f)
            lineTo(7f, 10.5f)
        }
    }

    val ThumbUpFilled: ImageVector by lazy {
        filledIcon("KuroThumbUpFilled") {
            moveTo(3.8f, 10.5f)
            lineTo(7f, 10.5f)
            lineTo(7f, 20f)
            lineTo(3.8f, 20f)
            close()
            moveTo(7f, 20f)
            lineTo(16.8f, 20f)
            curveTo(17.7f, 20f, 18.5f, 19.4f, 18.8f, 18.5f)
            lineTo(20.3f, 11.8f)
            curveTo(20.5f, 10.7f, 19.7f, 9.7f, 18.6f, 9.7f)
            lineTo(12.4f, 9.7f)
            lineTo(13.4f, 5.6f)
            curveTo(13.6f, 4.4f, 12.7f, 3.4f, 11.5f, 3.6f)
            curveTo(10.8f, 3.7f, 10.2f, 4.2f, 9.9f, 4.9f)
            lineTo(7f, 10.5f)
            close()
        }
    }

    val ThumbDown: ImageVector by lazy {
        strokeIcon("KuroThumbDown") {
            moveTo(3.8f, 13.5f)
            lineTo(7f, 13.5f)
            lineTo(7f, 4f)
            lineTo(3.8f, 4f)
            close()
            moveTo(7f, 4f)
            lineTo(16.8f, 4f)
            curveTo(17.7f, 4f, 18.5f, 4.6f, 18.8f, 5.5f)
            lineTo(20.3f, 12.2f)
            curveTo(20.5f, 13.3f, 19.7f, 14.3f, 18.6f, 14.3f)
            lineTo(12.4f, 14.3f)
            lineTo(13.4f, 18.4f)
            curveTo(13.6f, 19.6f, 12.7f, 20.6f, 11.5f, 20.4f)
            curveTo(10.8f, 20.3f, 10.2f, 19.8f, 9.9f, 19.1f)
            lineTo(7f, 13.5f)
        }
    }

    val Lyrics: ImageVector by lazy {
        strokeIcon("KuroLyrics") {
            line(4f, 5.5f, 14.5f, 5.5f)
            line(4f, 10f, 12f, 10f)
            line(4f, 14.5f, 10f, 14.5f)
            circle(15.8f, 17.8f, 2.8f)
            moveTo(18.6f, 17.8f)
            lineTo(18.6f, 8.5f)
            curveTo(18.6f, 7.4f, 19.4f, 6.7f, 20.3f, 6.5f)
        }
    }

    val Headphones: ImageVector by lazy {
        strokeIcon("KuroHeadphones") {
            moveTo(4.8f, 17.5f)
            lineTo(4.8f, 13f)
            curveTo(4.8f, 7.8f, 8f, 4.5f, 12f, 4.5f)
            curveTo(16f, 4.5f, 19.2f, 7.8f, 19.2f, 13f)
            lineTo(19.2f, 17.5f)
            moveTo(6.8f, 13f)
            lineTo(6.8f, 19.5f)
            curveTo(6.8f, 20.3f, 6.1f, 21f, 5.3f, 21f)
            curveTo(4.5f, 21f, 3.8f, 20.3f, 3.8f, 19.5f)
            lineTo(3.8f, 14.5f)
            curveTo(3.8f, 13.7f, 4.5f, 13f, 5.3f, 13f)
            close()
            moveTo(17.2f, 13f)
            lineTo(17.2f, 19.5f)
            curveTo(17.2f, 20.3f, 17.9f, 21f, 18.7f, 21f)
            curveTo(19.5f, 21f, 20.2f, 20.3f, 20.2f, 19.5f)
            lineTo(20.2f, 14.5f)
            curveTo(20.2f, 13.7f, 19.5f, 13f, 18.7f, 13f)
            close()
        }
    }

    val BluetoothAudio: ImageVector by lazy {
        strokeIcon("KuroBluetoothAudio") {
            moveTo(5.5f, 8f)
            lineTo(14.5f, 16f)
            lineTo(10f, 20.2f)
            lineTo(10f, 3.8f)
            lineTo(14.5f, 8f)
            lineTo(5.5f, 16f)
            moveTo(17.2f, 9.4f)
            curveTo(18.6f, 10.9f, 18.6f, 13.1f, 17.2f, 14.6f)
        }
    }

    val ChatBubble: ImageVector by lazy {
        strokeIcon("KuroChatBubble") {
            moveTo(6f, 4.5f)
            lineTo(18f, 4.5f)
            curveTo(19.4f, 4.5f, 20.5f, 5.6f, 20.5f, 7f)
            lineTo(20.5f, 14f)
            curveTo(20.5f, 15.4f, 19.4f, 16.5f, 18f, 16.5f)
            lineTo(10f, 16.5f)
            lineTo(5.5f, 20.5f)
            lineTo(5.5f, 16.5f)
            curveTo(4.1f, 16.5f, 3.5f, 15.4f, 3.5f, 14f)
            lineTo(3.5f, 7f)
            curveTo(3.5f, 5.6f, 4.6f, 4.5f, 6f, 4.5f)
            close()
            line(7.5f, 10.5f, 7.7f, 10.5f)
            line(11.9f, 10.5f, 12.1f, 10.5f)
            line(16.3f, 10.5f, 16.5f, 10.5f)
        }
    }

    val Repeat: ImageVector by lazy {
        strokeIcon("KuroRepeat") {
            moveTo(5f, 10.5f)
            curveTo(5f, 7.5f, 7f, 5.5f, 10f, 5.5f)
            lineTo(17.5f, 5.5f)
            moveTo(15f, 3f)
            lineTo(17.8f, 5.5f)
            lineTo(15f, 8f)
            moveTo(19f, 13.5f)
            curveTo(19f, 16.5f, 17f, 18.5f, 14f, 18.5f)
            lineTo(6.5f, 18.5f)
            moveTo(9f, 16f)
            lineTo(6.2f, 18.5f)
            lineTo(9f, 21f)
        }
    }

    val RepeatOne: ImageVector by lazy {
        strokeIcon("KuroRepeatOne") {
            moveTo(5f, 10.5f)
            curveTo(5f, 7.5f, 7f, 5.5f, 10f, 5.5f)
            lineTo(17.5f, 5.5f)
            moveTo(15f, 3f)
            lineTo(17.8f, 5.5f)
            lineTo(15f, 8f)
            moveTo(19f, 13.5f)
            curveTo(19f, 16.5f, 17f, 18.5f, 14f, 18.5f)
            lineTo(6.5f, 18.5f)
            moveTo(9f, 16f)
            lineTo(6.2f, 18.5f)
            lineTo(9f, 21f)
            moveTo(10.8f, 10.8f)
            lineTo(12.2f, 9.6f)
            lineTo(12.2f, 14.8f)
        }
    }

    val BookmarkFilled: ImageVector by lazy {
        filledIcon("KuroBookmarkFilled") {
            moveTo(6f, 3.5f)
            curveTo(6f, 2.7f, 6.7f, 2f, 7.5f, 2f)
            lineTo(16.5f, 2f)
            curveTo(17.3f, 2f, 18f, 2.7f, 18f, 3.5f)
            lineTo(18f, 21f)
            curveTo(18f, 21.6f, 17.4f, 22f, 16.9f, 21.6f)
            lineTo(12f, 17.8f)
            lineTo(7.1f, 21.6f)
            curveTo(6.6f, 22f, 6f, 21.6f, 6f, 21f)
            close()
        }
    }
}

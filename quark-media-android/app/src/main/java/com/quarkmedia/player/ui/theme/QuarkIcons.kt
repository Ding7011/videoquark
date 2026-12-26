package com.quarkmedia.player.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.unit.dp

/**
 * All 25 vector icons ported 1:1 from quark-media-source/artwork/symbols.mjs
 * on the shared 24x24 viewport with stroke-linecap="round" and stroke-linejoin="round".
 */
object QuarkIcons {
    private val Ink = SolidColor(Color.Black)
    private const val DEFAULT_STROKE = 1.85f

    private fun icon(name: String, build: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = "QuarkIcons.$name",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply(build).build()

    private fun ImageVector.Builder.strokePath(
        d: String,
        strokeWidth: Float = DEFAULT_STROKE,
        filled: Boolean = false
    ) {
        addPath(
            pathData = PathParser().parsePathString(d).toNodes(),
            pathFillType = PathFillType.NonZero,
            fill = if (filled) Ink else null,
            stroke = Ink,
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        )
    }

    private fun ImageVector.Builder.fillOnlyPath(
        d: String,
        fillType: PathFillType = PathFillType.EvenOdd
    ) {
        addPath(
            pathData = PathParser().parsePathString(d).toNodes(),
            pathFillType = fillType,
            fill = Ink,
            stroke = null
        )
    }

    private fun ImageVector.Builder.circle(
        cx: Float,
        cy: Float,
        r: Float,
        strokeWidth: Float = DEFAULT_STROKE
    ) {
        val startX = cx - r
        val diameter = r * 2f
        strokePath(
            d = "M $startX $cy a $r $r 0 1 0 $diameter 0 a $r $r 0 1 0 -$diameter 0",
            strokeWidth = strokeWidth
        )
    }

    private fun ImageVector.Builder.roundedRect(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        r: Float,
        strokeWidth: Float = DEFAULT_STROKE
    ) {
        val right = x + width
        val bottom = y + height
        strokePath(
            d = "M ${x + r} $y H ${right - r} A $r $r 0 0 1 $right ${y + r} " +
                "V ${bottom - r} A $r $r 0 0 1 ${right - r} $bottom " +
                "H ${x + r} A $r $r 0 0 1 $x ${bottom - r} " +
                "V ${y + r} A $r $r 0 0 1 ${x + r} $y Z",
            strokeWidth = strokeWidth
        )
    }

    val Tv: ImageVector by lazy {
        icon("Tv") {
            roundedRect(x = 2.5f, y = 5.5f, width = 19f, height = 14f, r = 4f)
            strokePath("M 8 2 l 4 3.5 L 16 2 M 7 21 h 1 m 8 0 h 1")
            strokePath("m 10 10 l 5 2.5 l -5 2.5 z", filled = true)
        }
    }

    val Movie: ImageVector by lazy {
        icon("Movie") {
            strokePath(
                "M 3 10 h 18 v 8 a 3 3 0 0 1 -3 3 H 6 a 3 3 0 0 1 -3 -3 z " +
                    "m 0 0 L 2 6 a 1.5 1.5 0 0 1 1.2 -1.8 L 19 1.5 a 1.4 1.4 0 0 1 1.6 1.2 " +
                    "l 0.5 3.3 L 3 9.3 M 7 4 l 3.6 3.7 M 13.6 3 l 3.7 3.6"
            )
        }
    }

    val TvFill: ImageVector by lazy {
        icon("TvFill") {
            strokePath("m 8 2 l 4 3.5 L 16 2 M 7 21 h 1 m 8 0 h 1")
            fillOnlyPath(
                "M 6 5 h 12 q 4.5 0 4.5 4.5 v 6 q 0 4.5 -4.5 4.5 H 6 " +
                    "q -4.5 0 -4.5 -4.5 v -6 Q 1.5 5 6 5 m 4 4 v 7 l 6 -3.5 z",
                fillType = PathFillType.EvenOdd
            )
        }
    }

    val MovieFill: ImageVector by lazy {
        icon("MovieFill") {
            fillOnlyPath(
                "M 2 9 h 20 v 8.5 q 0 4.5 -4.5 4.5 h -11 Q 2 22 2 17.5 z " +
                    "m 8 3 v 7 l 6 -3.5 z " +
                    "M 2 8.3 l -0.6 -3 A 2 2 0 0 1 3 3.6 l 3 -0.5 l 3.3 3.8 z " +
                    "m 9.6 -1.8 L 8.3 2.7 l 5.3 -0.9 l 3.3 3.8 z " +
                    "M 19.2 5.2 L 15.9 1.4 L 19 0.9 a 2 2 0 0 1 2.4 1.6 l 0.4 2.2 z",
                fillType = PathFillType.EvenOdd
            )
        }
    }

    val Gear: ImageVector by lazy {
        icon("Gear") {
            group(translationX = 1f, translationY = 0.6f, scaleX = 0.915f, scaleY = 0.915f) {
                strokePath(
                    "M 9.5 4.2 L 10.3 2 h 3.4 l 0.8 2.2 l 2 0.9 l 2.2 -1 l 2.3 2.5 " +
                        "l -1 2.1 l 0.9 2 l 2 0.7 v 3.2 l -2.2 0.8 l -0.8 1.9 l 0.8 2 " +
                        "l -2.3 2.2 l -2.1 -0.9 l -1.9 0.8 l -0.8 2 h -3.4 l -0.8 -2 " +
                        "l -2 -0.9 l -2.1 0.9 l -2.3 -2.3 l 0.9 -2 l -0.8 -1.9 L 1 14.4 " +
                        "v -3.2 l 2.2 -0.8 l 0.9 -2 l -0.9 -2.1 l 2.3 -2.2 l 2.1 1 Z"
                )
            }
            circle(cx = 12f, cy = 12.2f, r = 3.6f)
        }
    }

    val Refresh: ImageVector by lazy {
        icon("Refresh") {
            strokePath("M 20.5 10 A 8.5 8.5 0 1 0 20 16 M 20.5 4 v 6 h -6")
        }
    }

    val Search: ImageVector by lazy {
        icon("Search") {
            circle(cx = 10.5f, cy = 10.5f, r = 7.4f)
            strokePath("m 16 16 l 5 5")
        }
    }

    val Clear: ImageVector by lazy {
        icon("Clear") {
            circle(cx = 12f, cy = 12f, r = 9f)
            strokePath("m 9 9 l 6 6 m 0 -6 l -6 6")
        }
    }

    val Back: ImageVector by lazy {
        icon("Back") {
            strokePath("m 15.5 4 l -8 8 l 8 8", strokeWidth = 2.5f)
        }
    }

    val Arrow: ImageVector by lazy {
        icon("Arrow") {
            strokePath("M 6 18 L 18 6 M 6 6 h 12 v 12")
        }
    }

    val Copy: ImageVector by lazy {
        icon("Copy") {
            roundedRect(x = 8f, y = 8f, width = 13f, height = 13f, r = 3f)
            strokePath("M 4.5 15 A 2.8 2.8 0 0 1 3 12.5 V 6 a 3 3 0 0 1 3 -3 h 6.5 A 2.8 2.8 0 0 1 15 4.5")
        }
    }

    val Shield: ImageVector by lazy {
        icon("Shield") {
            strokePath("M 12 2 L 4 5 v 6 c 0 5 3.4 9 8 11 c 4.6 -2 8 -6 8 -11 V 5 z")
            strokePath("m 8.6 11.8 l 2.2 2.3 l 4.8 -5")
        }
    }

    val Scan: ImageVector by lazy {
        icon("Scan") {
            strokePath(
                "M 3 8 V 5 a 2 2 0 0 1 2 -2 h 3 m 8 0 h 3 a 2 2 0 0 1 2 2 v 3 " +
                    "M 3 16 v 3 a 2 2 0 0 0 2 2 h 3 m 8 0 h 3 a 2 2 0 0 0 2 -2 v -3 M 3 12 h 18"
            )
        }
    }

    val Play: ImageVector by lazy {
        icon("Play") {
            strokePath(
                "M 6 4.8 c 0 -1 1 -1.6 2 -1 l 12 7 a 1.4 1.4 0 0 1 0 2.4 l -12 7 c -1 0.6 -2 0 -2 -1 z",
                filled = true
            )
        }
    }

    val Sound: ImageVector by lazy {
        icon("Sound") {
            strokePath("M 4 10 v 4 m 5 -9 v 14 m 6 -11 v 8 m 5 -6 v 4", strokeWidth = 2.6f)
        }
    }

    val Check: ImageVector by lazy {
        icon("Check") {
            strokePath("m 4 12 l 5.5 5.5 L 20 6.8", strokeWidth = 2.4f)
        }
    }

    val Star: ImageVector by lazy {
        icon("Star") {
            strokePath(
                "m 12 2 l 3 6.6 l 7 0.8 l -5.2 4.9 l 1.5 7.2 l -6.3 -3.7 l -6.3 3.7 l 1.5 -7.2 L 2 9.4 l 7 -0.8 z",
                filled = true
            )
        }
    }

    val Folder: ImageVector by lazy {
        icon("Folder") {
            strokePath(
                "M 2.5 7 V 5.5 a 2 2 0 0 1 2 -2 h 4 L 11.8 7 h 7.7 a 2 2 0 0 1 2 2 " +
                    "v 8.5 a 2.5 2.5 0 0 1 -2.5 2.5 H 5 a 2.5 2.5 0 0 1 -2.5 -2.5 z M 3 10 h 18"
            )
        }
    }

    val User: ImageVector by lazy {
        icon("User") {
            circle(cx = 12f, cy = 8f, r = 4f)
            strokePath("M 4 21 v -1 a 8 6 0 0 1 16 0 v 1")
        }
    }

    val Exit: ImageVector by lazy {
        icon("Exit") {
            strokePath("M 10 3 H 6 a 3 3 0 0 0 -3 3 v 12 a 3 3 0 0 0 3 3 h 4 m 0 -9 h 11 m -5 -5 l 5 5 l -5 5")
        }
    }

    val Down: ImageVector by lazy {
        icon("Down") {
            strokePath("m 5 9 l 7 7 l 7 -7")
        }
    }

    val Error: ImageVector by lazy {
        icon("Error") {
            circle(cx = 12f, cy = 12f, r = 9.6f)
            strokePath("M 12 7 v 6 m 0 3.5 v 0.2")
        }
    }

    val Key: ImageVector by lazy {
        icon("Key") {
            strokePath("M 12 13 a 6 6 0 1 0 -1 -2 l -8 8 v 2 h 4 v -3 h 3 v -3 z")
            circle(cx = 17f, cy = 7f, r = 1f)
        }
    }

    val Next: ImageVector by lazy {
        icon("Next") {
            strokePath("M 19 5 v 14 M 5 5 v 14 l 10 -7 z")
        }
    }

    val Clock: ImageVector by lazy {
        icon("Clock") {
            circle(cx = 12f, cy = 12f, r = 9f)
            strokePath("M 12 6 v 6 l 4 2")
        }
    }

    val Edit: ImageVector by lazy {
        icon("Edit") {
            strokePath("M 16.5 3.5 a 2.1 2.1 0 0 1 3 3 L 8 18 l -4.5 1.5 L 5 15 Z")
            strokePath("M 14.5 5.5 l 4 4")
        }
    }

    val all: Map<String, ImageVector>
        get() = linkedMapOf(
            "tv" to Tv,
            "movie" to Movie,
            "tvFill" to TvFill,
            "movieFill" to MovieFill,
            "gear" to Gear,
            "refresh" to Refresh,
            "search" to Search,
            "clear" to Clear,
            "back" to Back,
            "arrow" to Arrow,
            "copy" to Copy,
            "shield" to Shield,
            "scan" to Scan,
            "play" to Play,
            "sound" to Sound,
            "check" to Check,
            "star" to Star,
            "folder" to Folder,
            "user" to User,
            "exit" to Exit,
            "down" to Down,
            "error" to Error,
            "key" to Key,
            "next" to Next,
            "clock" to Clock,
            "edit" to Edit
        )
}

package moe.reimu.catshare.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Brand-specific look shown like MiShare does: colored badge with the brand wordmark. */
data class BrandVisual(
    val wordmark: String,
    val background: Int,
    val foreground: Int,
)

object BrandVisuals {
    fun forBrand(brand: String?): BrandVisual? = when (brand?.trim()?.lowercase()) {
        "oppo" -> BrandVisual("oppo", 0xFF1D8F4E.toInt(), Color.WHITE)
        "realme" -> BrandVisual("realme", 0xFFFFC915.toInt(), 0xFF111111.toInt())
        "vivo" -> BrandVisual("vivo", 0xFF415FFF.toInt(), Color.WHITE)
        "xiaomi" -> BrandVisual("mi", 0xFFFF6900.toInt(), Color.WHITE)
        "oneplus" -> BrandVisual("1+", 0xFFEB0028.toInt(), Color.WHITE)
        "meizu" -> BrandVisual("MEIZU", 0xFF0091FF.toInt(), Color.WHITE)
        "samsung" -> BrandVisual("SAMSUNG", 0xFF1428A0.toInt(), Color.WHITE)
        "lenovo" -> BrandVisual("Lenovo", 0xFFE2231A.toInt(), Color.WHITE)
        else -> null
    }

    /** Draws a square bitmap badge, used for Android shortcut/hook icons. */
    fun bitmap(brand: String?, sizePx: Int = 192): Bitmap? {
        val visual = forBrand(brand) ?: return null
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = visual.background
        canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f - 2f, p)
        p.color = visual.foreground
        p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        p.textAlign = Paint.Align.CENTER
        p.textSize = when (visual.wordmark.length) {
            1, 2 -> sizePx * 0.42f
            3, 4 -> sizePx * 0.30f
            5, 6 -> sizePx * 0.235f
            else -> sizePx * 0.19f
        }
        val baseline = sizePx / 2f - (p.descent() + p.ascent()) / 2f
        canvas.drawText(visual.wordmark, sizePx / 2f, baseline, p)
        return bmp
    }

    fun icon(brand: String?, sizePx: Int = 192): Icon? {
        val bmp = bitmap(brand, sizePx) ?: return null
        return Icon.createWithBitmap(bmp)
    }

    private fun foregroundCompose(visual: BrandVisual): ComposeColor =
        ComposeColor(visual.foreground)

    private fun backgroundCompose(visual: BrandVisual): ComposeColor =
        ComposeColor(visual.background)

    @Composable
    fun BrandBadge(brand: String?, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
        val visual = forBrand(brand)
        if (visual == null) {
            Box(
                modifier = modifier
                    .size(48.dp)
                    .background(
                        androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer,
                        CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) { content() }
            return
        }
        Box(
            modifier = modifier
                .size(48.dp)
                .background(backgroundCompose(visual), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = visual.wordmark,
                color = foregroundCompose(visual),
                fontWeight = FontWeight.ExtraBold,
                fontSize = when (visual.wordmark.length) {
                    1, 2 -> 15.sp
                    3, 4 -> 11.sp
                    5, 6 -> 8.5.sp
                    else -> 7.sp
                },
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

package com.vdfk.unihook.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.vdfk.unihook.core.HookApp
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

data class InstalledApp(
    val packageName: String,
    val label: String,
    val icon: ImageBitmap,
    val channelLabel: String? = HookApp.channelLabel(packageName),
    val isSystemApp: Boolean = false,
)

data class AppGroup(
    val app: HookApp,
    val title: String,
    val representative: InstalledApp,
    val targets: List<InstalledApp>,
) {
    val isSystemApp: Boolean
        get() = targets.isNotEmpty() && targets.all { it.isSystemApp }
}

class AppCatalog(context: Context) {
    private val appContext = context.applicationContext
    private val iconCache = ConcurrentHashMap<String, ImageBitmap>()

    fun installed(): List<InstalledApp> {
        val pm = appContext.packageManager
        val activeKeys = HashSet<String>()
        return HookApp.supportedPackages.mapNotNull { name ->
            try {
                val info = pm.getApplicationInfo(name, 0)
                val cacheKey = "$name:${info.sourceDir}"
                activeKeys += cacheKey
                val icon = iconCache.getOrPut(cacheKey) {
                    renderAppIcon(info.loadIcon(pm)).asImageBitmap()
                }
                InstalledApp(
                    packageName = name,
                    label = info.loadLabel(pm).toString(),
                    icon = icon,
                    channelLabel = HookApp.channelLabel(name),
                    isSystemApp = isSystemAppFlags(info.flags),
                )
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
        }.also {
            iconCache.keys.retainAll(activeKeys)
        }.let(AppSorter::sortInstalled)
    }

    fun groups(installed: List<InstalledApp>, scope: Set<String>): List<AppGroup> {
        val byPackage = installed.associateBy { it.packageName }
        return HookApp.entries.mapNotNull { app ->
            val scoped = app.scopedPackages(byPackage.keys, scope).mapNotNull(byPackage::get)
            val representative = scoped.firstOrNull() ?: return@mapNotNull null
            val targets = AppSorter.sortInstalled(scoped)
            val title = if (representative.packageName == "com.microsoft.emmx") {
                "Microsoft Edge"
            } else {
                representative.label
            }
            AppGroup(app, title, representative, targets)
        }.let(AppSorter::sortGroups)
    }

    internal companion object {
        private const val ICON_SIZE_PX = 192
        private const val LEGACY_CORNER_RADIUS_RATIO = 0.22f

        fun isSystemAppFlags(flags: Int): Boolean =
            (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0

        fun renderAppIcon(drawable: Drawable, sizePx: Int = ICON_SIZE_PX): Bitmap {
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)

            val intrinsicWidth = drawable.intrinsicWidth
            val intrinsicHeight = drawable.intrinsicHeight
            val (drawWidth, drawHeight) = if (intrinsicWidth > 0 && intrinsicHeight > 0 && intrinsicWidth != intrinsicHeight) {
                val scale = sizePx.toFloat() / maxOf(intrinsicWidth, intrinsicHeight)
                (intrinsicWidth * scale).roundToInt().coerceAtLeast(1) to
                    (intrinsicHeight * scale).roundToInt().coerceAtLeast(1)
            } else {
                sizePx to sizePx
            }
            val left = (sizePx - drawWidth) / 2
            val top = (sizePx - drawHeight) / 2
            val oldBounds = drawable.copyBounds()
            drawable.setBounds(left, top, left + drawWidth, top + drawHeight)
            drawable.draw(canvas)
            drawable.bounds = oldBounds

            val probeInset = (sizePx / 32).coerceAtLeast(1)
            val cornerAlphas = intArrayOf(
                Color.alpha(bitmap.getPixel(probeInset, probeInset)),
                Color.alpha(bitmap.getPixel(sizePx - 1 - probeInset, probeInset)),
                Color.alpha(bitmap.getPixel(probeInset, sizePx - 1 - probeInset)),
                Color.alpha(bitmap.getPixel(sizePx - 1 - probeInset, sizePx - 1 - probeInset)),
            )
            if (!shouldClipOpaqueSquareIcon(cornerAlphas)) {
                return bitmap
            }

            val rounded = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val roundedCanvas = Canvas(rounded)
            val radius = sizePx * LEGACY_CORNER_RADIUS_RATIO
            val clipPath = Path().apply {
                addRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), radius, radius, Path.Direction.CW)
            }
            roundedCanvas.clipPath(clipPath)
            roundedCanvas.drawBitmap(bitmap, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            bitmap.recycle()
            return rounded
        }

        fun shouldClipOpaqueSquareIcon(cornerAlphas: IntArray): Boolean =
            cornerAlphas.isNotEmpty() && cornerAlphas.all { it >= 250 }
    }
}

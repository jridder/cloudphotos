package com.jridder.cloudphotos.ui

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.Flip
import androidx.compose.material.icons.outlined.FilterVintage
import androidx.compose.material.icons.outlined.Rotate90DegreesCw
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.jridder.cloudphotos.Adjustments
import com.jridder.cloudphotos.Asset
import com.jridder.cloudphotos.Edit
import com.jridder.cloudphotos.LOOKS
import com.jridder.cloudphotos.LibraryViewModel
import com.jridder.cloudphotos.Recipe
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Tool { Adjust, Looks, Crop }

private data class Slide(val label: String, val range: ClosedFloatingPointRange<Float>, val get: (Adjustments) -> Float, val set: (Adjustments, Float) -> Adjustments)

private val SLIDERS = listOf(
    Slide("Exposure", -3f..3f, { it.exposure }) { a, v -> a.copy(exposure = v) },
    Slide("Contrast", -1f..1f, { it.contrast }) { a, v -> a.copy(contrast = v) },
    Slide("Highlights", -1f..1f, { it.highlights }) { a, v -> a.copy(highlights = v) },
    Slide("Shadows", -1f..1f, { it.shadows }) { a, v -> a.copy(shadows = v) },
    Slide("Saturation", -1f..1f, { it.saturation }) { a, v -> a.copy(saturation = v) },
    Slide("Vibrance", -1f..1f, { it.vibrance }) { a, v -> a.copy(vibrance = v) },
    Slide("Warmth", -1f..1f, { it.warmth }) { a, v -> a.copy(warmth = v) },
    Slide("Tint", -1f..1f, { it.tint }) { a, v -> a.copy(tint = v) },
    Slide("Sepia", 0f..1f, { it.sepia }) { a, v -> a.copy(sepia = v) },
)

/** Crop shapes: width/height, null = free, -1 = the photo's own. */
private val ASPECTS = listOf("Free" to null, "Original" to -1f, "Square" to 1f, "4:3" to 4f / 3, "3:4" to 3f / 4, "16:9" to 16f / 9)

/**
 * Edits a photo and saves the result to iCloud as a new photo next to
 * the original ("IMG_1234 (Edited).JPG"), as the desktop app does.
 */
@Composable
fun EditorScreen(asset: Asset, model: LibraryViewModel, onClose: () -> Unit) {
    MaterialThemeDark {
        Editor(asset, model, onClose)
    }
}

@Composable
private fun MaterialThemeDark(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF99C1F1)), content = content)
}

@Composable
private fun Editor(asset: Asset, model: LibraryViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var recipe by remember { mutableStateOf(Recipe()) }
    var tool by remember { mutableStateOf(Tool.Adjust) }
    var aspect by remember { mutableStateOf<Float?>(null) }
    var saving by remember { mutableStateOf(false) }
    var base by remember { mutableStateOf<Bitmap?>(null) }
    var shown by remember { mutableStateOf<Bitmap?>(null) }
    var looks by remember { mutableStateOf<List<Bitmap>>(emptyList()) }

    BackHandler(enabled = !saving, onBack = onClose)

    // Edit on Apple's preview JPEG (fast); the original is used when saving.
    LaunchedEffect(asset.id) {
        val file = model.media.file(asset, "preview") ?: return@LaunchedEffect
        base = withContext(Dispatchers.IO) { Edit.decode(file, longEdge = 1280) }
    }
    // Small previews of each look.
    LaunchedEffect(base, recipe.quarterTurns, recipe.flipHorizontal) {
        val b = base ?: return@LaunchedEffect
        val small = withContext(Dispatchers.Default) {
            val oriented = Edit.orient(b, recipe.copy(crop = RectF(0f, 0f, 1f, 1f)))
            val scale = 160f / max(oriented.width, oriented.height)
            Bitmap.createScaledBitmap(oriented, (oriented.width * scale).toInt().coerceAtLeast(1), (oriented.height * scale).toInt().coerceAtLeast(1), true)
        }
        looks = LOOKS.map { (_, adjust) -> Edit.render(small, Recipe(color = adjust)) }
    }
    // The preview: the whole (uncropped) photo while cropping.
    LaunchedEffect(base, recipe, tool) {
        val b = base ?: return@LaunchedEffect
        delay(16)
        val r = if (tool == Tool.Crop) recipe.copy(crop = RectF(0f, 0f, 1f, 1f)) else recipe
        shown = Edit.render(b, r)
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onClose, enabled = !saving) { Text("Cancel") }
            Text("Edit", Modifier.weight(1f), color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
            Button(
                onClick = {
                    saving = true
                    scope.launch {
                        val original = model.originalForEditing(asset)
                        val ok = if (original == null) false else try {
                            val stem = asset.filename.substringBeforeLast('.').ifEmpty { "Photo" }
                            val out = File(File(context.cacheDir, "edit").apply { deleteRecursively() }, "$stem (Edited).JPG")
                            val full = Edit.saveJpeg(original, recipe, out, fallback = model.media.file(asset, "preview"))
                            if (!full) model.message("This phone can't read the original, so the copy is from iCloud's large preview.")
                            model.saveEdit(out).also { out.delete() }
                        } catch (e: Throwable) {
                            model.message("Couldn't save the edit: ${e.message}")
                            false
                        }
                        saving = false
                        if (ok) onClose()
                    }
                },
                enabled = !saving && !recipe.isIdentity && base != null,
            ) { Text("Save Copy") }
        }

        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
            val image = shown
            if (image == null) {
                CircularProgressIndicator()
            } else {
                Image(image.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                if (tool == Tool.Crop) {
                    CropOverlay(
                        imageWidth = image.width,
                        imageHeight = image.height,
                        crop = recipe.crop,
                        aspect = aspect?.let { if (it < 0) image.width.toFloat() / image.height else it },
                        onCrop = { recipe = recipe.copy(crop = it) },
                    )
                }
            }
            if (saving) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Text("Saving a copy to iCloud…", color = Color.White, modifier = Modifier.padding(top = 12.dp))
                    }
                }
            }
        }

        Box(Modifier.fillMaxWidth().height(250.dp)) {
            when (tool) {
                Tool.Adjust -> LazyColumn(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp)) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Light & Color", color = Color.White, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            TextButton(onClick = { recipe = recipe.copy(color = Adjustments()) }, enabled = !recipe.color.isIdentity) { Text("Reset") }
                        }
                    }
                    items(SLIDERS) { slide ->
                        val value = slide.get(recipe.color)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(slide.label, color = Color.White, modifier = Modifier.width(92.dp), style = MaterialTheme.typography.bodyMedium)
                            Slider(
                                value = value,
                                onValueChange = { recipe = recipe.copy(color = slide.set(recipe.color, it)) },
                                valueRange = slide.range,
                                // Zero is in the middle: no fill from the left end.
                                colors = SliderDefaults.colors(
                                    activeTrackColor = Color.White.copy(alpha = 0.3f),
                                    inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                                ),
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "%+d".format((value / slide.range.endInclusive * 100).toInt()).replace("+0", "0"),
                                color = Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.width(44.dp),
                                textAlign = TextAlign.End,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
                Tool.Looks -> LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(LOOKS) { index, (name, adjust) ->
                        val selected = recipe.color == adjust
                        Column(
                            Modifier.width(84.dp).clickable { recipe = recipe.copy(color = adjust) },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(
                                Modifier
                                    .size(84.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(if (selected) 3.dp else 0.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp))
                                    .background(Color.DarkGray),
                            ) {
                                looks.getOrNull(index)?.let {
                                    Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                }
                            }
                            Text(name, color = Color.White, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp), maxLines = 1)
                        }
                    }
                }
                Tool.Crop -> Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { recipe = recipe.rotated() }) {
                            Icon(Icons.Outlined.Rotate90DegreesCw, contentDescription = "Rotate", tint = Color.White)
                        }
                        IconButton(onClick = { recipe = recipe.flipped() }) {
                            Icon(Icons.Outlined.Flip, contentDescription = "Flip", tint = Color.White)
                        }
                        Box(Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                recipe = recipe.copy(quarterTurns = 0, flipHorizontal = false, crop = RectF(0f, 0f, 1f, 1f))
                                aspect = null
                            },
                            enabled = recipe.quarterTurns != 0 || recipe.flipHorizontal || !recipe.cropIsFull,
                        ) { Text("Reset") }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(ASPECTS) { (name, ratio) ->
                            FilterChip(
                                selected = aspect == ratio,
                                onClick = {
                                    aspect = ratio
                                    val img = shown
                                    if (ratio != null && img != null) {
                                        val r = if (ratio < 0) img.width.toFloat() / img.height else ratio
                                        recipe = recipe.copy(crop = largest(r, img.width, img.height))
                                    }
                                },
                                label = { Text(name) },
                            )
                        }
                    }
                }
            }
        }

        NavigationBar(containerColor = Color.Black, modifier = Modifier.navigationBarsPadding()) {
            for ((t, icon, label) in listOf(
                Triple(Tool.Adjust, Icons.Outlined.Tune, "Adjust"),
                Triple(Tool.Looks, Icons.Outlined.FilterVintage, "Looks"),
                Triple(Tool.Crop, Icons.Outlined.Crop, "Crop"),
            )) {
                NavigationBarItem(
                    selected = tool == t,
                    onClick = { tool = t },
                    icon = { Icon(icon, contentDescription = null) },
                    label = { Text(label) },
                    enabled = !saving,
                )
            }
        }
    }
}

/** The largest centered crop of [ratio] (width/height) in a w×h image, as fractions. */
private fun largest(ratio: Float, w: Int, h: Int): RectF {
    val imageRatio = w.toFloat() / h
    return if (ratio > imageRatio) {
        val fh = imageRatio / ratio
        RectF(0f, (1 - fh) / 2, 1f, (1 + fh) / 2)
    } else {
        val fw = ratio / imageRatio
        RectF((1 - fw) / 2, 0f, (1 + fw) / 2, 1f)
    }
}

/**
 * The crop frame over the (fitted) image: drag a corner to resize, inside
 * to move. [aspect] (width/height) keeps its shape.
 */
@Composable
private fun CropOverlay(imageWidth: Int, imageHeight: Int, crop: RectF, aspect: Float?, onCrop: (RectF) -> Unit) {
    val handle = with(LocalDensity.current) { 28.dp.toPx() }
    val current by rememberUpdatedState(crop)
    val ratio by rememberUpdatedState(aspect)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val boxW = constraints.maxWidth.toFloat()
        val boxH = constraints.maxHeight.toFloat()
        val scale = min(boxW / imageWidth, boxH / imageHeight)
        val dispW = imageWidth * scale
        val dispH = imageHeight * scale
        val left = (boxW - dispW) / 2
        val top = (boxH - dispH) / 2

        androidx.compose.foundation.Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(imageWidth, imageHeight, boxW, boxH) {
                    // 0..3 = corners (tl, tr, br, bl), 4 = move.
                    var grab = -1
                    detectDragGestures(
                        onDragStart = { p ->
                            val c = current
                            val corners = listOf(
                                Offset(left + c.left * dispW, top + c.top * dispH),
                                Offset(left + c.right * dispW, top + c.top * dispH),
                                Offset(left + c.right * dispW, top + c.bottom * dispH),
                                Offset(left + c.left * dispW, top + c.bottom * dispH),
                            )
                            grab = corners.indexOfFirst { (it - p).getDistance() < handle * 1.5f }
                            if (grab < 0) {
                                val x = (p.x - left) / dispW
                                val y = (p.y - top) / dispH
                                grab = if (x in c.left..c.right && y in c.top..c.bottom) 4 else -1
                            }
                        },
                        onDrag = { change, drag ->
                            if (grab < 0) return@detectDragGestures
                            change.consume()
                            val dx = drag.x / dispW
                            val dy = drag.y / dispH
                            onCrop(dragged(current, grab, dx, dy, ratio?.let { it * imageHeight / imageWidth }))
                        },
                    )
                },
        ) {
            val l = left + crop.left * dispW
            val t = top + crop.top * dispH
            val r = left + crop.right * dispW
            val b = top + crop.bottom * dispH
            val dim = Color.Black.copy(alpha = 0.55f)
            drawRect(dim, Offset(left, top), androidx.compose.ui.geometry.Size(dispW, t - top))
            drawRect(dim, Offset(left, b), androidx.compose.ui.geometry.Size(dispW, top + dispH - b))
            drawRect(dim, Offset(left, t), androidx.compose.ui.geometry.Size(l - left, b - t))
            drawRect(dim, Offset(r, t), androidx.compose.ui.geometry.Size(left + dispW - r, b - t))
            drawRect(Color.White, Offset(l, t), androidx.compose.ui.geometry.Size(r - l, b - t), style = Stroke(2f))
            // Thirds.
            for (i in 1..2) {
                val x = l + (r - l) * i / 3
                val y = t + (b - t) * i / 3
                drawLine(Color.White.copy(alpha = 0.4f), Offset(x, t), Offset(x, b), 1f)
                drawLine(Color.White.copy(alpha = 0.4f), Offset(l, y), Offset(r, y), 1f)
            }
            val len = handle * 0.8f
            for ((cx, cy, sx, sy) in listOf(
                listOf(l, t, 1f, 1f), listOf(r, t, -1f, 1f), listOf(r, b, -1f, -1f), listOf(l, b, 1f, -1f),
            )) {
                drawLine(Color.White, Offset(cx, cy), Offset(cx + sx * len, cy), 6f)
                drawLine(Color.White, Offset(cx, cy), Offset(cx, cy + sy * len), 6f)
            }
        }
    }
}

/**
 * [crop] after dragging corner [grab] (or moving, 4) by [dx], [dy]
 * (fractions); [shape] is the locked width/height in fractions, if any.
 */
private fun dragged(crop: RectF, grab: Int, dx: Float, dy: Float, shape: Float?): RectF {
    val minSize = 0.05f
    if (grab == 4) {
        val w = crop.width()
        val h = crop.height()
        val x = (crop.left + dx).coerceIn(0f, 1 - w)
        val y = (crop.top + dy).coerceIn(0f, 1 - h)
        return RectF(x, y, x + w, y + h)
    }
    var l = crop.left
    var t = crop.top
    var r = crop.right
    var b = crop.bottom
    when (grab) {
        0 -> { l += dx; t += dy }
        1 -> { r += dx; t += dy }
        2 -> { r += dx; b += dy }
        3 -> { l += dx; b += dy }
    }
    l = l.coerceIn(0f, crop.right - minSize)
    r = r.coerceIn(crop.left + minSize, 1f)
    t = t.coerceIn(0f, crop.bottom - minSize)
    b = b.coerceIn(crop.top + minSize, 1f)
    if (shape != null) {
        // Follow the bigger move, keep the shape, stay inside the photo.
        var w = r - l
        var h = b - t
        if (abs(dx) >= abs(dy)) h = w / shape else w = h * shape
        val maxW = if (grab == 0 || grab == 3) crop.right else 1 - crop.left
        val maxH = if (grab == 0 || grab == 1) crop.bottom else 1 - crop.top
        if (w > maxW) { w = maxW; h = w / shape }
        if (h > maxH) { h = maxH; w = h * shape }
        when (grab) {
            0 -> { l = crop.right - w; t = crop.bottom - h; r = crop.right; b = crop.bottom }
            1 -> { r = crop.left + w; t = crop.bottom - h; l = crop.left; b = crop.bottom }
            2 -> { r = crop.left + w; b = crop.top + h; l = crop.left; t = crop.top }
            3 -> { l = crop.right - w; b = crop.top + h; r = crop.right; t = crop.top }
        }
    }
    return RectF(l, t, r, b)
}

package me.rerere.rikkahub.ui.pages.chat

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.navigation3.runtime.NavKey
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.rikkahub.utils.getActivity
import me.rerere.ui.components.BitmapComposer
import me.rerere.ui.toast.rememberToasterState
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.ceil
import kotlin.math.max

/**
 * 手机阅读版导出：输出宽固定 1080px，按手机屏宽重排，长内容按页切成多张图，不截断。
 *
 * 原版导出（540dp 宽、单张图、到上限就截）保持原样，这里只是导出面板里多出来的一个可选项。
 * 版面和张数的取舍：页高封顶 13000px，太高会在相册/分享里卡顿并占大量内存；1 万字左右的
 * 番外大约落成 2-3 张。
 */
internal const val MOBILE_EXPORT_WIDTH_PX = 1080

/** 单页最高像素。1 万字正文约 3 张图，再调高会更省张数但内存吃得更多 */
internal const val MOBILE_EXPORT_MAX_PAGE_HEIGHT_PX = 13000

private const val MOBILE_EXPORT_MIN_PAGE_WIDTH_DP = 340
private const val MOBILE_EXPORT_MAX_PAGE_WIDTH_DP = 440
private const val MOBILE_EXPORT_BODY_SP = 14f
private const val MOBILE_EXPORT_LINE_HEIGHT_FACTOR = 1.42f
private const val MOBILE_EXPORT_PAGE_PADDING_DP = 12f
private const val MOBILE_EXPORT_BUBBLE_PADDING_DP = 8f
private const val MOBILE_EXPORT_PART_GAP_DP = 6f
private const val MOBILE_EXPORT_GROUP_GAP_DP = 10f
private const val MOBILE_EXPORT_MODEL_HEADER_DP = 24f
private const val MOBILE_EXPORT_IMAGE_HEIGHT_DP = 220f
private const val MOBILE_EXPORT_PAGE_CHROME_DP = 56f

/** 估算偏保守一点：宁可每页少装些，也不能让实际渲染高过预算被截 */
private const val MOBILE_EXPORT_ESTIMATE_SAFETY = 1.06f

/** 估算余量：页预算按封顶的 92% 用，避免估算偏差导致实际超高 */
private const val MOBILE_EXPORT_PAGE_SAFETY = 0.92f

/**
 * 超长消息拆片时，每片最多占页预算的多少比例。
 * 接近整页才拆，这样每一片单独占一页就接近满页，张数最少；拆得太碎会让每页装不满反而多出图
 */
private const val MOBILE_EXPORT_BLOCK_RATIO = 0.95f

/** 一条导出前脱敏规则：把原文里的 [from] 换成 [to]（默认占位符如 {{char}} / {{user}}） */
data class ExportRedactionRule(
    val from: String = "",
    val to: String = "",
)

/**
 * 按规则做一次性整词替换：所有规则一起匹配（长的优先），替换出来的占位符不会再被别的规则二次替换。
 * 原文留空或原文与替换值相同的条目直接忽略。
 */
internal fun applyExportRedactions(text: String, rules: List<ExportRedactionRule>): String {
    if (text.isEmpty()) return text
    val usable = rules
        .filter { it.from.isNotBlank() && it.from != it.to }
        .distinctBy { it.from }
        .sortedByDescending { it.from.length }
    if (usable.isEmpty()) return text
    val mapping = usable.associate { it.from to it.to }
    val pattern = usable.joinToString("|") { Regex.escape(it.from) }
    return Regex(pattern).replace(text) { match -> mapping[match.value] ?: match.value }
}

/** 一条消息的导出副本：只改正文和思考里的文字，不动原消息、模型信息和其他内容 */
internal fun redactExportMessage(message: UIMessage, rules: List<ExportRedactionRule>): UIMessage {
    if (rules.none { it.from.isNotBlank() }) return message
    val parts = message.parts.map { part ->
        when (part) {
            is UIMessagePart.Text -> part.copy(text = applyExportRedactions(part.text, rules))
            is UIMessagePart.Reasoning -> part.copy(reasoning = applyExportRedactions(part.reasoning, rules))
            else -> part
        }
    }
    return message.copy(parts = parts)
}

data class ExportModelLabel(
    val icon: String,
    val text: String,
)

/** 模型名 + 供应商名拼成一行标签；两边都没有返回 null */
internal fun modelLabelText(modelName: String?, providerName: String?): String? {
    val name = modelName?.trim()?.takeIf { it.isNotEmpty() }
    val provider = providerName?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        provider != null && name != null -> "$provider · $name"
        name != null -> name
        provider != null -> provider
        else -> null
    }
}

/** 这条消息该在导出图里显示成什么模型标签；非助手消息不显示 */
internal fun exportModelLabel(message: UIMessage, settings: Settings): ExportModelLabel? {
    if (message.role != MessageRole.ASSISTANT) return null
    val model = message.modelId?.let { settings.findModelById(it) } ?: message.snapshotModel()
    val providerName = model?.findProvider(settings.providers, checkOverwrite = false)?.name
    val modelName = model?.displayName?.takeIf { it.isNotBlank() }
        ?: model?.modelId?.takeIf { it.isNotBlank() }
    val text = modelLabelText(modelName, providerName) ?: "AI"
    val icon = modelName ?: model?.modelId ?: "AI"
    return ExportModelLabel(icon = icon, text = text)
}

/** 估算一段文本在给定字号/宽度下折行后的高度（像素） */
internal fun estimateMobileTextHeightPx(
    text: String,
    fontPx: Float,
    lineHeightPx: Float,
    contentWidthPx: Float,
): Float {
    if (text.isBlank() || contentWidthPx <= 0f) return 0f
    var lines = 0f
    for (raw in text.split('\n')) {
        val line = raw.trimEnd()
        if (line.isEmpty()) {
            lines += 0.55f
            continue
        }
        var units = 0f
        for (ch in line) {
            // 汉字/全角按一个字宽，英文数字按窄一些算
            units += if (ch.code >= 0x2E80) 1.0f else 0.56f
        }
        lines += max(1f, ceil(units * fontPx / contentWidthPx))
    }
    return lines * lineHeightPx * MOBILE_EXPORT_ESTIMATE_SAFETY
}

private data class MobileExportLayout(
    val density: Float,
    val fontPx: Float,
    val lineHeightPx: Float,
    val contentWidthPx: Float,
)

private fun mobileExportLayout(pageWidthDp: Int): MobileExportLayout {
    val density = MOBILE_EXPORT_WIDTH_PX / pageWidthDp.toFloat()
    val fontPx = MOBILE_EXPORT_BODY_SP * density
    val contentWidthPx = MOBILE_EXPORT_WIDTH_PX -
        (MOBILE_EXPORT_PAGE_PADDING_DP + MOBILE_EXPORT_BUBBLE_PADDING_DP) * 2f * density
    return MobileExportLayout(
        density = density,
        fontPx = fontPx,
        lineHeightPx = fontPx * MOBILE_EXPORT_LINE_HEIGHT_FACTOR,
        contentWidthPx = contentWidthPx,
    )
}

internal data class MobileExportBlock(
    val message: UIMessage,
    val parts: List<UIMessagePart>,
    val estimatedHeightPx: Int,
)

internal data class MobileExportPageGroup(
    val message: UIMessage,
    val parts: List<UIMessagePart>,
)

private fun visibleExportParts(message: UIMessage, options: ExportOptions): List<UIMessagePart> =
    message.parts.filter { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Image -> part.url.isNotBlank()
            // 推理：开关打开时保留（展开显示正文，否则显示一行折叠标记）
            is UIMessagePart.Reasoning -> options.includeReasoning && part.reasoning.isNotBlank()
            else -> false
        }
    }

private fun estimateMobilePartPx(
    part: UIMessagePart,
    layout: MobileExportLayout,
    expandReasoning: Boolean,
): Float = when (part) {
    is UIMessagePart.Text -> estimateMobileTextHeightPx(
        text = part.text,
        fontPx = layout.fontPx,
        lineHeightPx = layout.lineHeightPx,
        contentWidthPx = layout.contentWidthPx,
    )

    is UIMessagePart.Reasoning -> if (expandReasoning) {
        estimateMobileTextHeightPx(
            text = part.reasoning,
            fontPx = layout.fontPx,
            lineHeightPx = layout.lineHeightPx,
            contentWidthPx = layout.contentWidthPx,
        )
    } else {
        layout.fontPx * 1.7f
    }

    is UIMessagePart.Image -> MOBILE_EXPORT_IMAGE_HEIGHT_DP * layout.density
    else -> 0f
}

/** 一条消息（或一条切片）在页面里估计占的高度，含模型标题与气泡留白 */
private fun estimateMobileBlockPx(
    message: UIMessage,
    parts: List<UIMessagePart>,
    layout: MobileExportLayout,
    expandReasoning: Boolean,
): Int {
    var height = 2f * MOBILE_EXPORT_BUBBLE_PADDING_DP * layout.density
    if (message.role == MessageRole.ASSISTANT) {
        height += MOBILE_EXPORT_MODEL_HEADER_DP * layout.density
    }
    parts.forEachIndexed { index, part ->
        height += estimateMobilePartPx(part, layout, expandReasoning)
        if (index > 0) height += MOBILE_EXPORT_PART_GAP_DP * layout.density
    }
    height += MOBILE_EXPORT_GROUP_GAP_DP * layout.density
    return ceil(height).toInt()
}

/** 按句子标点切，标点跟着前一句走，保证不丢字 */
private fun sentenceChunks(text: String): List<String> {
    val out = mutableListOf<String>()
    val buffer = StringBuilder()
    for (ch in text) {
        buffer.append(ch)
        if (ch in "。！？!?…\n") {
            out += buffer.toString()
            buffer.clear()
        }
    }
    if (buffer.isNotEmpty()) out += buffer.toString()
    return out
}

/** 没有标点可切时按字符二分，找不超过上限的最长前缀 */
private fun hardSplitText(
    text: String,
    maxHeightPx: Float,
    measure: (String) -> Float,
): List<String> {
    val out = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        if (measure(text.substring(start)) <= maxHeightPx) {
            out += text.substring(start)
            break
        }
        var low = start + 1
        var high = text.length
        var best = start + 1
        while (low <= high) {
            val mid = (low + high) / 2
            if (measure(text.substring(start, mid)) <= maxHeightPx) {
                best = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        out += text.substring(start, best)
        start = best
    }
    return out
}

/**
 * 把一段超长文本切成不超过 [maxHeightPx] 的几段：先按空行分段，太长的段落按句子切，
 * 句子还超长再按字符切。段间原有的空行在跨片边界上会被换页替代。
 */
internal fun splitTextToExportChunks(
    text: String,
    maxHeightPx: Float,
    measure: (String) -> Float,
): List<String> {
    if (text.isEmpty()) return emptyList()
    if (measure(text) <= maxHeightPx) return listOf(text)
    val out = mutableListOf<String>()
    val buffer = StringBuilder()

    fun flush() {
        if (buffer.isNotEmpty()) {
            out += buffer.toString()
            buffer.clear()
        }
    }

    fun append(chunk: String, separator: String) {
        if (buffer.isEmpty()) {
            buffer.append(chunk)
            return
        }
        val candidate = buffer.toString() + separator + chunk
        if (measure(candidate) <= maxHeightPx) {
            buffer.append(separator).append(chunk)
        } else {
            flush()
            buffer.append(chunk)
        }
    }

    for (paragraph in text.split("\n\n")) {
        if (paragraph.isEmpty()) continue
        if (measure(paragraph) <= maxHeightPx) {
            append(paragraph, "\n\n")
            continue
        }
        flush()
        for (sentence in sentenceChunks(paragraph)) {
            if (sentence.isEmpty()) continue
            if (measure(sentence) <= maxHeightPx) {
                append(sentence, "")
            } else {
                flush()
                out += hardSplitText(sentence, maxHeightPx, measure)
            }
        }
    }
    flush()
    return out
}

private fun buildMobileExportBlocks(
    messages: List<UIMessage>,
    options: ExportOptions,
    layout: MobileExportLayout,
    maxBlockPx: Int,
): List<MobileExportBlock> {
    val blocks = mutableListOf<MobileExportBlock>()
    messages.forEach { message ->
        val parts = visibleExportParts(message, options)
        if (parts.isEmpty()) return@forEach
        val whole = estimateMobileBlockPx(message, parts, layout, options.expandReasoning)
        if (whole <= maxBlockPx) {
            blocks += MobileExportBlock(message, parts, whole)
            return@forEach
        }
        // 整条太长：按 part 拆，文本再按段拆，保证单片放得进页里
        parts.forEach { part ->
            val pieces: List<UIMessagePart> = when {
                part is UIMessagePart.Text -> splitTextToExportChunks(
                    text = part.text,
                    maxHeightPx = maxBlockPx.toFloat(),
                ) { chunk ->
                    estimateMobileBlockPx(
                        message,
                        listOf(UIMessagePart.Text(chunk)),
                        layout,
                        options.expandReasoning,
                    ).toFloat()
                }.map { UIMessagePart.Text(it) }

                part is UIMessagePart.Reasoning && options.expandReasoning -> splitTextToExportChunks(
                    text = part.reasoning,
                    maxHeightPx = maxBlockPx.toFloat(),
                ) { chunk ->
                    estimateMobileBlockPx(
                        message,
                        listOf(part.copy(reasoning = chunk)),
                        layout,
                        options.expandReasoning,
                    ).toFloat()
                }.map { part.copy(reasoning = it) }

                else -> listOf(part)
            }
            pieces.forEach { piece ->
                blocks += MobileExportBlock(
                    message = message,
                    parts = listOf(piece),
                    estimatedHeightPx = estimateMobileBlockPx(
                        message,
                        listOf(piece),
                        layout,
                        options.expandReasoning,
                    ),
                )
            }
        }
    }
    return blocks
}

/** 贪心装箱：从上一页装到装不下就换页；单块超过整页预算时也会独占一页，不会被丢弃 */
internal fun <T> paginateMobileExportBlocks(
    items: List<T>,
    heightOf: (T) -> Int,
    pageBudgetPx: Int,
): List<List<T>> {
    if (items.isEmpty()) return emptyList()
    val pages = mutableListOf<List<T>>()
    var current = mutableListOf<T>()
    var used = 0
    for (item in items) {
        val height = heightOf(item).coerceAtLeast(1)
        if (current.isNotEmpty() && used + height > pageBudgetPx) {
            pages += current
            current = mutableListOf()
            used = 0
        }
        current += item
        used += height
    }
    if (current.isNotEmpty()) pages += current
    return pages
}

/** 同一页里相邻的同一消息切片合成一个气泡组，模型标签只显示一次 */
private fun groupMobilePage(blocks: List<MobileExportBlock>): List<MobileExportPageGroup> {
    val groups = mutableListOf<MobileExportPageGroup>()
    for (block in blocks) {
        val last = groups.lastOrNull()
        if (last != null && last.message.id == block.message.id) {
            groups[groups.lastIndex] = last.copy(parts = last.parts + block.parts)
        } else {
            groups += MobileExportPageGroup(message = block.message, parts = block.parts)
        }
    }
    return groups
}

/**
 * 生成手机阅读版图片（可能多张）。返回临时目录里的文件列表，按页序排列。
 */
internal suspend fun writeMobileImageExports(
    context: Context,
    scope: CoroutineScope,
    conversation: Conversation,
    messages: List<UIMessage>,
    settings: Settings,
    options: ExportOptions,
): List<File> {
    val configuration = context.resources.configuration
    val screenWidthDp = minOf(configuration.screenWidthDp, configuration.screenHeightDp)
    val pageWidthDp = screenWidthDp.coerceIn(MOBILE_EXPORT_MIN_PAGE_WIDTH_DP, MOBILE_EXPORT_MAX_PAGE_WIDTH_DP)
    val layout = mobileExportLayout(pageWidthDp)

    val chromePx = ceil(MOBILE_EXPORT_PAGE_CHROME_DP * layout.density).toInt()
    val pageBudgetPx = (MOBILE_EXPORT_MAX_PAGE_HEIGHT_PX * MOBILE_EXPORT_PAGE_SAFETY - chromePx)
        .toInt()
        .coerceAtLeast(1200)
    val maxBlockPx = (pageBudgetPx * MOBILE_EXPORT_BLOCK_RATIO).toInt()

    val blocks = buildMobileExportBlocks(messages, options, layout, maxBlockPx)
    val pages = paginateMobileExportBlocks(blocks, { it.estimatedHeightPx }, pageBudgetPx)
        .ifEmpty { listOf(emptyList()) }
    val groupsPerPage = pages.map(::groupMobilePage)

    val composer = BitmapComposer(scope)
    val activity = context.getActivity() ?: error("Failed to get activity")
    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
    val files = mutableListOf<File>()
    groupsPerPage.forEachIndexed { index, groups ->
        val bitmap = composer.composableToBitmap(
            activity = activity,
            width = pageWidthDp.dp,
            screenDensity = Density(layout.density, fontScale = 1f),
            content = {
                CompositionLocalProvider(LocalSettings provides settings) {
                    MobileExportedPage(
                        conversation = conversation,
                        groups = groups,
                        options = options,
                        pageNumber = index + 1,
                        pageCount = groupsPerPage.size,
                        pageWidthDp = pageWidthDp,
                        settings = settings,
                    )
                }
            },
        )
        try {
            val file = withContext(Dispatchers.IO) {
                val target = context.appTempFolder.resolve("chat-export-$stamp-${index + 1}.png")
                FileOutputStream(target).use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Failed to encode image" }
                }
                target
            }
            files += file
        } finally {
            bitmap.recycle()
        }
    }
    return files
}

/** 把导出的图片存进系统相册；返回实际保存成功的张数 */
internal suspend fun saveExportImagesToGallery(context: Context, files: List<File>): Int =
    withContext(Dispatchers.IO) {
        var saved = 0
        for (file in files) {
            val ok = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val resolver = context.contentResolver
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/RikkaHub")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: error("Failed to create gallery entry")
                    resolver.openOutputStream(uri)?.use { out ->
                        file.inputStream().use { input -> input.copyTo(out) }
                    } ?: error("Failed to open gallery stream")
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    true
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                        "RikkaHub",
                    ).apply { mkdirs() }
                    val target = File(dir, file.name)
                    file.copyTo(target, overwrite = true)
                    MediaScannerConnection.scanFile(
                        context.applicationContext,
                        arrayOf(target.absolutePath),
                        arrayOf("image/png"),
                        null,
                    )
                    true
                }
            }.getOrDefault(false)
            if (ok) saved++
        }
        saved
    }

/** 分享导出的图片：单张走普通分享，多张一次分享多张 */
internal fun shareExportImages(context: Context, files: List<File>) {
    if (files.isEmpty()) return
    val uris = files.map {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it)
    }
    val chooserTitle = context.getString(R.string.chat_page_export_share_via)
    if (uris.size == 1) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uris.first())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, chooserTitle))
        return
    }
    val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
        type = "image/png"
        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(uris))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newUri(context.contentResolver, "images", uris.first()).also { clip ->
            uris.drop(1).forEach { uri -> clip.addItem(ClipData.Item(uri)) }
        }
    }
    context.startActivity(Intent.createChooser(intent, chooserTitle))
}

@Composable
private fun MobileExportedPage(
    conversation: Conversation,
    groups: List<MobileExportPageGroup>,
    options: ExportOptions,
    pageNumber: Int,
    pageCount: Int,
    pageWidthDp: Int,
    settings: Settings,
) {
    val navBackStack = remember { mutableStateListOf<NavKey>() }
    val navigator = Navigator(navBackStack)
    val toasterState = rememberToasterState()
    RikkahubTheme {
        CompositionLocalProvider(
            LocalNavController provides navigator,
            LocalToaster provides toasterState,
        ) {
            Surface(modifier = Modifier.width(pageWidthDp.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(horizontal = MOBILE_EXPORT_PAGE_PADDING_DP.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = conversation.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "$pageNumber / $pageCount",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    groups.forEach { group ->
                        MobileExportedGroup(group = group, options = options, settings = settings)
                    }
                    Text(
                        text = stringResource(R.string.export_image_warning),
                        fontSize = 9.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MobileExportedGroup(
    group: MobileExportPageGroup,
    options: ExportOptions,
    settings: Settings,
) {
    val message = group.message
    val label = exportModelLabel(message, settings)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (label != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AutoAIIcon(name = label.icon, modifier = Modifier.size(22.dp))
                Text(
                    text = label.text,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        ) {
            val content: @Composable () -> Unit = {
                Column(verticalArrangement = Arrangement.spacedBy(MOBILE_EXPORT_PART_GAP_DP.dp)) {
                    group.parts.forEach { part ->
                        MobileExportedPart(part = part, options = options)
                    }
                }
            }
            when {
                message.role == MessageRole.USER -> {
                    Card(shape = MaterialTheme.shapes.medium) {
                        Column(modifier = Modifier.padding(MOBILE_EXPORT_BUBBLE_PADDING_DP.dp)) { content() }
                    }
                }

                settings.displaySetting.showAssistantBubble -> {
                    Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                    ) {
                        Column(modifier = Modifier.padding(MOBILE_EXPORT_BUBBLE_PADDING_DP.dp)) { content() }
                    }
                }

                else -> content()
            }
        }
    }
}

@Composable
private fun MobileExportedPart(part: UIMessagePart, options: ExportOptions) {
    when (part) {
        is UIMessagePart.Text -> {
            if (part.text.isNotBlank()) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                    MarkdownBlock(content = part.text)
                }
            }
        }

        is UIMessagePart.Reasoning -> {
            if (options.expandReasoning) {
                ProvideTextStyle(MaterialTheme.typography.bodySmall) {
                    MarkdownBlock(
                        content = part.reasoning,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.deep_thinking),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        is UIMessagePart.Image -> {
            val context = LocalContext.current
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(part.url)
                    .allowHardware(false)
                    .crossfade(false)
                    .build(),
                contentDescription = "Image",
                modifier = Modifier
                    .sizeIn(maxHeight = 300.dp)
                    .clip(RoundedCornerShape(12.dp)),
            )
        }

        else -> Unit
    }
}

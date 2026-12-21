package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Locale
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.StorySearchCallTrace
import me.rerere.rikkahub.data.ai.StorySearchHitTrace
import me.rerere.rikkahub.data.ai.StorySearchTrace

/**
 * 消息下方的「检索 N」入口：点开看这一轮剧情检索（story_search）的明细。
 *
 * 和日常模式的「召回 N」对应：那边记录召回了哪几条，这边记录搜了什么、每段得了多少分、
 * 其余为什么没入选，方便以后按分数调相似度阈值。明细在生成途中逐次累积（[UIMessage.storySearchTrace]），
 * 没有检索过的消息不显示入口。
 */
@Composable
fun ChatMessageStorySearchLine(
    message: UIMessage,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f),
) {
    val trace = remember(message.storySearchTrace) { StorySearchTrace.decode(message.storySearchTrace) }
    if (trace == null || trace.isEmpty) return
    var showSheet by remember { mutableStateOf(false) }

    Text(
        text = stringResource(R.string.chat_message_story_search_entry, trace.calls.size),
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable { showSheet = true }
            .padding(horizontal = 4.dp, vertical = 2.dp),
    )

    if (showSheet) {
        ModalBottomSheet(onDismissRequest = { showSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = stringResource(R.string.chat_message_story_search_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.chat_message_story_search_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                trace.calls.forEachIndexed { index, call ->
                    StorySearchCallCard(index + 1, call)
                }
            }
        }
    }
}

@Composable
private fun StorySearchCallCard(number: Int, call: StorySearchCallTrace) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.chat_message_story_search_call, number),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = stringResource(
                R.string.chat_message_story_search_queries,
                call.queries.joinToString(" / "),
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        val mode = stringResource(
            if (call.vectorUsed) {
                R.string.chat_message_story_search_meta_vector
            } else {
                R.string.chat_message_story_search_meta_keyword
            }
        )
        Text(
            text = stringResource(
                R.string.chat_message_story_search_meta,
                call.candidates,
                call.limit,
                mode,
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (call.hits.isEmpty()) {
            Text(
                text = stringResource(R.string.chat_message_story_search_no_hits),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        call.hits.forEach { hit -> StorySearchHitRow(hit) }
        Text(
            text = stringResource(
                R.string.chat_message_story_search_missed,
                call.zeroScore,
                call.belowLimit,
                call.skippedVisible,
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StorySearchHitRow(hit: StorySearchHitTrace) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = hit.id,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = hit.block,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.chat_message_story_search_score, formatScore(hit.score)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = listOf(
                stringResource(
                    R.string.chat_message_story_search_cosine,
                    hit.cosine?.let { formatCosine(it) }
                        ?: stringResource(R.string.chat_message_story_search_none),
                ),
                stringResource(R.string.chat_message_story_search_lexical, formatScore(hit.lexical)),
            ).joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = hit.digest,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

private fun formatScore(value: Double): String =
    String.format(Locale.ROOT, "%.3f", value)

private fun formatCosine(value: Double): String =
    String.format(Locale.ROOT, "%.2f", value)

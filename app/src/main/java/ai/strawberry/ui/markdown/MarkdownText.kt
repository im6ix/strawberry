package ai.strawberry.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val codeBg = scheme.surfaceContainerHigh
    val link = scheme.tertiary
    val blocks = remember(text, codeBg, link) { parseMarkdown(text, codeBg, link) }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Heading -> Text(
                    text = block.text,
                    color = scheme.onSurface,
                    fontSize = when (block.level) {
                        1 -> 24.sp
                        2 -> 21.sp
                        3 -> 18.sp
                        4 -> 17.sp
                        else -> 16.sp
                    },
                    lineHeight = when (block.level) {
                        1 -> 30.sp
                        2 -> 27.sp
                        3 -> 24.sp
                        else -> 22.sp
                    },
                    fontWeight = FontWeight.Bold,
                )

                is MdBlock.Paragraph -> Text(
                    text = block.text,
                    color = scheme.onSurface,
                    fontSize = 16.sp,
                    lineHeight = 24.sp,
                )

                is MdBlock.Bullet -> Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = (block.level * 14).dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = bulletMarker(block.level, block.marker),
                        color = scheme.primary,
                        fontSize = 16.sp,
                        lineHeight = 24.sp,
                        modifier = Modifier.width(18.dp),
                    )
                    Text(
                        text = block.text,
                        color = scheme.onSurface,
                        fontSize = 16.sp,
                        lineHeight = 24.sp,
                        modifier = Modifier.weight(1f),
                    )
                }

                is MdBlock.Numbered -> Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = (block.level * 14).dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = "${block.index}.",
                        color = scheme.primary,
                        fontSize = 16.sp,
                        lineHeight = 24.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.width(28.dp),
                    )
                    Text(
                        text = block.text,
                        color = scheme.onSurface,
                        fontSize = 16.sp,
                        lineHeight = 24.sp,
                        modifier = Modifier.weight(1f),
                    )
                }

                is MdBlock.Quote -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .drawBehind {
                            drawRect(
                                color = scheme.tertiary,
                                size = Size(3.dp.toPx(), size.height),
                            )
                        }
                        .padding(start = 13.dp, top = 2.dp, bottom = 2.dp),
                ) {
                    Text(
                        text = block.text,
                        color = scheme.onSurfaceVariant,
                        fontSize = 16.sp,
                        lineHeight = 24.sp,
                    )
                }

                is MdBlock.Code -> Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(codeBg),
                ) {
                    block.language?.let { language ->
                        Text(
                            text = language.uppercase(Locale.US),
                            color = scheme.tertiary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.8.sp,
                            modifier = Modifier.padding(start = 14.dp, top = 10.dp, end = 14.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Text(
                            text = block.code,
                            color = scheme.onSurface,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                            lineHeight = 21.sp,
                        )
                    }
                }

                is MdBlock.Table -> Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(scheme.surface),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(scheme.surfaceContainerHigh),
                    ) {
                        block.headers.forEachIndexed { idx, header ->
                            Text(
                                text = header,
                                color = scheme.onSurface,
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = block.alignments[idx].toTextAlign(),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }
                    block.rows.forEach { row ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(scheme.outlineVariant),
                        )
                        Row(modifier = Modifier.fillMaxWidth()) {
                            row.forEachIndexed { idx, cell ->
                                Text(
                                    text = cell,
                                    color = scheme.onSurface,
                                    fontSize = 14.sp,
                                    lineHeight = 20.sp,
                                    textAlign = block.alignments[idx].toTextAlign(),
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                }

                MdBlock.Rule -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(scheme.outlineVariant),
                )
            }
        }
    }
}

private fun bulletMarker(level: Int, original: String): String = when {
    original == "•" -> "•"
    level % 3 == 0 -> "•"
    level % 3 == 1 -> "◦"
    else -> "▪"
}

private fun TableAlign?.toTextAlign(): androidx.compose.ui.text.style.TextAlign = when (this) {
    TableAlign.Center -> androidx.compose.ui.text.style.TextAlign.Center
    TableAlign.Right -> androidx.compose.ui.text.style.TextAlign.End
    else -> androidx.compose.ui.text.style.TextAlign.Start
}

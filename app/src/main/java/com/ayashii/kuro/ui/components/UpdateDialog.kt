package com.ayashii.kuro.ui.components

import com.ayashii.kuro.ui.icons.KuroIcons

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.ui.res.stringResource
import com.ayashii.kuro.R
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import com.ayashii.kuro.BuildConfig
import java.util.Locale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ayashii.kuro.data.update.UpdateDownloadStatus
import com.ayashii.kuro.data.update.UpdateInfo
import com.ayashii.kuro.data.update.UpdateManager
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.Typography

@Composable
fun UpdateDialog(
    updateInfo: UpdateInfo,
    onDownloadClick: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = KuroAppTheme.colors
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    val downloadState by UpdateManager.getInstance(context).downloadState.collectAsState()
    LaunchedEffect(Unit) {
        /* Surface a verified Ready APK restored after process death. */
        UpdateManager.getInstance(context).refreshReadyState()
    }
    val isThisUpdate = downloadState.versionName == updateInfo.versionName
    /* A Ready APK for this version stays installable even while a
       different version's download state is on screen. */
    val status = when {
        isThisUpdate -> downloadState.status
        downloadState.readyVersionName == updateInfo.versionName ->
            UpdateDownloadStatus.Ready
        else -> UpdateDownloadStatus.Idle
    }
    val busy = status == UpdateDownloadStatus.Downloading || status == UpdateDownloadStatus.Verifying

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.90f)
                .clip(RoundedCornerShape(24.dp))
                .background(colors.surface)
                .border(1.dp, colors.border, RoundedCornerShape(24.dp))
                .padding(24.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(colors.card)
                            .border(1.dp, colors.border, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = KuroIcons.Download,
                            contentDescription = null,
                            tint = colors.textPrimary,
                            modifier = Modifier.size(24.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column {
                        Text(
                            text = stringResource(R.string.update_available),
                            style = Typography.titleMedium.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold),
                            color = colors.textPrimary
                        )
                        Text(
                            text = buildString {
                                append("v")
                                append(BuildConfig.VERSION_NAME)
                                append(" \u2192 v")
                                append(updateInfo.versionName)
                                formatApkSize(updateInfo.apkSizeBytes)?.let {
                                    append(" \u00B7 ")
                                    append(it)
                                }
                            },
                            style = Typography.bodySmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                            color = colors.textSecondary
                        )
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                if (updateInfo.releaseNotes.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.update_whats_new),
                        style = Typography.labelSmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                        color = colors.textMuted
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.card)
                            .border(1.dp, colors.border, RoundedCornerShape(12.dp))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(scrollState)
                                .padding(12.dp)
                        ) {
                            ReleaseNotesMarkdown(updateInfo.releaseNotes)
                        }
                        if (scrollState.canScrollForward) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .height(28.dp)
                                    .background(
                                        Brush.verticalGradient(
                                            listOf(Color.Transparent, colors.card)
                                        )
                                    )
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(20.dp))
                }

                if (status != UpdateDownloadStatus.Idle) {
                    Spacer(modifier = Modifier.height(4.dp))
                    if (busy) {
                        val progress = downloadState.progress
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                                color = colors.textPrimary,
                                trackColor = colors.card
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                color = colors.textPrimary,
                                trackColor = colors.card
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    Text(
                        text = when (status) {
                            UpdateDownloadStatus.Downloading -> downloadState.progress?.let {
                                stringResource(R.string.update_downloading_percent, (it * 100).toInt())
                            } ?: stringResource(R.string.update_downloading)
                            UpdateDownloadStatus.Verifying -> stringResource(R.string.update_verifying)
                            UpdateDownloadStatus.Ready -> stringResource(R.string.update_ready_install)
                            UpdateDownloadStatus.Failed -> stringResource(R.string.update_download_failed)
                            UpdateDownloadStatus.Idle -> ""
                        },
                        style = Typography.bodySmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        color = colors.textSecondary
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, colors.border)
                    ) {
                        Text(
                            text = stringResource(R.string.update_later),
                            color = colors.textSecondary,
                            style = Typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                        )
                    }

                    Button(
                        onClick = {
                            when (status) {
                                UpdateDownloadStatus.Ready ->
                                    UpdateManager.getInstance(context).installReadyUpdate()
                                UpdateDownloadStatus.Downloading,
                                UpdateDownloadStatus.Verifying -> Unit
                                else -> onDownloadClick()
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1.3f),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.textPrimary,
                            contentColor = colors.background
                        )
                    ) {
                        Icon(
                            imageVector = KuroIcons.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(
                                when (status) {
                                    UpdateDownloadStatus.Ready -> R.string.update_install_now
                                    UpdateDownloadStatus.Failed -> R.string.update_retry
                                    else -> R.string.update_now
                                }
                            ),
                            style = Typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    }
                }
            }
        }
    }
}

/* Lightweight markdown for release notes: headings, bullets, bold and
   inline code, without pulling a markdown library into a 4MB app. */
@Composable
private fun ReleaseNotesMarkdown(notes: String) {
    val colors = KuroAppTheme.colors
    val lines = notes.lines()
    lines.forEachIndexed { index, rawLine ->
        val line = rawLine.trim()
        when {
            line.isEmpty() -> Spacer(modifier = Modifier.height(6.dp))
            line.startsWith("#") -> {
                if (index > 0) Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = inlineMarkdown(line.trimStart('#').trim()),
                    style = Typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Bold),
                    color = colors.textPrimary
                )
                Spacer(modifier = Modifier.height(4.dp))
            }
            line.startsWith("- ") || line.startsWith("* ") || line.startsWith("\u2022 ") -> {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "\u2022",
                        style = Typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = colors.textMuted
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = inlineMarkdown(line.drop(2).trim()),
                        style = Typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = colors.textPrimary,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
            }
            else -> {
                Text(
                    text = inlineMarkdown(line),
                    style = Typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = colors.textPrimary
                )
                Spacer(modifier = Modifier.height(3.dp))
            }
        }
    }
}

private fun inlineMarkdown(text: String): AnnotatedString {
    val withoutLinks = text.replace(Regex("\\[([^\\]]+)\\]\\([^)]*\\)"), "$1")
    return buildAnnotatedString {
        var rest = withoutLinks
        while (rest.isNotEmpty()) {
            val boldStart = rest.indexOf("**")
            val codeStart = rest.indexOf('`')
            val next = listOf(boldStart, codeStart).filter { it >= 0 }.minOrNull()
            if (next == null) {
                append(rest)
                break
            }
            append(rest.substring(0, next))
            rest = rest.substring(next)
            if (rest.startsWith("**")) {
                val end = rest.indexOf("**", 2)
                if (end < 0) {
                    append(rest.replace("**", ""))
                    break
                }
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(rest.substring(2, end))
                }
                rest = rest.substring(end + 2)
            } else {
                val end = rest.indexOf('`', 1)
                if (end < 0) {
                    append(rest.replace("`", ""))
                    break
                }
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) {
                    append(rest.substring(1, end))
                }
                rest = rest.substring(end + 1)
            }
        }
    }
}

private fun formatApkSize(bytes: Long?): String? {
    if (bytes == null || bytes <= 0L) return null
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.1f MB", mb)
    } else {
        String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }
}

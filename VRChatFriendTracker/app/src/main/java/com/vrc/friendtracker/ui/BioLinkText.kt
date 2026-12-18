package com.vrc.friendtracker.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle

private val URL_PATTERN = Regex("""(?i)(?:https?://|www\.)[^\s<>"']+""")
private const val TRAILING_PUNCTUATION = ".,;:!?)]}，。！？；：、"

/**
 * Renders bio text and turns http/https (and www.) URLs into tappable links.
 * Ordinary text keeps the caller's style; links use the theme primary colour
 * and an underline so they remain recognisable in both themes.
 */
@Composable
fun LinkifiedBioText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    val uriHandler = LocalUriHandler.current
    val linkColor = MaterialTheme.colorScheme.primary
    val annotated = remember(text, linkColor, uriHandler) {
        if (URL_PATTERN.containsMatchIn(text)) {
            buildLinkifiedText(text, linkColor) { url ->
                runCatching { uriHandler.openUri(url) }
            }
        } else {
            null
        }
    }
    if (annotated == null) {
        // Plain bios stay on the cheap Text path; link annotations are only
        // allocated for the visible cards that actually contain a URL.
        Text(
            text = text,
            modifier = modifier,
            style = style,
            color = color,
            maxLines = maxLines,
            overflow = overflow,
        )
    } else {
        Text(
            text = annotated,
            modifier = modifier,
            style = style,
            color = color,
            maxLines = maxLines,
            overflow = overflow,
        )
    }
}

/** Renders one URL from the profile's dedicated bioLinks list as a full link. */
@Composable
fun BioUrlText(
    url: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodySmall,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    val uriHandler = LocalUriHandler.current
    val target = remember(url) { normalizeBioUrl(url, allowBareDomain = true) }
    val linkColor = MaterialTheme.colorScheme.primary
    val annotated = remember(url, target, linkColor, uriHandler) {
        if (target == null) {
            buildAnnotatedString { append(url) }
        } else {
            buildAnnotatedString {
                withLink(
                    LinkAnnotation.Url(
                        target,
                        TextLinkStyles(
                            style = SpanStyle(
                                color = linkColor,
                                textDecoration = TextDecoration.Underline,
                            ),
                        ),
                        LinkInteractionListener {
                            runCatching { uriHandler.openUri(target) }
                        },
                    ),
                ) {
                    withStyle(
                        SpanStyle(
                            color = linkColor,
                            textDecoration = TextDecoration.Underline,
                        ),
                    ) {
                        append(url)
                    }
                }
            }
        }
    }
    Text(
        text = annotated,
        modifier = modifier,
        style = style,
        color = color,
    )
}

private fun buildLinkifiedText(
    text: String,
    linkColor: Color,
    openUrl: (String) -> Unit,
) = buildAnnotatedString {
    var copiedUntil = 0
    for (match in URL_PATTERN.findAll(text)) {
        val display = match.value.trimEnd { it in TRAILING_PUNCTUATION }
        if (display.isEmpty()) continue
        val target = normalizeBioUrl(display, allowBareDomain = true) ?: continue
        val start = match.range.first
        if (start > copiedUntil) append(text.substring(copiedUntil, start))
        withLink(
            LinkAnnotation.Url(
                target,
                TextLinkStyles(
                    style = SpanStyle(
                        color = linkColor,
                        textDecoration = TextDecoration.Underline,
                    ),
                ),
                LinkInteractionListener { openUrl(target) },
            ),
        ) {
            withStyle(
                SpanStyle(
                    color = linkColor,
                    textDecoration = TextDecoration.Underline,
                ),
            ) {
                append(display)
            }
        }
        copiedUntil = start + display.length
    }
    if (copiedUntil < text.length) append(text.substring(copiedUntil))
}

private fun normalizeBioUrl(raw: String, allowBareDomain: Boolean): String? {
    val value = raw.trim().trimEnd { it in TRAILING_PUNCTUATION }
    if (value.isBlank()) return null
    val lower = value.lowercase()
    return when {
        lower.startsWith("https://") || lower.startsWith("http://") -> value
        value.startsWith("www.", ignoreCase = true) -> "https://$value"
        allowBareDomain && DOMAIN_PATTERN.matches(value) -> "https://$value"
        else -> null
    }
}

private val DOMAIN_PATTERN = Regex(
    """(?i)^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}(?:/[^\s<>"']*)?$""",
)

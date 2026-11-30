package io.github.stream29.feedreader.desktop.storage

import io.github.stream29.feedreader.shared.FeedInputValidation
import io.github.stream29.feedreader.shared.FeedItemDetail
import io.github.stream29.feedreader.shared.FeedItemSummary
import io.github.stream29.feedreader.shared.FeedStatus
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** Parses the feed's flat YAML metadata subset, not arbitrary YAML documents. */
object MarkdownMetadataParser {
    fun parse(
        id: String,
        markdown: String,
        status: FeedStatus = FeedStatus.UNREAD,
        fileModifiedEpochMs: Long? = null,
    ): FeedItemDetail {
        val text = markdown.removePrefix("\uFEFF")
        val opening = delimiter.matchAt(text, 0)
        val closing = opening?.let { delimiter.find(text, it.range.last + 1) }
        val front = if (opening != null && closing != null) {
            val yaml = text.substring(opening.range.last + 1, closing.range.first)
            FrontMatter(yaml).takeIf { it.hasMapping || yaml.isBlank() }
        } else null
        val body = if (front != null && closing != null) text.substring(closing.range.last + 1) else text
        val lines = body.lines()
        val header = leadingMetadata(lines)
        val scan = scanMarkdown(lines, header.indices)
        val basename = id.removeSuffix(".md")
        val filenameDate = datePrefix.find(basename)
        val title = front?.get("title") ?: scan.title
            ?: basename.replaceFirst(datePrefix, "").ifBlank { basename.ifBlank { id } }
        val date = validDate(front?.get("date")) ?: validDate(filenameDate?.groupValues?.get(1))
            ?: legacyDate(header.fields["发布日期"])
            // Undated Markdown such as a directory README still belongs to the feed. Use a
            // deterministic display/sort date without altering any publication metadata.
            ?: fileModifiedEpochMs?.let { Instant.fromEpochMilliseconds(it).toLocalDateTime(TimeZone.UTC).date.toString() }
            ?: ""
        val author = front?.get("author") ?: header.fields.entries
            .firstOrNull { it.key.replace(" ", "") in authorKeys }?.value?.let(::plainText).orEmpty()
        val source = sequenceOf(
            front?.get("source_url"),
            front?.get("bvid")?.let { "https://www.bilibili.com/video/$it" },
            (front?.get("youtube_id") ?: front?.get("youtubeId"))?.let { "https://www.youtube.com/watch?v=$it" },
            firstUrl.find(header.quotes)?.value?.trimEnd('.', ',', '。', '，', '；', '、', '*'),
        ).filterNotNull().firstOrNull {
            runCatching { FeedInputValidation.requireValidExternalUrl(it) }.isSuccess
        }
        val prose = scan.prose
        val words = countWords(prose)
        val excerpt = prose.ifBlank { scan.title.orEmpty() }
        val cutoff = if (excerpt.getOrNull(159)?.isHighSurrogate() == true) 159 else 160
        return FeedItemDetail(
            FeedItemSummary(
                id = id,
                status = status,
                title = title,
                author = author,
                date = date,
                category = front?.get("category") ?: "未分类",
                tags = front?.tags.orEmpty(),
                sourceUrl = source,
                excerpt = if (excerpt.length <= 160) excerpt else excerpt.take(cutoff).trimEnd() + "…",
                wordCount = words,
                estimatedMinutes = ((words.toLong() + 399) / 400).toInt().coerceAtLeast(1),
                hasMermaid = scan.hasMermaid,
                hasMath = scan.hasMath,
                readingProgress = 0.0,
            ),
            body,
            fileModifiedEpochMs ?: 0L,
        )
    }

    private val delimiter = Regex("""^---[ \t]*(?:\r?\n|$)""", RegexOption.MULTILINE)
    private val datePrefix = Regex("""^(\d{4}-\d{2}-\d{2})-""")
    private val quotedDate = Regex("""(?<!\d)(\d{4})\s*[-/.年]\s*(\d{1,2})\s*[-/.月]\s*(\d{1,2})(?!\d)""")
    private val firstUrl = Regex("""https?://[^\s<>\])"'）】]+""", RegexOption.IGNORE_CASE)
    private val authorKeys = setOf(
        "UP主", "主讲", "主讲人", "主讲作者", "主讲机构", "现场主讲", "现场主讲人", "原创作者", "来源公众号",
        "作者", "演讲者", "演讲人", "讲者", "公众号",
    )

    private fun validDate(value: String?): String? =
        value?.let { runCatching { LocalDate.parse(it).toString() }.getOrNull() }

    private fun legacyDate(value: String?): String? {
        val date = value?.let(quotedDate::find) ?: return null
        val (year, month, day) = date.destructured
        return validDate("$year-${month.padStart(2, '0')}-${day.padStart(2, '0')}")
    }

    private val yamlKey = Regex("""[a-zA-Z_][a-zA-Z0-9_-]*""")

    private class FrontMatter(yaml: String) {
        private val fields = mutableMapOf<String, String>()
        val tags: List<String>
        val hasMapping: Boolean

        init {
            var readingTags = false
            var mapping = false
            val values = mutableListOf<String>()
            for (line in yaml.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
                if (readingTags && trimmed.startsWith("- ")) {
                    scalar(trimmed.drop(2)).takeIf(String::isNotBlank)?.let(values::add)
                    continue
                }
                readingTags = false
                if (line.first().isWhitespace()) continue
                if (':' !in line) continue
                val key = scalar(line.substringBefore(':').trimEnd())
                if (!yamlKey.matches(key)) continue
                mapping = true
                val value = withoutComment(line.substringAfter(':').trimStart()).trimEnd()
                if (key == "tags") {
                    readingTags = value.isEmpty()
                    if (!readingTags) {
                        val tokens = if (value.startsWith('[') && value.endsWith(']')) {
                            splitQuoted(value.substring(1, value.lastIndex), ',')
                        } else listOf(value)
                        values.addAll(tokens.map(::scalar).filter(String::isNotBlank))
                    }
                } else {
                    scalar(value).takeIf(String::isNotBlank)?.let { fields[key] = it }
                }
            }
            tags = values.distinct()
            hasMapping = mapping
        }

        operator fun get(key: String): String? = fields[key]
    }

    private fun withoutComment(value: String): String =
        value.substring(0, separators(value, '#').firstOrNull { it == 0 || value[it - 1].isWhitespace() } ?: value.length)

    private fun splitQuoted(value: String, separator: Char): List<String> = buildList {
        var start = 0
        for (end in separators(value, separator)) {
            add(value.substring(start, end))
            start = end + 1
        }
        add(value.substring(start))
    }

    private fun separators(value: String, separator: Char): List<Int> = buildList {
        var quote: Char? = null
        var atStart = true
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                quote == '"' && c == '\\' -> i++
                quote == '\'' && c == '\'' && value.getOrNull(i + 1) == '\'' -> i++
                c == quote -> quote = null
                quote == null && c == separator -> { add(i); atStart = true }
                quote == null && (c == '[' || c == ',') -> atStart = true
                quote == null && atStart && (c == '"' || c == '\'') -> { quote = c; atStart = false }
                !c.isWhitespace() -> atStart = false
            }
            i++
        }
    }

    private val yamlEscape = Regex("""\\(u[0-9a-fA-F]{4}|x[0-9a-fA-F]{2}|["\\/nrt])""")

    private fun scalar(value: String): String {
        val text = withoutComment(value.trim()).trim()
        if (text.length >= 2 && text.startsWith('\'') && text.endsWith('\'')) {
            return text.substring(1, text.lastIndex).replace("''", "'")
        }
        if (text.length >= 2 && text.startsWith('"') && text.endsWith('"')) {
            return yamlEscape.replace(text.substring(1, text.lastIndex)) { match ->
                when (val escape = match.groupValues[1]) {
                    "n" -> "\n"
                    "r" -> "\r"
                    "t" -> "\t"
                    else -> if (escape.length == 1) escape else escape.drop(1).toInt(16).toChar().toString()
                }
            }
        }
        return if (text.equals("null", ignoreCase = true) || text == "~") "" else text
    }

    private data class Header(val indices: IntRange, val fields: Map<String, String>, val quotes: String)
    private val quotePrefix = Regex("""^ {0,3}>[ \t]?""")
    private val field = Regex("""^(?:[-+*]\s+)?[*_]*([^：:*_]+?)[*_]*\s*[:：]\s*[*_]*(.+)$""")
    private val heading = Regex("""^ {0,3}#[ \t]+(.+?)[ \t]*$""")

    private fun leadingMetadata(lines: List<String>): Header {
        var i = lines.indexOfFirst { it.isNotBlank() }
        if (i >= 0 && heading.matches(lines[i])) {
            i++
            while (i < lines.size && lines[i].isBlank()) i++
        }
        if (i < 0) return Header(IntRange.EMPTY, emptyMap(), "")
        val start = i
        val quotes = mutableListOf<String>()
        val fields = linkedMapOf<String, String>()
        while (i < lines.size) {
            if (lines[i].isBlank()) {
                i++
                continue
            }
            val prefix = quotePrefix.find(lines[i]) ?: break
            val quote = lines[i++].substring(prefix.range.last + 1)
            quotes.add(quote)
            field.find(quote.trim())?.let {
                fields.getOrPut(it.groupValues[1].trim()) { it.groupValues[2].trim() }
            }
        }
        val metadata = fields.keys.any { it.replace(" ", "") in authorKeys || it == "发布日期" } ||
            quotes.any { firstUrl.containsMatchIn(it) }
        return Header(if (metadata) start until i else IntRange.EMPTY, fields, quotes.joinToString("\n"))
    }

    private data class Scan(val title: String?, val prose: String, val hasMermaid: Boolean, val hasMath: Boolean)
    private data class OpenFence(val marker: String, val listIndent: Int, val quoteDepth: Int)
    private val fence = Regex("""^ {0,3}(`{3,}|~{3,})(.*)$""")
    private val listFence = Regex("""^( {0,3}(?:[-+*]|\d{1,9}[.)])[ \t]+)(.+)$""")
    private val inlineCode = Regex("""(?<!`)(`+)(?!`).*?(?<!`)\1(?!`)""", RegexOption.DOT_MATCHES_ALL)
    private val closingHashes = Regex("""[ \t]+#+$""")

    private fun scanMarkdown(lines: List<String>, metadata: IntRange): Scan {
        var activeFence: OpenFence? = null
        var title: String? = null
        var mermaid = false
        var math = false
        val paragraph = StringBuilder()
        fun checkParagraph() {
            if (!math && '$' in paragraph) {
                math = inlineCode.replace(paragraph) { code -> code.value.filter { it == '\n' }.ifEmpty { " " } }
                    .lineSequence().any(::containsMath)
            }
            paragraph.clear()
        }
        val prose = buildString {
            for ((index, rawLine) in lines.withIndex()) {
                if (index in metadata) {
                    checkParagraph()
                    continue
                }
                var line = rawLine
                var quoteDepth = 0
                while (true) {
                    val prefix = quotePrefix.find(line) ?: break
                    line = line.substring(prefix.range.last + 1)
                    quoteDepth++
                }
                val open = activeFence
                if (open != null && quoteDepth >= open.quoteDepth) {
                    val indent = line.takeWhile { it == ' ' }.length.coerceAtMost(open.listIndent)
                    val closing = fence.matchEntire(line.drop(indent))
                    val endRun = closing?.groupValues?.get(1)
                    if (endRun != null && endRun.first() == open.marker.first() &&
                        endRun.length >= open.marker.length && closing.groupValues[2].isBlank()
                    ) activeFence = null
                    continue
                }
                activeFence = null
                val list = listFence.matchEntire(line)
                val marker = fence.matchEntire(line) ?: list?.let { fence.matchEntire(it.groupValues[2]) }
                val run = marker?.groupValues?.get(1)
                val info = marker?.groupValues?.get(2).orEmpty()
                if (run != null && (run.first() == '~' || '`' !in info)) {
                    checkParagraph()
                    activeFence = OpenFence(run, list?.groupValues?.get(1)?.length ?: 0, quoteDepth)
                    mermaid = mermaid || info.trim().split(' ', '\t').first().equals("mermaid", ignoreCase = true)
                    continue
                }
                if (line.isBlank() || line.startsWith("    ") || line.startsWith('\t')) {
                    checkParagraph()
                    continue
                }
                if (!math) paragraph.appendLine(line)
                val h1 = heading.matchEntire(rawLine)
                if (h1 != null && title == null) {
                    title = plainText(h1.groupValues[1].replace(closingHashes, "")).takeIf(String::isNotBlank)
                    continue
                }
                val text = plainText(line)
                if (text.isNotEmpty()) {
                    if (isNotEmpty()) append(' ')
                    append(text)
                }
            }
        }
        checkParagraph()
        return Scan(title, prose, mermaid, math)
    }

    private fun containsMath(line: String): Boolean {
        var open = -1
        var slashes = 0
        for (i in line.indices) {
            val c = line[i]
            if (c == '$' && slashes % 2 == 0) {
                val next = line.getOrNull(i + 1)
                if (next == '$') return true
                if (open >= 0 && i - open > 1 && !line[i - 1].isWhitespace() && next?.isDigit() != true) return true
                open = if (next != null && !next.isWhitespace()) i else -1
            }
            slashes = if (c == '\\') slashes + 1 else 0
        }
        return false
    }

    private val horizontalRule = Regex("""^\s*(?:(?:-\s*){3,}|(?:\*\s*){3,}|(?:_\s*){3,}|\|?[:|\s-]+\|)\s*$""")
    private val blockMarker = Regex("""^\s*(?:#{1,6}\s+|[-+*]\s+|\d+[.)]\s+)(?:\[[ xX]\]\s+)?""")
    private val link = Regex("""!?\[([^\]]*)]\([^)]*\)|!?\[([^\]]+)]\[[^\]]*]""")
    private val referenceDefinition = Regex("""^\s*\[[^\]]+]:\s+\S+.*$""")
    private val html = Regex("""</?[A-Za-z][A-Za-z0-9-]*(?:\s[^<>]*)?\s*/?>|<!--.*?-->""")
    private val markdownMarker = Regex("""[*`~$]|(?<!\w)_+|_+(?!\w)""")
    private val whitespace = Regex("""\s+""")
    private val englishWord = Regex("""[A-Za-z]+(?:['’-][A-Za-z]+)*""")

    private fun plainText(line: String): String {
        if (horizontalRule.matches(line) || referenceDefinition.matches(line)) return ""
        return line.replace(blockMarker, "").replace(closingHashes, "")
            .replace(link) { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            .replace(firstUrl, "").replace(html, "").replace(markdownMarker, "")
            .replace("\\", "").replace('|', ' ').replace(whitespace, " ").trim()
    }

    private fun countWords(text: String): Int {
        var chinese = 0
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            val code = if (c.isHighSurrogate() && text.getOrNull(i)?.isLowSurrogate() == true) {
                0x10000 + ((c.code - 0xD800) shl 10) + (text[i++].code - 0xDC00)
            } else c.code
            if (code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF || code in 0xF900..0xFAFF ||
                code in 0x20000..0x2FA1F || code in 0x30000..0x323AF
            ) chinese++
        }
        return chinese + englishWord.findAll(text).count()
    }
}

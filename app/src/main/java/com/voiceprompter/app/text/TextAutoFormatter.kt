package com.voiceprompter.app.text

/**
 * 口播文案自动化修整引擎：
 * 1. 清理多余空白、Markdown 标记与零散符号
 * 2. 长句按中文语义标点 + 转折词 + 每行最大字数智能自动换行
 * 3. 在句末、转折处与长停顿处自动插入醒目的停顿符号，便于口播换气与抓节奏
 */
object TextAutoFormatter {

    enum class PauseStyle(val id: Int, val strongMarker: String, val lightMarker: String, val label: String) {
        BAR_TAG(0, "  ▍停顿", " / ", "▍停顿（醒目胶囊）"),
        DOUBLE_SLASH(1, "  //  ", " / ", "//（简洁双斜杠）"),
        PAUSE_ICON(2, "  ⏸  ", " · ", "⏸（暂停图标）");

        companion object {
            fun fromId(id: Int): PauseStyle = entries.firstOrNull { it.id == id } ?: BAR_TAG
        }
    }

    /** 所有可能插入的停顿标记集合，用于高亮渲染与语音对齐过滤 */
    val ALL_PAUSE_TOKENS = listOf("▍停顿", "//", "⏸", " / ", " · ")

    private val STRONG_END_PUNCT = setOf('。', '！', '？', '!', '?')
    private val CLAUSE_PUNCT = setOf('，', '；', '：', ',', ';', ':', '、')

    // 口播常见需要略微停顿、强调的转折/逻辑衔接词
    private val BREATH_PREFIX_WORDS = listOf(
        "但是", "不过", "其实", "所以", "因此", "因为", "而且", "并且", "然而",
        "重点是", "关键是", "记住", "注意", "比如", "例如", "换句话说",
        "第一", "第二", "第三", "第四", "最后", "总结一下"
    )

    /**
     * 先剥离历史修整生成的停顿标记，保证重复点击“智能修整”幂等不叠加。
     */
    fun stripPauseMarkers(input: String): String {
        var text = input
        val patterns = listOf(
            "\\s*▍停顿\\s*",
            "\\s*//\\s*",
            "\\s*⏸\\s*",
            "\\s+/\\s+",
            "\\s+·\\s+"
        )
        for (p in patterns) {
            text = text.replace(Regex(p), "")
        }
        return text
    }

    /**
     * 执行一键文本自动化修整。
     */
    fun format(
        rawInput: String,
        maxCharsPerLine: Int = 14,
        style: PauseStyle = PauseStyle.BAR_TAG,
        insertPauseMarkers: Boolean = true
    ): String {
        if (rawInput.isBlank()) return ""

        // 1. 清除旧停顿符与杂乱格式
        val cleaned = stripPauseMarkers(rawInput)
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .replace(Regex("^[#>*-]+\\s*", RegexOption.MULTILINE), "")
            .replace(Regex("[ \\t\\u3000]+"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()

        // 2. 按自然段逐段拆句并智能换行
        val paragraphs = cleaned.split(Regex("\\n+")).map { it.trim() }.filter { it.isNotEmpty() }
        val resultLines = mutableListOf<String>()

        for ((pIdx, paragraph) in paragraphs.withIndex()) {
            val sentences = splitIntoSentences(paragraph)
            for (sentence in sentences) {
                val wrapped = wrapLongSentence(sentence, maxCharsPerLine, style, insertPauseMarkers)
                resultLines.addAll(wrapped)
            }
            if (pIdx < paragraphs.lastIndex) {
                resultLines.add("") // 段落间留一空行，视觉呼吸感更强
            }
        }

        return resultLines.joinToString("\n").trim()
    }

    private fun splitIntoSentences(paragraph: String): List<String> {
        val list = mutableListOf<String>()
        val sb = StringBuilder()
        for (ch in paragraph) {
            sb.append(ch)
            if (ch in STRONG_END_PUNCT) {
                val s = sb.toString().trim()
                if (s.isNotEmpty()) list.add(s)
                sb.setLength(0)
            }
        }
        val tail = sb.toString().trim()
        if (tail.isNotEmpty()) list.add(tail)
        return list
    }

    private fun wrapLongSentence(
        sentence: String,
        maxCharsPerLine: Int,
        style: PauseStyle,
        insertPauseMarkers: Boolean
    ): List<String> {
        // 先按分句标点拆成小分句
        val clauses = mutableListOf<String>()
        val buf = StringBuilder()
        for (ch in sentence) {
            buf.append(ch)
            if (ch in CLAUSE_PUNCT) {
                clauses.add(buf.toString().trim())
                buf.setLength(0)
            }
        }
        if (buf.isNotEmpty()) clauses.add(buf.toString().trim())

        val lines = mutableListOf<String>()
        var currentLine = StringBuilder()

        for ((idx, rawClause) in clauses.withIndex()) {
            val isLastClause = idx == clauses.lastIndex
            val needsBreathBefore = BREATH_PREFIX_WORDS.any { rawClause.startsWith(it) }

            // 遇到逻辑转折词且当前行已有内容，强制换行并给上一行加轻停顿
            if (needsBreathBefore && currentLine.isNotEmpty()) {
                val prev = currentLine.toString().trimEnd()
                lines.add(if (insertPauseMarkers) "$prev${style.lightMarker}" else prev)
                currentLine = StringBuilder()
            }

            // 单个分句本身超过 maxCharsPerLine 时，做语义软切分
            val subChunks = if (effectiveLength(rawClause) > maxCharsPerLine) {
                hardSplitLongClause(rawClause, maxCharsPerLine)
            } else {
                listOf(rawClause)
            }

            for ((cIdx, chunk) in subChunks.withIndex()) {
                val isLastSub = cIdx == subChunks.lastIndex
                if (currentLine.isNotEmpty() && effectiveLength(currentLine.toString()) + effectiveLength(chunk) > maxCharsPerLine) {
                    val prev = currentLine.toString().trimEnd()
                    val endWithClausePunct = prev.isNotEmpty() && prev.last() in CLAUSE_PUNCT
                    lines.add(
                        if (insertPauseMarkers && endWithClausePunct) "$prev${style.lightMarker}"
                        else prev
                    )
                    currentLine = StringBuilder(chunk)
                } else {
                    currentLine.append(chunk)
                }

                // 长分句结尾且后面还有分句，给一个换气换行
                if (!isLastClause && isLastSub && effectiveLength(currentLine.toString()) >= (maxCharsPerLine * 0.72f).toInt()) {
                    val finished = currentLine.toString().trimEnd()
                    lines.add(if (insertPauseMarkers) "$finished${style.lightMarker}" else finished)
                    currentLine = StringBuilder()
                }
            }
        }

        if (currentLine.isNotEmpty()) {
            val lastLine = currentLine.toString().trimEnd()
            val endsWithStrong = lastLine.isNotEmpty() && lastLine.last() in STRONG_END_PUNCT
            lines.add(
                if (insertPauseMarkers && (endsWithStrong || lastLine.length >= 6)) {
                    "$lastLine${style.strongMarker}"
                } else {
                    lastLine
                }
            )
        }

        return lines
    }

    /**
     * 超长无标点分句智能切分：尽量避免把“的/了/和/在”等虚词留在行首，或把英文单词截断。
     */
    private fun hardSplitLongClause(clause: String, maxChars: Int): List<String> {
        val out = mutableListOf<String>()
        var start = 0
        val n = clause.length
        val avoidLineStart = setOf('的', '了', '着', '过', '呢', '吧', '啊', '吗', '，', '。', '！', '？', '、', '；')

        while (start < n) {
            var end = (start + maxChars).coerceAtMost(n)
            if (end < n) {
                if (clause[end] in avoidLineStart && end + 1 <= n) {
                    end += 1
                }
                var backtrack = 0
                while (end < n && end > start + 4 && clause[end - 1].isLetterOrDigit() && clause[end].isLetterOrDigit() && clause[end].code < 128 && backtrack < 5) {
                    end -= 1
                    backtrack += 1
                }
            }
            out.add(clause.substring(start, end))
            start = end
        }
        return out
    }

    private fun effectiveLength(text: String): Int {
        var weight = 0f
        for (ch in text) {
            weight += if (ch.code < 128) 0.55f else 1f
        }
        return weight.toInt().coerceAtLeast(1)
    }
}

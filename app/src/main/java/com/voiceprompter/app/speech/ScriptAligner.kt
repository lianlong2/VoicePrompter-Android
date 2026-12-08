package com.voiceprompter.app.speech

import com.voiceprompter.app.text.TextAutoFormatter

/**
 * 轻量滑动窗口口播文本对齐器：
 * - 自动过滤标点、空白与“▍停顿 / // / ⏸”等停顿标记
 * - 建立 纯净字符下标 -> 原文字符下标 的精确映射
 * - 支持容错匹配（吞字、口误、跳词、回读重念），输出原文高亮区间
 */
class ScriptAligner(val rawScript: String) {

    data class AlignResult(
        val rawReadEndIndex: Int,       // 已读完位置（用于变暗）
        val rawHighlightStart: Int,     // 当前句/短语高亮起点
        val rawHighlightEnd: Int        // 当前句/短语高亮终点
    )

    private val cleanChars = StringBuilder()
    private val cleanToRawIndex = ArrayList<Int>()
    private var currentCleanPos = 0

    init {
        buildIndex()
    }

    private fun buildIndex() {
        var i = 0
        val n = rawScript.length
        while (i < n) {
            var skippedToken = false
            for (token in TextAutoFormatter.ALL_PAUSE_TOKENS) {
                if (rawScript.startsWith(token, i)) {
                    i += token.length
                    skippedToken = true
                    break
                }
            }
            if (skippedToken) continue

            val ch = rawScript[i]
            if (isMatchableChar(ch)) {
                cleanChars.append(ch.lowercaseChar())
                cleanToRawIndex.add(i)
            }
            i++
        }
    }

    fun reset() {
        currentCleanPos = 0
    }

    /**
     * 传入流式 ASR 当前累计/最新识别文本，返回最新高亮区间。
     */
    fun align(recognizedText: String): AlignResult? {
        if (cleanChars.isEmpty() || recognizedText.isBlank()) return null

        val spoken = buildString {
            for (ch in recognizedText) {
                if (isMatchableChar(ch)) append(ch.lowercaseChar())
            }
        }
        if (spoken.length < 2) return null

        // 取最近说出的 3~7 个字作为锚点（口播流式识别尾部最实时）
        val anchorLen = spoken.length.coerceAtMost(7)
        val anchor = spoken.substring(spoken.length - anchorLen)

        // 滑动窗口：允许轻微回读（前 6 字），重点往后看 36 字
        val windowStart = (currentCleanPos - 6).coerceAtLeast(0)
        val windowEnd = (currentCleanPos + 36).coerceAtMost(cleanChars.length)
        if (windowStart >= windowEnd) return null

        var bestEndPos = -1
        var bestScore = 0f

        for (start in windowStart until windowEnd) {
            val scoreAndEnd = scoreWindow(anchor, start, windowEnd)
            val score = scoreAndEnd.first
            val endPos = scoreAndEnd.second
            val distancePenalty = kotlin.math.abs(start - currentCleanPos) * 0.012f
            val finalScore = score - distancePenalty
            if (finalScore > bestScore) {
                bestScore = finalScore
                bestEndPos = endPos
            }
        }

        val threshold = if (anchor.length <= 3) 0.60f else 0.50f
        if (bestEndPos >= 0 && bestScore >= threshold) {
            if (bestEndPos >= currentCleanPos || currentCleanPos - bestEndPos >= 4) {
                currentCleanPos = bestEndPos.coerceIn(0, cleanChars.length)
            }
            return buildAlignResult(currentCleanPos)
        }
        return null
    }

    private fun scoreWindow(anchor: String, start: Int, windowEnd: Int): Pair<Float, Int> {
        var aIdx = 0
        var cIdx = start
        var matched = 0
        var consecutiveBonus = 0f
        var lastMatchedC = -2
        val maxSpan = (start + anchor.length + 5).coerceAtMost(windowEnd)

        while (aIdx < anchor.length && cIdx < maxSpan) {
            val target = anchor[aIdx]
            var foundAt = -1
            val lookAheadLimit = (cIdx + 3).coerceAtMost(maxSpan)
            for (k in cIdx until lookAheadLimit) {
                if (cleanChars[k] == target) {
                    foundAt = k
                    break
                }
            }
            if (foundAt != -1) {
                matched++
                if (foundAt == lastMatchedC + 1) {
                    consecutiveBonus += 0.08f
                }
                lastMatchedC = foundAt
                cIdx = foundAt + 1
            }
            aIdx++
        }

        if (matched < 2) return 0f to -1
        val baseRatio = matched.toFloat() / anchor.length.toFloat()
        val endPos = (lastMatchedC + 1).coerceAtLeast(start)
        return (baseRatio + consecutiveBonus) to endPos
    }

    fun getCurrentResult(): AlignResult = buildAlignResult(currentCleanPos)

    private fun buildAlignResult(cleanPos: Int): AlignResult {
        if (cleanToRawIndex.isEmpty()) return AlignResult(0, 0, 0)

        val safePos = cleanPos.coerceIn(0, cleanToRawIndex.size)
        val rawReadEnd = if (safePos == 0) {
            0
        } else {
            (cleanToRawIndex[safePos - 1] + 1).coerceAtMost(rawScript.length)
        }

        val lineStart = rawScript.lastIndexOf('\n', (rawReadEnd - 1).coerceAtLeast(0))
            .let { if (it < 0) 0 else it + 1 }
        val lineEnd = rawScript.indexOf('\n', rawReadEnd)
            .let { if (it < 0) rawScript.length else it }

        return AlignResult(
            rawReadEndIndex = rawReadEnd,
            rawHighlightStart = lineStart.coerceAtMost(rawScript.length),
            rawHighlightEnd = lineEnd.coerceAtMost(rawScript.length)
        )
    }

    private fun isMatchableChar(ch: Char): Boolean {
        return ch.isLetterOrDigit() || ch in '\u4e00'..'\u9fff'
    }
}

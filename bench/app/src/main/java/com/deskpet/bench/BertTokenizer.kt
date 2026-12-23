package com.deskpet.bench

import java.io.File
import java.text.Normalizer

/**
 * BERT WordPiece 分词（对齐 HuggingFace BertTokenizer 基础流程），用于 bge-small-zh。
 * 仅实现评测所需：CJK 单字切分、标点切分、小写、去重音、贪心最长匹配、[CLS]/[SEP] 与截断。
 */
class BertTokenizer(vocabFile: File) {
    private val vocab = HashMap<String, Int>(32000)
    val clsId: Int
    val sepId: Int
    val unkId: Int

    init {
        vocabFile.readLines().forEachIndexed { i, line -> vocab[line.trim()] = i }
        clsId = vocab["[CLS]"] ?: 101
        sepId = vocab["[SEP]"] ?: 102
        unkId = vocab["[UNK]"] ?: 100
    }

    fun encode(text: String, maxLen: Int = 512): LongArray {
        val wp = wordPiece(basicTokenize(text))
        val n = minOf(wp.size, maxLen - 2)
        val ids = LongArray(n + 2)
        ids[0] = clsId.toLong()
        for (i in 0 until n) ids[i + 1] = (vocab[wp[i]] ?: unkId).toLong()
        ids[n + 1] = sepId.toLong()
        return ids
    }

    private fun basicTokenize(text: String): List<String> {
        val cleaned = StringBuilder()
        for (ch in text) {
            val cp = ch.code
            if (cp == 0 || cp == 0xFFFD) continue
            if (Character.isWhitespace(ch) || Character.isSpaceChar(ch)) {
                cleaned.append(' ')
            } else if (cp < 0x20 || cp == 0x7f || (cp in 0x80..0x9f)) {
                continue
            } else {
                cleaned.append(ch)
            }
        }
        val noAccent = Normalizer.normalize(cleaned.toString(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
        val lower = noAccent.lowercase()
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (ch in lower) {
            if (isChinese(ch)) {
                if (cur.isNotEmpty()) {
                    out.add(cur.toString()); cur.setLength(0)
                }
                out.add(ch.toString())
            } else if (isPunct(ch) || Character.isWhitespace(ch)) {
                if (cur.isNotEmpty()) {
                    out.add(cur.toString()); cur.setLength(0)
                }
                if (isPunct(ch)) out.add(ch.toString())
            } else {
                cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private fun wordPiece(tokens: List<String>): List<String> {
        val out = ArrayList<String>()
        for (tok in tokens) {
            if (tok.length > 100) {
                out.add("[UNK]"); continue
            }
            var start = 0
            val sub = ArrayList<String>()
            var bad = false
            while (start < tok.length) {
                var end = tok.length
                var cur: String? = null
                while (start < end) {
                    val piece = if (start > 0) "##" + tok.substring(start, end) else tok.substring(start, end)
                    if (vocab.containsKey(piece)) {
                        cur = piece; break
                    }
                    end--
                }
                if (cur == null) {
                    bad = true; break
                }
                sub.add(cur)
                start = end
            }
            if (bad) out.add("[UNK]") else out.addAll(sub)
        }
        return out
    }

    private fun isChinese(c: Char): Boolean {
        val cp = c.code
        return (cp in 0x4E00..0x9FFF) || (cp in 0x3400..0x4DBF) || (cp in 0x20000..0x2A6DF) ||
            (cp in 0x2A700..0x2B73F) || (cp in 0x2B740..0x2B81F) || (cp in 0x2B820..0x2CEAF) ||
            (cp in 0xF900..0xFAFF) || (cp in 0x2F800..0x2FA1F)
    }

    private fun isPunct(c: Char): Boolean {
        val cp = c.code
        return (cp in 33..47) || (cp in 58..64) || (cp in 91..96) || (cp in 123..126) ||
            (cp in 0x2000..0x206F) || (cp in 0x3000..0x303F) || (cp in 0xFF00..0xFF0F) ||
            (cp in 0xFF1A..0xFF20) || (cp in 0xFF3B..0xFF40) || (cp in 0xFF5B..0xFF65) ||
            (cp in 0xFE30..0xFE4F)
    }
}

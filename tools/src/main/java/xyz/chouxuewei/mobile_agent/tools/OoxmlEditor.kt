package xyz.chouxuewei.mobile_agent.tools

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import xyz.chouxuewei.mobile_agent.core.localizedText

/**
 * OOXML(docx/xlsx) 的纯 Kotlin 读写与手术式编辑——不碰 Android API，可 JVM 单测。
 *
 * 保真策略：只重写目标 XML 片段（docx 按 <w:p> 段落，xlsx 按 <c> 单元格），
 * 其余 zip 条目（图片、样式、主题）原样透传，最大限度保留原文件格式。
 * 段落修改保留 pPr 与首 run 的 rPr；xlsx 新值一律写 inlineStr，不动 sharedStrings。
 *
 * XML 定位经 [XmlSegments]：引号包裹的属性值、注释/CDATA/处理指令、
 * 同名元素嵌套（文本框内的 w:p）都按真实语法扫描，不再用正则近似。
 */
internal object XmlSegments {

    /** 原始标签切片：[start, endExclusive) 覆盖 `<name ...>` / `</name>` / `<name/>`。 */
    class Tag(
        val name: String,
        val end: Boolean,
        val selfClosing: Boolean,
        val start: Int,
        val endExclusive: Int,
    )

    /** 元素区间：start..end 覆盖完整元素；openEnd..closeStart 是内部内容（自闭合时为空）。 */
    class Element(val start: Int, val openEnd: Int, val closeStart: Int, val end: Int)

    /** 产出原始标签流；注释、CDATA、PI、DOCTYPE 直接跳过，裸 '<' 视为文本。 */
    fun tags(xml: String): Sequence<Tag> = sequence {
        var i = 0
        val n = xml.length
        while (i < n) {
            val open = xml.indexOf('<', i)
            if (open < 0) break
            val skipped = when {
                xml.startsWith("<!--", open) -> "-->"
                xml.startsWith("<![CDATA[", open) -> "]]>"
                xml.startsWith("<?", open) -> "?>"
                xml.startsWith("<!", open) -> ">"
                else -> null
            }
            if (skipped != null) {
                val close = xml.indexOf(skipped, open + 4)
                i = if (close < 0) n else close + skipped.length
                continue
            }
            var j = open + 1
            var isEnd = false
            if (j < n && xml[j] == '/') { isEnd = true; j++ }
            val nameStart = j
            while (j < n && !xml[j].isWhitespace() && xml[j] != '>' && xml[j] != '/') j++
            val name = xml.substring(nameStart, j)
            if (name.isEmpty()) { i = open + 1; continue }
            var quote: Char? = null
            while (j < n) {
                val c = xml[j]
                when {
                    quote != null -> if (c == quote) quote = null
                    c == '"' || c == '\'' -> quote = c
                    c == '>' -> break
                }
                j++
            }
            if (j >= n) break
            val selfClosing = !isEnd && xml.getOrNull(j - 1) == '/'
            yield(Tag(name, isEnd, selfClosing, open, j + 1))
            i = j + 1
        }
    }

    /** 最外层同名元素区间（含嵌套同名时的外层整体），按文档顺序返回。 */
    fun elements(xml: String, name: String): List<Element> {
        val out = ArrayList<Element>()
        val open = ArrayDeque<Pair<Int, Int>>()
        for (tag in tags(xml)) {
            if (tag.name != name) continue
            when {
                tag.end -> if (open.isNotEmpty()) {
                    val (start, openEnd) = open.removeLast()
                    if (open.isEmpty()) out += Element(start, openEnd, tag.start, tag.endExclusive)
                }
                tag.selfClosing -> out += Element(tag.start, tag.endExclusive, tag.endExclusive, tag.endExclusive)
                else -> open.addLast(tag.start to tag.endExclusive)
            }
        }
        return out
    }

    /** 标签原始文本内的属性表：顺序无关，属性值原样保留（需要反转义时由调用方处理）。 */
    fun attributes(tagText: String): Map<String, String> {
        val attrs = LinkedHashMap<String, String>()
        var i = tagText.indexOfFirst { it.isWhitespace() || it == '/' || it == '>' }
        if (i < 0) return attrs
        while (i < tagText.length) {
            while (i < tagText.length && (tagText[i].isWhitespace() || tagText[i] == '/')) i++
            if (i >= tagText.length || tagText[i] == '>') break
            val nameStart = i
            while (i < tagText.length && tagText[i] != '=' && !tagText[i].isWhitespace() &&
                tagText[i] != '>' && tagText[i] != '/') i++
            val name = tagText.substring(nameStart, i)
            while (i < tagText.length && tagText[i].isWhitespace()) i++
            if (i < tagText.length && tagText[i] == '=') {
                i++
                while (i < tagText.length && tagText[i].isWhitespace()) i++
                if (i < tagText.length && (tagText[i] == '"' || tagText[i] == '\'')) {
                    val q = tagText[i++]
                    val vStart = i
                    while (i < tagText.length && tagText[i] != q) i++
                    if (name.isNotEmpty()) attrs[name] = tagText.substring(vStart, i)
                    i++
                }
            } else if (name.isNotEmpty()) attrs[name] = ""
        }
        return attrs
    }
}

/** 超过上限时返回 null；调用方必须报错，不能拿截断的内容继续处理。 */
internal fun InputStream.readAtMost(limit: Long): ByteArray? {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16_384)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        if (output.size() + count > limit) return null
        output.write(buffer, 0, count)
    }
}

object OoxmlEditor {

    private const val MAX_COLUMNS = 16_384
    private const val MAX_ROWS = 1_048_576
    /** 稀疏表会按最大列补齐空格；上限避免一个远端单元格撑爆内存。 */
    private const val MAX_PARSED_CELLS = 4_000_000L
    /** 共享字符串可以被任意多个单元格引用，几百 KB 的文件也能展开成几 GB 文本。 */
    private const val MAX_PARSED_CHARS = 10_000_000L
    private const val MAX_SHEET_NAME = 31

    private val TAB = Regex("<w:tab\\s*/>")
    private val LINE_BREAK = Regex("<w:br\\s*/>|<w:cr\\s*/>")
    private val NON_CONTENT = Regex("<!--.*?-->|<\\?.*?\\?>", RegexOption.DOT_MATCHES_ALL)
    private val ENTITY = Regex("&(?:#([xX]?[0-9A-Fa-f]+)|(lt|gt|quot|apos|amp));")
    private val CELL_REF = Regex("([A-Z]{1,6})(\\d+)")
    private val NUMBER = Regex("-?(?:0|[1-9][0-9]{0,10})(?:\\.[0-9]+)?")
    private val SHEET_NAME_FORBIDDEN = Regex("[\\[\\]:*?/\\\\]")
    private val FULL_CALC = Regex("\\sfullCalcOnLoad=(?:\"[^\"]*\"|'[^']*')")
    /** calcPr 在 workbook 中的位置由规范固定，必须紧跟在这些元素之后。 */
    private val CALC_PREDECESSORS = setOf("sheets", "functionGroups", "externalReferences", "definedNames")
    /** 重写成纯文本后无法保留的段落内容。 */
    private val RICH_CONTENT = Regex(
        "<w:(?:drawing|pict|object|hyperlink|fldChar|fldSimple|footnoteReference|endnoteReference)\\b|<w:br [^>]*w:type=\"page\"",
    )

    // ---------- zip ----------

    /**
     * 压缩包里的大小字段可以缺失或造假，上限只能按实际解压出的字节计算。
     * 超限直接报错：静默跳过条目会让编辑后的文件丢失图片或工作表。
     */
    fun zipEntries(
        bytes: ByteArray,
        maxTotalBytes: Long = 64L * 1024 * 1024,
        needed: (String) -> Boolean = { true },
    ): Map<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        var remaining = maxTotalBytes
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory || !needed(entry.name)) continue
                val content = zip.readAtMost(remaining)
                    ?: error(localizedText("文档解压后超过 ${maxTotalBytes shr 20} MB，无法处理", "The document exceeds ${maxTotalBytes shr 20} MB when unpacked and cannot be processed."))
                remaining -= content.size
                entries[entry.name] = content
            }
        }
        return entries
    }

    private fun documentXml(bytes: ByteArray): String = String(
        zipEntries(bytes) { it == "word/document.xml" }["word/document.xml"] ?: error("DOCX 缺少 word/document.xml"),
        Charsets.UTF_8,
    )

    /** 只读取文本时不需要图片等媒体条目。 */
    private fun workbookParts(bytes: ByteArray) = zipEntries(bytes) { it.endsWith(".xml") || it.endsWith(".rels") }

    fun zipBytes(output: OutputStream, files: Map<String, ByteArray>) {
        ZipOutputStream(output).use { zip ->
            files.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
    }

    /** XML 1.0 不允许的控制字符没有合法写法，只能去掉；留下一个就会让 Office 拒绝打开整个文件。 */
    fun escapeXml(text: String): String = buildString(text.length + 16) {
        for (char in text) when {
            char == '&' -> append("&amp;")
            char == '<' -> append("&lt;")
            char == '>' -> append("&gt;")
            char == '"' -> append("&quot;")
            char == '\'' -> append("&apos;")
            char < ' ' && char != '\t' && char != '\n' && char != '\r' -> Unit
            char == '\uFFFE' || char == '\uFFFF' -> Unit
            else -> append(char)
        }
    }

    /** 必须一次扫描完成：先还原 &amp; 再处理数字实体，会把原文里的 "&#65;" 误解码成 "A"。 */
    fun unescapeXml(text: String): String = ENTITY.replace(text) { match ->
        val number = match.groupValues[1]
        when (match.groupValues[2]) {
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            "amp" -> "&"
            else -> {
                val code = if (number.startsWith("x", true)) number.drop(1).toIntOrNull(16) else number.toIntOrNull()
                code?.takeIf(Character::isValidCodePoint)?.let { String(Character.toChars(it)) }.orEmpty()
            }
        }
    }

    // ==================== DOCX ====================

    fun docxParagraphs(xml: String): List<String> =
        XmlSegments.elements(xml, "w:p").map { xml.substring(it.start, it.end) }

    fun docxParagraphText(paragraphXml: String): String = unescapeXml(
        paragraphXml
            .replace(TAB, "\t")
            .replace(LINE_BREAK, "\n")
            .stripXmlMarkup(),
    )

    fun extractDocxText(bytes: ByteArray): String {
        val xml = documentXml(bytes)
            .replace(TAB, "\t")
            .replace(LINE_BREAK, "\n")
            .replace("</w:p>", "\n")
        return unescapeXml(xml.stripXmlMarkup())
            .replace(Regex("\\n{3,}"), "\n\n").trim()
    }

    /** 剔除真实标签保留文本节点；扫描器跳过的注释、XML 声明整段丢弃，CDATA 解包保留内容。 */
    private fun String.stripXmlMarkup(): String {
        val sb = StringBuilder(length)
        var cursor = 0
        XmlSegments.tags(this).forEach { tag ->
            sb.append(this, cursor, tag.start)
            cursor = tag.endExclusive
        }
        sb.append(this, cursor, length)
        return sb.toString()
            .replace(NON_CONTENT, "")
            .replace("<![CDATA[", "")
            .replace("]]>", "")
    }

    /** 在首个 `</name>` 闭合标签前插入片段；标签缺失时原样返回。 */
    private fun String.insertBeforeClose(name: String, snippet: String): String {
        val tag = XmlSegments.tags(this).firstOrNull { it.name == name && it.end } ?: return this
        return substring(0, tag.start) + snippet + substring(tag.start)
    }

    data class DocxInspection(val totalParagraphs: Int, val paragraphs: List<ParagraphInfo>)
    data class ParagraphInfo(val index: Int, val preview: String)

    fun inspectDocx(bytes: ByteArray, maxListed: Int = 200): DocxInspection {
        val all = docxParagraphs(documentXml(bytes))
        val listed = all.mapIndexedNotNull { index, paragraphXml ->
            val text = docxParagraphText(paragraphXml).trim()
            if (text.isEmpty()) null else ParagraphInfo(index, text.take(80))
        }.take(maxListed)
        return DocxInspection(all.size, listed)
    }

    /** 保留 pPr 和首 run 的 rPr，重写段落正文为单 run 纯文本。 */
    private fun rewriteParagraph(paragraphXml: String, text: String): String {
        val openTag = XmlSegments.tags(paragraphXml).firstOrNull { !it.end } ?: return paragraphXml
        val openTagText = paragraphXml.substring(openTag.start, openTag.endExclusive)
        val runBody = "<w:r>${firstRunProperties(paragraphXml)}${runText(text)}</w:r>"
        if (openTag.selfClosing) {
            return openTagText.dropLast(2) + ">" + runBody + "</w:p>"
        }
        val closeStart = XmlSegments.tags(paragraphXml)
            .lastOrNull { it.end && it.name == "w:p" }?.start ?: paragraphXml.length
        val inner = paragraphXml.substring(openTag.endExclusive, closeStart)
        val pPr = extractOrEmpty(inner, "w:pPr")
        return "$openTagText$pPr$runBody</w:p>"
    }

    /** 只改命中的文本节点；整段重写会丢掉同段的图片、链接和局部格式。命中跨越多个节点时返回 null。 */
    private fun replaceWithinRuns(paragraphXml: String, find: String, replacement: String): String? {
        val sb = StringBuilder(paragraphXml.length + 64)
        var cursor = 0
        XmlSegments.elements(paragraphXml, "w:t").forEach { node ->
            val text = unescapeXml(paragraphXml.substring(node.openEnd, node.closeStart).stripXmlMarkup())
            if (find in text) {
                sb.append(paragraphXml, cursor, node.start).append(runText(text.replace(find, replacement)))
                cursor = node.end
            }
        }
        val edited = sb.append(paragraphXml, cursor, paragraphXml.length).toString()
        return edited.takeIf { docxParagraphText(it) == docxParagraphText(paragraphXml).replace(find, replacement) }
    }

    /** 单元格必须以段落结尾；它前面若还有别的段落，删掉后仍然合法。 */
    private fun isRequiredByCell(xml: String, paragraph: XmlSegments.Element): Boolean {
        val blocks = XmlSegments.tags(xml).filter { it.name == "w:p" || it.name == "w:tbl" || it.name == "w:tc" }
        val next = blocks.firstOrNull { it.start >= paragraph.end }
        val previous = blocks.takeWhile { it.start < paragraph.start }.lastOrNull()
        return next?.name == "w:tc" && next.end && previous?.name != "w:p"
    }

    private fun extractOrEmpty(xml: String, name: String): String =
        XmlSegments.elements(xml, name).firstOrNull()?.let { xml.substring(it.start, it.end) }.orEmpty()

    /** 必须从 run 内取：段落属性里也有同名的 w:rPr，它描述的是段落标记而不是正文。 */
    private fun firstRunProperties(paragraphXml: String): String =
        extractOrEmpty(extractOrEmpty(paragraphXml, "w:r"), "w:rPr")

    /** 换行和制表符在 w:t 里会被 Word 当作空白合并，必须写成对应元素，替换文本才不会丢掉原有分行。 */
    private fun runText(text: String): String {
        val open = "<w:t xml:space=\"preserve\">"
        val content = escapeXml(text.replace("\r\n", "\n"))
            .replace("\n", "</w:t><w:br/>$open")
            .replace("\t", "</w:t><w:tab/>$open")
        return "$open$content</w:t>"
    }

    private fun newParagraph(text: String, templateXml: String?): String {
        // 分节属性标记一节的结束，随样式复制到新段落会凭空多出一节。
        val pPr = templateXml?.let { extractOrEmpty(it, "w:pPr") }.orEmpty().let { properties ->
            val section = extractOrEmpty(properties, "w:sectPr")
            if (section.isEmpty()) properties else properties.replace(section, "")
        }
        val rPr = templateXml?.let(::firstRunProperties).orEmpty()
        return "<w:p>$pPr<w:r>$rPr${runText(text)}</w:r></w:p>"
    }

    /** 遍历 docx 段落并逐个变换；transform 返回 null 保留原样，"" 删除，否则替换。 */
    private fun transformDocxParagraphs(xml: String, transform: (index: Int, paragraphXml: String, text: String) -> String?): String {
        val sb = StringBuilder(xml.length + 256)
        var cursor = 0
        XmlSegments.elements(xml, "w:p").forEachIndexed { index, element ->
            val paragraphXml = xml.substring(element.start, element.end)
            val replacement = transform(index, paragraphXml, docxParagraphText(paragraphXml))
            if (replacement != null) {
                sb.append(xml, cursor, element.start)
                sb.append(replacement)
                cursor = element.end
            }
        }
        sb.append(xml, cursor, xml.length)
        return sb.toString()
    }

    data class EditOutcome(val bytes: ByteArray, val applied: Int, val warnings: List<String>)

    fun editDocx(bytes: ByteArray, ops: List<JsonObject>): EditOutcome {
        val entries = zipEntries(bytes).toMutableMap()
        var xml = String(entries["word/document.xml"] ?: error("DOCX 缺少 word/document.xml"), Charsets.UTF_8)
        val warnings = mutableListOf<String>()
        var applied = 0
        fun rewrite(index: Int, paragraphXml: String, text: String): String {
            if (RICH_CONTENT.containsMatchIn(paragraphXml)) {
                warnings += localizedText("第 $index 段已重写为纯文本，原有的图片、链接、脚注、分页或域没有保留", "Paragraph $index was rewritten as plain text; its images, links, notes, page breaks or fields were not kept")
            }
            return rewriteParagraph(paragraphXml, text)
        }
        ops.forEachIndexed { opIndex, op ->
            val kind = op["op"]?.jsonPrimitive?.contentOrNull
                ?: error("第 ${opIndex + 1} 个操作缺少 op")
            val paragraphCount = { docxParagraphs(xml).size }
            when (kind) {
                "set_paragraph" -> {
                    val index = requiredInt(op, "index")
                    require(index >= 0 && index < paragraphCount()) { "段落索引 $index 越界（共 ${paragraphCount()} 段）" }
                    val text = requiredString(op, "text")
                    xml = transformDocxParagraphs(xml) { i, px, _ -> if (i == index) rewrite(i, px, text) else null }
                    applied++
                }
                "delete_paragraph" -> {
                    val index = requiredInt(op, "index")
                    require(index >= 0 && index < paragraphCount()) { "段落索引 $index 越界（共 ${paragraphCount()} 段）" }
                    val target = XmlSegments.elements(xml, "w:p")[index]
                    // 带分节属性的段落还决定着一节的页面设置；它和单元格的末段都只能清空，不能删除。
                    val required = isRequiredByCell(xml, target)
                    val pPr = extractOrEmpty(xml.substring(target.start, target.end), "w:pPr")
                    val remainder = if (required || "<w:sectPr" in pPr) "<w:p>$pPr</w:p>" else ""
                    xml = xml.replaceRange(target.start, target.end, remainder)
                    applied++
                }
                "insert_paragraph" -> {
                    val after = requiredInt(op, "after_index")
                    require(after >= -1 && after < paragraphCount()) { "after_index $after 越界（共 ${paragraphCount()} 段，-1 表示插到最前）" }
                    val text = requiredString(op, "text")
                    xml = transformDocxParagraphs(xml) { i, px, _ -> if (i == after) px + newParagraph(text, px) else null }
                    if (after == -1) {
                        XmlSegments.tags(xml).firstOrNull { it.name == "w:body" && !it.end }?.let { tag ->
                            xml = xml.substring(0, tag.endExclusive) + newParagraph(text, null) + xml.substring(tag.endExclusive)
                        }
                    }
                    applied++
                }
                "append" -> {
                    val text = requiredString(op, "text")
                    val last = XmlSegments.elements(xml, "w:p").lastOrNull()
                    val para = newParagraph(text, last?.let { xml.substring(it.start, it.end) })
                    // 前面各节的 sectPr 嵌在段落属性里，插在那里会破坏结构；只有最后一段之后的才属于正文。
                    val bodyEnd = last?.end ?: 0
                    xml = XmlSegments.tags(xml).firstOrNull { it.name == "w:sectPr" && !it.end && it.start >= bodyEnd }?.let { sect ->
                        xml.substring(0, sect.start) + para + xml.substring(sect.start)
                    } ?: xml.insertBeforeClose("w:body", para)
                    applied++
                }
                "replace" -> {
                    val find = requiredString(op, "find")
                    require(find.isNotEmpty()) { localizedText("find 不能为空", "find must not be empty.") }
                    val repl = op["replace"]?.jsonPrimitive?.contentOrNull ?: ""
                    val all = op["all"]?.jsonPrimitive?.booleanOrNull ?: true
                    var hits = 0
                    xml = transformDocxParagraphs(xml) { i, px, text ->
                        if (text.contains(find) && (all || hits == 0)) {
                            hits++
                            applied++
                            replaceWithinRuns(px, find, repl) ?: rewrite(i, px, text.replace(find, repl))
                        } else null
                    }
                    if (hits == 0) warnings += "未找到文本「${find.take(40)}」，该替换被跳过"
                }
                else -> error("不支持的 docx 操作 $kind")
            }
        }
        entries["word/document.xml"] = xml.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        zipBytes(out, entries)
        return EditOutcome(out.toByteArray(), applied, warnings)
    }

    // ==================== XLSX ====================

    private fun String.extractXmlTag(tag: String): String? =
        XmlSegments.elements(this, tag).firstOrNull()?.let { substring(it.openEnd, it.closeStart) }

    private fun String.columnIndex(): Int {
        var value = 0
        for (ch in this) value = value * 26 + (ch - 'A' + 1)
        return value - 1
    }

    private fun columnName(index: Int): String {
        var value = index + 1
        var name = ""
        while (value > 0) { value--; name = ('A' + value % 26) + name; value /= 26 }
        return name
    }

    private fun cellRefParts(ref: String): Pair<Int, Int> {
        val match = CELL_REF.matchEntire(ref.trim().uppercase())
        val column = match?.groupValues?.get(1)?.columnIndex()
        val row = match?.groupValues?.get(2)?.toIntOrNull()
        require(column in 0 until MAX_COLUMNS && row in 1..MAX_ROWS) { "无效的单元格引用 $ref" }
        return column!! to row!! - 1
    }

    private fun sharedStrings(entries: Map<String, ByteArray>): List<String> =
        entries["xl/sharedStrings.xml"]?.let { raw ->
            val xml = String(raw, Charsets.UTF_8)
            XmlSegments.elements(xml, "si").map { si ->
                val inner = xml.substring(si.openEnd, si.closeStart)
                unescapeXml(XmlSegments.elements(inner, "t")
                    .joinToString("") { inner.substring(it.openEnd, it.closeStart) })
            }
        } ?: emptyList()

    /** sheet 名 → 文件路径：workbook.xml 的 r:id 经 workbook.xml.rels 解析；属性顺序无关。 */
    data class SheetRef(val name: String, val file: String, val rId: String)

    fun sheetMap(entries: Map<String, ByteArray>): List<SheetRef> {
        val workbook = entries["xl/workbook.xml"]?.let { String(it, Charsets.UTF_8) } ?: return emptyList()
        val rels = entries["xl/_rels/workbook.xml.rels"]?.let { String(it, Charsets.UTF_8) }.orEmpty()
        val relMap = XmlSegments.tags(rels)
            .filter { it.name == "Relationship" }
            .associate { tag ->
                val attrs = XmlSegments.attributes(rels.substring(tag.start, tag.endExclusive))
                (attrs["Id"].orEmpty()) to (attrs["Target"].orEmpty())
            }
        val declared = XmlSegments.tags(workbook)
            .filter { it.name == "sheet" }
            .map { tag ->
                val attrs = XmlSegments.attributes(workbook.substring(tag.start, tag.endExclusive))
                val rId = attrs["r:id"].orEmpty()
                val target = relMap[rId] ?: "worksheets/sheet${rId.removePrefix("rId")}.xml"
                // 以 "/" 开头是相对整个包的路径，openpyxl 等工具就这样写；否则相对 xl/。
                val file = if (target.startsWith("/")) target.drop(1) else "xl/$target"
                SheetRef(unescapeXml(attrs["name"].orEmpty()), file, rId)
            }.toList()
        if (declared.isNotEmpty()) return declared
        // 兜底：没有 workbook 声明时按文件名排序猜
        return entries.keys.filter { it.matches(Regex("xl/worksheets/sheet\\d+\\.xml")) }
            .sortedBy { it.removeSurrounding("xl/worksheets/sheet", ".xml").toIntOrNull() ?: 0 }
            .mapIndexed { i, f -> SheetRef("Sheet${i + 1}", f, "") }
    }

    /** 把一个 sheet xml 解析成行列表（每行 col 数对齐）。 */
    fun parseSheetRows(sheetXml: String, shared: List<String>): List<List<String>> =
        parseNumberedRows(sheetXml, shared).map { it.second }

    /** 全空的行不返回，因此附带从 1 开始的真实行号；按返回顺序数行会定位到错误的单元格。 */
    private fun parseNumberedRows(sheetXml: String, shared: List<String>): List<Pair<Int, List<String>>> {
        val rows = mutableListOf<Pair<Int, List<String>>>()
        var rowNumber = 0
        var parsedCells = 0L
        var parsedChars = 0L
        XmlSegments.elements(sheetXml, "row").forEach { row ->
            rowNumber = XmlSegments.attributes(sheetXml.substring(row.start, row.openEnd))["r"]?.toIntOrNull() ?: (rowNumber + 1)
            val rowInner = sheetXml.substring(row.openEnd, row.closeStart)
            val cells = mutableListOf<Pair<Int, String>>()
            var sequentialCol = 0
            XmlSegments.elements(rowInner, "c").forEach { cell ->
                val attrs = XmlSegments.attributes(rowInner.substring(cell.start, cell.openEnd))
                val body = rowInner.substring(cell.openEnd, cell.closeStart)
                val ref = attrs["r"]?.let { CELL_REF.find(it)?.groupValues?.get(1) }
                val col = ref?.columnIndex() ?: sequentialCol
                sequentialCol = col + 1
                if (body.isEmpty() || col !in 0 until MAX_COLUMNS) return@forEach
                val value = when (attrs["t"]) {
                    // 共享字符串读取时已经反转义过，再来一次会改掉原文里的 "&#65;"。
                    "s" -> body.extractXmlTag("v")?.toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                    "inlineStr" -> unescapeXml(body.extractXmlTag("t") ?: body.extractXmlTag("is")?.extractXmlTag("t").orEmpty())
                    else -> unescapeXml(body.extractXmlTag("v").orEmpty())
                }
                parsedChars += value.length
                cells += col to value
            }
            if (cells.isNotEmpty()) {
                val maxCol = cells.maxOf { it.first }
                parsedCells += maxCol + 1
                check(parsedCells <= MAX_PARSED_CELLS && parsedChars <= MAX_PARSED_CHARS) {
                    localizedText("工作表过大，无法读取", "The worksheet is too large to read.")
                }
                val rowValues = Array(maxCol + 1) { "" }
                cells.forEach { (col, v) -> rowValues[col] = v }
                rows += rowNumber to rowValues.asList()
            }
        }
        return rows
    }

    fun extractXlsxText(bytes: ByteArray): String {
        val entries = workbookParts(bytes)
        val shared = sharedStrings(entries)
        val sheets = sheetMap(entries).filter { entries.containsKey(it.file) }
        require(sheets.isNotEmpty()) { "XLSX 中没有工作表" }
        return buildString {
            sheets.forEachIndexed { index, sheet ->
                append(if (index == 0) "Sheet: ${sheet.name}\n" else "\nSheet: ${sheet.name}\n")
                parseSheetRows(String(entries.getValue(sheet.file), Charsets.UTF_8), shared)
                    .forEach { row -> append(row.joinToString("\t").trimEnd()).append('\n') }
                check(length <= MAX_PARSED_CHARS) { localizedText("工作簿过大，无法读取", "The workbook is too large to read.") }
            }
        }.trimEnd()
    }

    data class XlsxInspection(val sheets: List<SheetInfo>)
    data class SheetInfo(
        val name: String,
        val file: String,
        val rowCount: Int,
        val colCount: Int,
        val previewRows: List<String>,
        val previewRowNumbers: List<Int> = emptyList(),
    )

    fun inspectXlsx(bytes: ByteArray, previewCount: Int = 15): XlsxInspection {
        val entries = workbookParts(bytes)
        val shared = sharedStrings(entries)
        val sheets = sheetMap(entries).filter { entries.containsKey(it.file) }
        require(sheets.isNotEmpty()) { "XLSX 中没有工作表" }
        return XlsxInspection(sheets.map { sheet ->
            val rows = parseNumberedRows(String(entries.getValue(sheet.file), Charsets.UTF_8), shared)
            SheetInfo(
                name = sheet.name,
                file = sheet.file,
                rowCount = rows.size,
                colCount = rows.maxOfOrNull { it.second.size } ?: 0,
                previewRows = rows.take(previewCount).map { it.second.joinToString("\t").trimEnd() },
                previewRowNumbers = rows.take(previewCount).map { it.first },
            )
        })
    }

    private fun resolveSheet(op: JsonObject, entries: Map<String, ByteArray>): SheetRef {
        val sheets = sheetMap(entries)
        val name = op["sheet"]?.jsonPrimitive?.contentOrNull
        if (name == null) return sheets.firstOrNull() ?: error("工作簿没有工作表")
        // 名称优先于序号：按年份或月份命名的“2024”不能当成第 2024 张。
        return sheets.firstOrNull { it.name.equals(name, true) }
            // 同一批操作里刚插入的工作表可能因名称不合法而改过名
            ?: sheets.firstOrNull { it.name.equals(validSheetName(name), true) }
            ?: name.toIntOrNull()?.let { sheets.getOrNull(it - 1) }
            ?: error("找不到工作表「$name」，现有：${sheets.joinToString { it.name }}")
    }

    /**
     * 数字必须按数值写入，存成文本会被 SUM 等公式忽略。
     * 编号、条码、卡号仍存文本：前导零会丢，整数超过 11 位显示成科学计数，有效数字超过 15 位会失真。
     */
    private fun cellXml(ref: String, value: String, style: String? = null): String {
        val open = "<c r=\"$ref\"${style?.let { " s=\"$it\"" }.orEmpty()}"
        return if (NUMBER.matches(value) && value.count(Char::isDigit) <= 15) "$open><v>$value</v></c>"
        else """$open t="inlineStr"><is><t xml:space="preserve">${escapeXml(value)}</t></is></c>"""
    }

    /** 共享公式只在起点单元格存有原文；返回引用了起点、但起点已经不在的公式组。 */
    private fun orphanedFormulas(sheetXml: String): Set<String> {
        val (origins, users) = XmlSegments.tags(sheetXml).filter { it.name == "f" && !it.end }
            .map { XmlSegments.attributes(sheetXml.substring(it.start, it.endExclusive)) }
            .filter { it["t"] == "shared" }.partition { "ref" in it }
        return users.mapNotNull { it["si"] }.toSet() - origins.mapNotNull { it["si"] }.toSet()
    }

    private fun String.removeElements(name: String, matches: (Map<String, String>) -> Boolean): String =
        XmlSegments.elements(this, name)
            .filter { matches(XmlSegments.attributes(substring(it.start, it.openEnd))) }
            .asReversed().fold(this) { xml, element -> xml.removeRange(element.start, element.end) }

    /**
     * 单元格改动后，公式的缓存结果已经过期；calcChain 还可能指向被覆盖的公式，Excel 会因此提示文件损坏。
     * calcChain 可以由 Excel 重建，删除是安全的。返回工作簿里是否还有公式。
     */
    private fun invalidateFormulas(entries: MutableMap<String, ByteArray>): Boolean {
        fun update(name: String, change: (String) -> String) {
            entries[name]?.let { entries[name] = change(String(it, Charsets.UTF_8)).toByteArray(Charsets.UTF_8) }
        }
        if (entries.remove("xl/calcChain.xml") != null) {
            update("[Content_Types].xml") { xml -> xml.removeElements("Override") { it["PartName"] == "/xl/calcChain.xml" } }
            update("xl/_rels/workbook.xml.rels") { xml ->
                xml.removeElements("Relationship") { it["Target"].orEmpty().endsWith("calcChain.xml") }
            }
        }
        val hasFormula = entries.any { (name, content) ->
            name.startsWith("xl/worksheets/") && name.endsWith(".xml") &&
                XmlSegments.tags(String(content, Charsets.UTF_8)).any { it.name == "f" }
        }
        if (hasFormula) update("xl/workbook.xml") { xml ->
            val tags = XmlSegments.tags(xml)
            val existing = tags.firstOrNull { it.name == "calcPr" && !it.end }
            if (existing != null) {
                val rest = xml.substring(existing.start, existing.endExclusive).removePrefix("<calcPr").replace(FULL_CALC, "")
                xml.replaceRange(existing.start, existing.endExclusive, "<calcPr fullCalcOnLoad=\"1\"$rest")
            } else {
                val anchor = tags.lastOrNull { it.name in CALC_PREDECESSORS && (it.end || it.selfClosing) }?.endExclusive
                if (anchor == null) xml else xml.replaceRange(anchor, anchor, "<calcPr fullCalcOnLoad=\"1\"/>")
            }
        }
        return hasFormula
    }

    /** Excel 不接受含这些字符、首尾带单引号或超过 31 个字符的名称，打开时会提示文件损坏。 */
    private fun validSheetName(raw: String): String =
        raw.replace(SHEET_NAME_FORBIDDEN, "_").take(MAX_SHEET_NAME).trim(' ', '\'')

    /** 写单元格：命中就替换（含公式时告警），未命中按列序插入；行不存在则按行序插入新行。 */
    private fun setCell(sheetXml: String, col: Int, row: Int, value: String): Pair<String, String?> {
        val rowNum = row + 1
        val ref = "${columnName(col)}$rowNum"
        var warning: String? = null
        var xml = sheetXml
        fun rowAttr(element: XmlSegments.Element, name: String): String? =
            XmlSegments.attributes(xml.substring(element.start, element.openEnd))[name]
        val rowElement = XmlSegments.elements(xml, "row")
            .firstOrNull { rowAttr(it, "r")?.toIntOrNull() == rowNum }
        if (rowElement != null) {
            var rowInner = xml.substring(rowElement.openEnd, rowElement.closeStart)
            fun cellAttr(element: XmlSegments.Element, name: String): String? =
                XmlSegments.attributes(rowInner.substring(element.start, element.openEnd))[name]
            val cellElement = XmlSegments.elements(rowInner, "c")
                .firstOrNull { cellAttr(it, "r") == ref }
            if (cellElement != null) {
                val previous = rowInner.substring(cellElement.start, cellElement.end)
                if (previous.contains("<f>") || previous.contains("<f ")) {
                    warning = "单元格 $ref 原有公式已被覆盖为静态值"
                }
                // 样式索引决定边框、底色和对齐；只换内容，不丢格式。
                rowInner = rowInner.substring(0, cellElement.start) + cellXml(ref, value, cellAttr(cellElement, "s")) + rowInner.substring(cellElement.end)
            } else {
                // 按列序插入
                val insertAt = XmlSegments.elements(rowInner, "c").firstOrNull { element ->
                    cellAttr(element, "r")?.let { CELL_REF.find(it) }?.let { it.groupValues[1].columnIndex() > col } == true
                }?.start ?: rowInner.length
                rowInner = rowInner.substring(0, insertAt) + cellXml(ref, value) + rowInner.substring(insertAt)
            }
            // 只设了行高的空行是自闭合标签，必须先展开，否则单元格会落到行外面。
            val rowOpen = xml.substring(rowElement.start, rowElement.openEnd)
            xml = xml.replaceRange(
                rowElement.start, rowElement.end,
                (if (rowOpen.endsWith("/>")) rowOpen.dropLast(2) + ">" else rowOpen) + rowInner + "</row>",
            )
        } else {
            // 插入新行（按行号排序进 sheetData）
            val newRow = "<row r=\"$rowNum\">${cellXml(ref, value)}</row>"
            val selfClosed = XmlSegments.tags(xml).firstOrNull { it.name == "sheetData" && it.selfClosing }
            xml = if (selfClosed != null) {
                xml.substring(0, selfClosed.start) + "<sheetData>$newRow</sheetData>" + xml.substring(selfClosed.endExclusive)
            } else {
                val insertPos = XmlSegments.elements(xml, "row").firstOrNull {
                    (rowAttr(it, "r")?.toIntOrNull() ?: 0) > rowNum
                }?.start
                    ?: XmlSegments.tags(xml).firstOrNull { it.name == "sheetData" && it.end }?.start
                    ?: error("sheet 缺少 sheetData")
                xml.substring(0, insertPos) + newRow + xml.substring(insertPos)
            }
        }
        return xml to warning
    }

    fun editXlsx(bytes: ByteArray, ops: List<JsonObject>): EditOutcome {
        val entries = zipEntries(bytes).toMutableMap()
        val warnings = mutableListOf<String>()
        var applied = 0
        /** 改动过的工作表 → 原文件里本来就缺起点的公式组。 */
        val originalOrphans = mutableMapOf<String, Set<String>>()
        ops.forEachIndexed { opIndex, op ->
            val kind = op["op"]?.jsonPrimitive?.contentOrNull ?: error("第 ${opIndex + 1} 个操作缺少 op")
            when (kind) {
                "set_cell", "append_row", "clear_range" -> {
                    val sheet = resolveSheet(op, entries)
                    var xml = String(entries[sheet.file] ?: error("缺少 ${sheet.file}"), Charsets.UTF_8)
                    originalOrphans.getOrPut(sheet.file) { orphanedFormulas(xml) }
                    when (kind) {
                        "set_cell" -> {
                            val (col, row) = cellRefParts(requiredString(op, "cell"))
                            val (newXml, w) = setCell(xml, col, row, requiredString(op, "value"))
                            xml = newXml
                            w?.let { warnings += "[${sheet.name}] $it" }
                        }
                        "append_row" -> {
                            val values = op["values"]?.jsonArray?.map { it.jsonPrimitive.contentOrNull ?: "" }
                                ?: error("append_row 缺少 values 数组")
                            val next = XmlSegments.elements(xml, "row")
                                .mapNotNull {
                                    XmlSegments.attributes(xml.substring(it.start, it.openEnd))["r"]?.toIntOrNull()
                                }.maxOrNull()?.plus(1) ?: 1
                            val cellsXml = values.mapIndexed { ci, v -> cellXml("${columnName(ci)}$next", v) }.joinToString("")
                            val newRow = "<row r=\"$next\">$cellsXml</row>"
                            val selfClosed = XmlSegments.tags(xml).firstOrNull { it.name == "sheetData" && it.selfClosing }
                            xml = if (selfClosed != null) {
                                xml.substring(0, selfClosed.start) + "<sheetData>$newRow</sheetData>" + xml.substring(selfClosed.endExclusive)
                            } else {
                                XmlSegments.tags(xml).firstOrNull { it.name == "sheetData" && it.end }?.let { end ->
                                    xml.substring(0, end.start) + newRow + xml.substring(end.start)
                                } ?: error("sheet 缺少 sheetData")
                            }
                        }
                        "clear_range" -> {
                            val parts = requiredString(op, "range").split(":")
                            require(parts.size == 2) { "range 需要形如 A1:C5" }
                            val (c1, r1) = cellRefParts(parts[0]); val (c2, r2) = cellRefParts(parts[1])
                            val (loC, hiC) = minOf(c1, c2) to maxOf(c1, c2)
                            val (loR, hiR) = minOf(r1, r2) to maxOf(r1, r2)
                            val spans = XmlSegments.elements(xml, "c").filter { element ->
                                val ref = XmlSegments.attributes(xml.substring(element.start, element.openEnd))["r"]
                                ref?.let { CELL_REF.find(it) }?.let { m ->
                                    m.groupValues[1].columnIndex() in loC..hiC &&
                                        (m.groupValues[2].toIntOrNull() ?: 0) - 1 in loR..hiR
                                } == true
                            }
                            xml = spans.sortedByDescending { it.start }
                                .fold(xml) { acc, el -> acc.removeRange(el.start, el.end) }
                            warnings += "[${sheet.name}] 已清空 ${parts[0]}:${parts[1]} 共 ${spans.size} 个单元格"
                        }
                    }
                    entries[sheet.file] = xml.toByteArray(Charsets.UTF_8)
                    applied++
                }
                "insert_sheet" -> {
                    val name = validSheetName(requiredString(op, "name"))
                    require(name.isNotEmpty()) { localizedText("工作表名称不能为空", "The sheet name must not be empty.") }
                    if (name != op["name"]?.jsonPrimitive?.contentOrNull) {
                        warnings += localizedText("工作表名称含 Excel 不允许的内容，已改为「$name」", "The sheet name is not valid in Excel and was changed to \"$name\"")
                    }
                    val sheets = sheetMap(entries)
                    require(sheets.none { it.name.equals(name, true) }) { "工作表「$name」已存在" }
                    val nextFileNum = entries.keys.mapNotNull {
                        Regex("xl/worksheets/sheet(\\d+)\\.xml").find(it)?.groupValues?.get(1)?.toIntOrNull()
                    }.let { (it.maxOrNull() ?: 0) + 1 }
                    val nextRId = entries["xl/_rels/workbook.xml.rels"]?.let { String(it, Charsets.UTF_8) }?.let { rels ->
                        (Regex("rId(\\d+)").findAll(rels).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0) + 1
                    } ?: 1
                    entries["xl/worksheets/sheet$nextFileNum.xml"] =
                        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData/></worksheet>"""
                            .toByteArray(Charsets.UTF_8)
                    val workbook = String(entries.getValue("xl/workbook.xml"), Charsets.UTF_8)
                    // 删除过工作表的文件里编号不连续，按张数推算会与现有工作表重复。
                    val nextSheetId = (XmlSegments.tags(workbook).filter { it.name == "sheet" }.mapNotNull {
                        XmlSegments.attributes(workbook.substring(it.start, it.endExclusive))["sheetId"]?.toIntOrNull()
                    }.maxOrNull() ?: 0) + 1
                    // openpyxl 等工具不在根元素声明 r 前缀，新元素必须自带声明，否则整个文件打不开。
                    entries["xl/workbook.xml"] = workbook
                        .insertBeforeClose("sheets", """<sheet xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" name="${escapeXml(name)}" sheetId="$nextSheetId" r:id="rId$nextRId"/>""")
                        .toByteArray(Charsets.UTF_8)
                    entries["xl/_rels/workbook.xml.rels"]?.let {
                        entries["xl/_rels/workbook.xml.rels"] = String(it, Charsets.UTF_8)
                            .insertBeforeClose("Relationships", """<Relationship Id="rId$nextRId" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet$nextFileNum.xml"/>""")
                            .toByteArray(Charsets.UTF_8)
                    }
                    entries["[Content_Types].xml"]?.let {
                        entries["[Content_Types].xml"] = String(it, Charsets.UTF_8)
                            .insertBeforeClose("Types", """<Override PartName="/xl/worksheets/sheet$nextFileNum.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
                            .toByteArray(Charsets.UTF_8)
                    }
                    applied++
                }
                else -> error("不支持的 xlsx 操作 $kind")
            }
        }
        // 必须等全部操作完成再检查：逐格改写整列公式时，中途必然有单元格暂时失去起点。
        originalOrphans.forEach { (file, before) ->
            require((orphanedFormulas(String(entries.getValue(file), Charsets.UTF_8)) - before).isEmpty()) {
                localizedText(
                    "这些操作覆盖了一组共享公式的起点，同组其余单元格会失去公式；请在同一次编辑里把整组单元格一起改写或清空",
                    "These operations overwrite the origin of a shared formula and would break the other cells in its group. Rewrite or clear the whole group in the same edit.",
                )
            }
        }
        if (originalOrphans.isNotEmpty() && invalidateFormulas(entries)) {
            warnings += localizedText("公式结果会在 Excel 打开文件时重新计算，其他软件可能需要手动重算；在此之前读到的仍是旧值", "Formula results are recalculated when the file is opened in Excel; other apps may need a manual recalculation. Until then the previous values are read")
        }
        val out = ByteArrayOutputStream()
        zipBytes(out, entries)
        return EditOutcome(out.toByteArray(), applied, warnings)
    }

    // ---------- 生成（供 document_write 复用） ----------

    fun writeDocx(content: String, output: OutputStream) {
        val paragraphs = content.split(Regex("\\r\\n|\\n")).joinToString("") { line ->
            "<w:p><w:r><w:t xml:space=\"preserve\">${escapeXml(line)}</w:t></w:r></w:p>"
        }
        zipBytes(output, mapOf(
            "[Content_Types].xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
            "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
            "word/document.xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$paragraphs</w:body></w:document>""",
        ).mapValues { it.value.toByteArray(Charsets.UTF_8) })
    }

    fun writeXlsx(content: String, output: OutputStream) {
        val sheets = mutableListOf<Pair<String, List<List<String>>>>()
        var currentName = "Sheet1"
        var currentRows = mutableListOf<List<String>>()
        var headerSeen = false
        content.split(Regex("\\r\\n|\\n")).forEach { line ->
            val header = Regex("^Sheet:\\s*(.+)$").find(line)
            if (header != null) {
                // 首个 Sheet 头之前若无内容，默认 Sheet1 不落盘，避免幽灵空表
                if (currentRows.isNotEmpty() || headerSeen) sheets += currentName to currentRows
                headerSeen = true
                val name = validSheetName(header.groupValues[1].trim()).ifBlank { "Sheet${sheets.size + 1}" }
                // 重名（不区分大小写）的工作簿无法打开。
                currentName = generateSequence(1) { it + 1 }
                    .map { n -> if (n == 1) name else " ($n)".let { name.take(MAX_SHEET_NAME - it.length) + it } }
                    .first { candidate -> sheets.none { it.first.equals(candidate, true) } }
                currentRows = mutableListOf()
            } else currentRows += line.split('\t').flatMap { it.split('|') }
        }
        sheets += currentName to currentRows
        val files = mutableMapOf(
            "[Content_Types].xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>${sheets.indices.joinToString("") { """<Override PartName="/xl/worksheets/sheet${it + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" }}</Types>""",
            "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
            "xl/_rels/workbook.xml.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${sheets.indices.joinToString("") { """<Relationship Id="rId${it + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${it + 1}.xml"/>""" }}</Relationships>""",
            "xl/workbook.xml" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>${sheets.mapIndexed { i, (name, _) -> """<sheet name="${escapeXml(name)}" sheetId="${i + 1}" r:id="rId${i + 1}"/>""" }.joinToString("")}</sheets></workbook>""",
        )
        sheets.forEachIndexed { si, (_, rows) ->
            val rowsXml = rows.mapIndexed { ri, cells ->
                val cellsXml = cells.mapIndexed { ci, value ->
                    cellXml("${columnName(ci)}${ri + 1}", value)
                }.joinToString("")
                """<row r="${ri + 1}">$cellsXml</row>"""
            }.joinToString("")
            files["xl/worksheets/sheet${si + 1}.xml"] =
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>$rowsXml</sheetData></worksheet>"""
        }
        zipBytes(output, files.mapValues { it.value.toByteArray(Charsets.UTF_8) })
    }

    // ---------- 参数工具 ----------

    private fun requiredString(op: JsonObject, name: String): String =
        op[name]?.jsonPrimitive?.contentOrNull ?: error("缺少参数 $name")

    private fun requiredInt(op: JsonObject, name: String): Int =
        op[name]?.jsonPrimitive?.intOrNull ?: error("缺少整数参数 $name")
}

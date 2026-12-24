package xyz.chouxuewei.mobile_agent.tools

import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertThrows

class OoxmlEditorTest {

    private fun ops(json: String): List<JsonObject> =
        Json.parseToJsonElement("""{"ops":$json}""").jsonObject["ops"]!!
            .let { it as kotlinx.serialization.json.JsonArray }
            .map { it.jsonObject }

    private fun docx(vararg paragraphs: String): ByteArray {
        val body = paragraphs.joinToString("") { p ->
            "<w:p><w:r><w:t xml:space=\"preserve\">$p</w:t></w:r></w:p>"
        }
        val out = ByteArrayOutputStream()
        OoxmlEditor.writeDocx(body.split("\n").joinToString("\n"), out) // 占位不用
        // 直接构造最小 docx，保证可控 run 结构
        val xml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$body</w:body></w:document>"""
        val files = mapOf(
            "[Content_Types].xml" to """<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
            "_rels/.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
            "word/document.xml" to xml,
        ).mapValues { it.value.toByteArray(Charsets.UTF_8) }
        val output = ByteArrayOutputStream()
        OoxmlEditor.zipBytes(output, files)
        return output.toByteArray()
    }

    private fun docxWithRuns(vararg runs: String): ByteArray {
        val body = "<w:p>" + runs.joinToString("") { "<w:r><w:t xml:space=\"preserve\">$it</w:t></w:r>" } + "</w:p>"
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$body</w:body></w:document>"""
        val out = ByteArrayOutputStream()
        OoxmlEditor.zipBytes(out, mapOf("word/document.xml" to xml.toByteArray(Charsets.UTF_8)))
        return out.toByteArray()
    }

    @Test
    fun `docx write and read back`() {
        val out = ByteArrayOutputStream()
        OoxmlEditor.writeDocx("第一行\n第二行\n", out)
        val text = OoxmlEditor.extractDocxText(out.toByteArray())
        assertTrue(text.contains("第一行"))
        assertTrue(text.contains("第二行"))
    }

    @Test
    fun `docx set_paragraph replaces text`() {
        val edited = OoxmlEditor.editDocx(docx("原始内容", "保持不动"), ops("""[{"op":"set_paragraph","index":0,"text":"新内容"}]"""))
        assertEquals(1, edited.applied)
        val text = OoxmlEditor.extractDocxText(edited.bytes)
        assertTrue(text.contains("新内容"))
        assertFalse(text.contains("原始内容"))
        assertTrue(text.contains("保持不动"))
    }

    @Test
    fun `docx replace works across runs`() {
        // "换我" 被拆到两个 run 里，段落级 replace 仍要命中
        val edited = OoxmlEditor.editDocx(docxWithRuns("请把这段", "换我", "掉"), ops("""[{"op":"replace","find":"换我","replace":"改"}]"""))
        assertEquals(1, edited.applied)
        val text = OoxmlEditor.extractDocxText(edited.bytes)
        assertTrue(text.contains("请把这段改掉"))
    }

    @Test
    fun `docx replace missing text warns and does not apply`() {
        val outcome = OoxmlEditor.editDocx(docx("abc"), ops("""[{"op":"replace","find":"zzz","replace":"x"}]"""))
        assertEquals(0, outcome.applied)
        assertTrue(outcome.warnings.isNotEmpty())
    }

    @Test
    fun `docx insert and append`() {
        val edited = OoxmlEditor.editDocx(docx("A", "B"), ops("""
            [{"op":"insert_paragraph","after_index":0,"text":"插入"},
             {"op":"append","text":"尾部"}]
        """))
        assertEquals(2, edited.applied)
        val text = OoxmlEditor.extractDocxText(edited.bytes)
        val order = listOf("A", "插入", "B", "尾部").map { text.indexOf(it) }
        assertEquals(order.sorted(), order)
    }

    @Test
    fun `docx inspect lists non-empty paragraphs`() {
        val info = OoxmlEditor.inspectDocx(docx("第一段", "第二段"))
        assertEquals(2, info.totalParagraphs)
        assertEquals(2, info.paragraphs.size)
        assertTrue(info.paragraphs[0].preview.contains("第一段"))
    }

    private fun xlsxShared(): ByteArray {
        // 带 sharedStrings 的 xlsx：A1=Hello(shared), B1=5
        val out = ByteArrayOutputStream()
        OoxmlEditor.zipBytes(out, mapOf(
            "xl/sharedStrings.xml" to """<?xml version="1.0"?><sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><si><t>Hello</t></si></sst>""".toByteArray(),
            "xl/workbook.xml" to """<?xml version="1.0"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="数据" sheetId="1" r:id="rId1"/></sheets></workbook>""".toByteArray(),
            "xl/_rels/workbook.xml.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""".toByteArray(),
            "xl/worksheets/sheet1.xml" to """<?xml version="1.0"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1"><v>5</v></c></row></sheetData></worksheet>""".toByteArray(),
        ))
        return out.toByteArray()
    }

    @Test
    fun `xlsx read shared strings`() {
        val text = OoxmlEditor.extractXlsxText(xlsxShared())
        assertTrue(text.contains("Hello"))
        assertTrue(text.contains("5"))
    }

    @Test
    fun `xlsx set_cell writes inline string and preserves sharedStrings`() {
        val before = OoxmlEditor.zipEntries(xlsxShared())["xl/sharedStrings.xml"]!!
        val edited = OoxmlEditor.editXlsx(xlsxShared(), ops("""[{"op":"set_cell","cell":"C2","value":"新值"}]"""))
        assertEquals(1, edited.applied)
        val entries = OoxmlEditor.zipEntries(edited.bytes)
        // sharedStrings 原样不动
        assertTrue(entries["xl/sharedStrings.xml"]!!.contentEquals(before))
        val text = OoxmlEditor.extractXlsxText(edited.bytes)
        assertTrue(text.contains("新值"))
        assertTrue(text.contains("Hello"))
    }

    @Test
    fun `xlsx set_cell overwrites existing`() {
        val edited = OoxmlEditor.editXlsx(xlsxShared(), ops("""[{"op":"set_cell","cell":"A1","value":"替换"}]"""))
        val text = OoxmlEditor.extractXlsxText(edited.bytes)
        assertTrue(text.contains("替换"))
        assertFalse(text.contains("Hello"))
    }

    @Test
    fun `xlsx append_row`() {
        val edited = OoxmlEditor.editXlsx(xlsxShared(), ops("""[{"op":"append_row","values":["r2c1","r2c2"]}]"""))
        val text = OoxmlEditor.extractXlsxText(edited.bytes)
        assertTrue(text.contains("r2c1"))
        assertTrue(text.indexOf("r2c1") > text.indexOf("Hello"))
    }

    @Test
    fun `xlsx insert_sheet creates new sheet`() {
        val edited = OoxmlEditor.editXlsx(xlsxShared(), ops("""[{"op":"insert_sheet","name":"新表"}]"""))
        val info = OoxmlEditor.inspectXlsx(edited.bytes)
        assertEquals(2, info.sheets.size)
        assertTrue(info.sheets.any { it.name == "新表" })
    }

    @Test
    fun `xlsx clear_range removes cells`() {
        val edited = OoxmlEditor.editXlsx(xlsxShared(), ops("""[{"op":"clear_range","range":"A1:B1"}]"""))
        val text = OoxmlEditor.extractXlsxText(edited.bytes)
        assertFalse(text.contains("Hello"))
    }

    @Test
    fun `xlsx inspect reports sheet stats`() {
        val info = OoxmlEditor.inspectXlsx(xlsxShared())
        assertEquals(1, info.sheets.size)
        assertEquals("数据", info.sheets[0].name)
        assertEquals(1, info.sheets[0].rowCount)
        assertTrue(info.sheets[0].previewRows.isNotEmpty())
    }

    @Test
    fun `xlsx write and read back multiple sheets`() {
        val out = ByteArrayOutputStream()
        OoxmlEditor.writeXlsx("Sheet: 甲\n1\t2\nSheet: 乙\nx\ty", out)
        val info = OoxmlEditor.inspectXlsx(out.toByteArray())
        assertEquals(2, info.sheets.size)
        assertTrue(info.sheets[0].name == "甲")
    }

    // ---------- XmlSegments 硬化回归 ----------

    private fun docxXml(body: String): ByteArray {
        val xml = """<?xml version="1.0"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>$body</w:body></w:document>"""
        val out = ByteArrayOutputStream()
        OoxmlEditor.zipBytes(out, mapOf("word/document.xml" to xml.toByteArray(Charsets.UTF_8)))
        return out.toByteArray()
    }

    private fun xlsxXml(sheetXml: String, workbookXml: String? = null): ByteArray {
        val out = ByteArrayOutputStream()
        OoxmlEditor.zipBytes(out, mapOf(
            "xl/workbook.xml" to (workbookXml ?: """<?xml version="1.0"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="S1" sheetId="1" r:id="rId1"/></sheets></workbook>""").toByteArray(),
            "xl/_rels/workbook.xml.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""".toByteArray(),
            "xl/worksheets/sheet1.xml" to sheetXml.toByteArray(),
        ))
        return out.toByteArray()
    }

    @Test
    fun `quoted greater-than inside attributes does not break scanning`() {
        // 属性值里的 '>' 曾让 [^>]* 正则提前截断标签
        val xml = """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1" x14ac:dyDescent="0.25&gt;"><c r="A1" note="a&gt;b"><v>7</v></c></row></sheetData></worksheet>"""
        val rows = OoxmlEditor.parseSheetRows(xml, emptyList())
        assertEquals(1, rows.size)
        assertEquals("7", rows[0][0])
        // 进一步验证编辑路径：set_cell 仍命中该 cell
        val edited = OoxmlEditor.editXlsx(xlsxXml(xml), ops("""[{"op":"set_cell","cell":"A1","value":"改"}]"""))
        assertTrue(OoxmlEditor.extractXlsxText(edited.bytes).contains("改"))
    }

    @Test
    fun `comments and cdata do not corrupt structure`() {
        val xml = """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><!-- 注释<row> --> <row r="1"><c r="A1" t="inlineStr"><is><t><![CDATA[带>符号的文本]]></t></is></c></row></sheetData></worksheet>"""
        val rows = OoxmlEditor.parseSheetRows(xml, emptyList())
        assertEquals(1, rows.size)
        assertTrue(rows[0][0].contains("带>符号的文本"))
    }

    @Test
    fun `nested same-name paragraphs count outermost only`() {
        // w:txbxContent 里的嵌套 w:p 曾让非贪婪正则在外层 </w:p> 之前截断
        val bytes = docxXml("""<w:p><w:r><w:t>外层</w:t></w:r><w:txbxContent><w:p><w:r><w:t>内层</w:t></w:r></w:p></w:txbxContent></w:p><w:p><w:r><w:t>第二段</w:t></w:r></w:p>""")
        val xml = String(OoxmlEditor.zipEntries(bytes)["word/document.xml"]!!, Charsets.UTF_8)
        assertEquals(2, OoxmlEditor.docxParagraphs(xml).size)
        // set_paragraph 后结构仍良构：第二段不动
        val edited = OoxmlEditor.editDocx(bytes, ops("""[{"op":"set_paragraph","index":1,"text":"改第二段"}]"""))
        val text = OoxmlEditor.extractDocxText(edited.bytes)
        assertTrue(text.contains("外层"))
        assertTrue(text.contains("内层"))
        assertTrue(text.contains("改第二段"))
    }

    @Test
    fun `docx paragraph with gt in attribute edits correctly`() {
        val bytes = docxXml("""<w:p w:rsidR="abc&gt;def"><w:r><w:t>属性带符号</w:t></w:r></w:p>""")
        val edited = OoxmlEditor.editDocx(bytes, ops("""[{"op":"set_paragraph","index":0,"text":"重写"}]"""))
        assertEquals(1, edited.applied)
        val outXml = String(OoxmlEditor.zipEntries(edited.bytes)["word/document.xml"]!!, Charsets.UTF_8)
        // 原 open tag（含 > 的属性）被保留
        assertTrue(outXml.contains("w:rsidR=\"abc&gt;def\""))
        assertTrue(OoxmlEditor.extractDocxText(edited.bytes).contains("重写"))
    }

    @Test
    fun `workbook sheet attributes are order independent`() {
        // r:id 在 name 之前——旧正则要求固定顺序，会漏掉这种声明
        val bytes = xlsxXml(
            """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><v>42</v></c></row></sheetData></worksheet>""",
            """<?xml version="1.0"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet r:id="rId1" sheetId="1" name="乱序"/></sheets></workbook>""",
        )
        val info = OoxmlEditor.inspectXlsx(bytes)
        assertEquals(1, info.sheets.size)
        assertEquals("乱序", info.sheets[0].name)
    }

    @Test
    fun `append_row into self closing sheetData with space`() {
        // "<sheetData />" 带空格——旧 contains("<sheetData/>") 判定漏掉
        val bytes = xlsxXml("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData /></worksheet>""")
        val edited = OoxmlEditor.editXlsx(bytes, ops("""[{"op":"append_row","values":["a","b"]}]"""))
        val text = OoxmlEditor.extractXlsxText(edited.bytes)
        assertTrue(text.contains("a"))
        assertTrue(text.contains("b"))
    }

    @Test
    fun `set_cell into empty self closing sheetData`() {
        val bytes = xlsxXml("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData/></worksheet>""")
        val edited = OoxmlEditor.editXlsx(bytes, ops("""[{"op":"set_cell","cell":"B2","value":"hi"}]"""))
        assertTrue(OoxmlEditor.extractXlsxText(edited.bytes).contains("hi"))
    }

    @Test
    fun `formula overwrite still warns`() {
        val bytes = xlsxXml("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><f>SUM(B1:B2)</f><v>3</v></c></row></sheetData></worksheet>""")
        val outcome = OoxmlEditor.editXlsx(bytes, ops("""[{"op":"set_cell","cell":"A1","value":"静态"}]"""))
        assertTrue(outcome.warnings.any { it.contains("公式") && it.contains("覆盖") })
    }

    @Test
    fun `docx extraction preserves cdata and drops comments`() {
        val bytes = docxXml("""<w:p><w:r><w:t><![CDATA[CDATA内容]]></w:t></w:r></w:p><!-- 段落间注释 --><w:p><w:r><w:t>正常</w:t></w:r></w:p>""")
        val text = OoxmlEditor.extractDocxText(bytes)
        assertTrue(text.contains("CDATA内容"))
        assertTrue(text.contains("正常"))
        assertFalse(text.contains("注释"))
    }

    @Test
    fun `insert_sheet into workbook without sheets close tag fails safely`() {
        // 畸形 workbook 没有 </sheets>：不应崩成截断文件，原条目保持可导出
        val bytes = xlsxXml(
            """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><v>1</v></c></row></sheetData></worksheet>""",
            """<?xml version="1.0"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets/></workbook>""",
        )
        val outcome = OoxmlEditor.editXlsx(bytes, ops("""[{"op":"insert_sheet","name":"新表"}]"""))
        // insertBeforeClose 找不到 </sheets> 时原样返回——新表文件已写但声明缺失，至少 xml 未被破坏
        val workbook = String(OoxmlEditor.zipEntries(outcome.bytes)["xl/workbook.xml"]!!, Charsets.UTF_8)
        assertTrue(workbook.contains("<sheets/>"))
    }

    @Test
    fun `cell refs with lowercase or missing r fall back to sequence`() {
        // 缺 r 属性的 cell 按顺序占位
        val xml = """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c><v>1</v></c><c><v>2</v></c></row></sheetData></worksheet>"""
        val rows = OoxmlEditor.parseSheetRows(xml, emptyList())
        assertEquals(listOf("1", "2"), rows[0])
    }

    @Test
    fun `set_paragraph on self closing paragraph produces well formed output`() {
        // 旧代码对 <w:p/> 产出 "<w:p/>>" 畸形标签
        val bytes = docxXml("""<w:p/><w:p><w:r><w:t>第二段</w:t></w:r></w:p>""")
        val edited = OoxmlEditor.editDocx(bytes, ops("""[{"op":"set_paragraph","index":0,"text":"填空段"}]"""))
        val outXml = String(OoxmlEditor.zipEntries(edited.bytes)["word/document.xml"]!!, Charsets.UTF_8)
        assertFalse(outXml.contains("/>>"))
        assertTrue(OoxmlEditor.extractDocxText(edited.bytes).contains("填空段"))
    }

    @Test
    fun `processing instruction and doctype skipped`() {
        val xml = """<?xml version="1.0"?><?mso-application progid="Excel.Sheet"?><!DOCTYPE worksheet><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><v>9</v></c></row></sheetData></worksheet>"""
        val rows = OoxmlEditor.parseSheetRows(xml, emptyList())
        assertEquals(1, rows.size)
        assertEquals("9", rows[0][0])
    }

    private fun documentXml(bytes: ByteArray) = String(OoxmlEditor.zipEntries(bytes)["word/document.xml"]!!, Charsets.UTF_8)

    private fun workbook(vararg sheets: Triple<String, String, String>): ByteArray {
        // sheets: 名称、sheetId、rels 中的 Target
        val out = ByteArrayOutputStream()
        val parts = linkedMapOf(
            "xl/workbook.xml" to """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>${sheets.mapIndexed { i, s -> """<sheet name="${s.first}" sheetId="${s.second}" r:id="rId${i + 1}"/>""" }.joinToString("")}</sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${sheets.mapIndexed { i, s -> """<Relationship Id="rId${i + 1}" Target="${s.third}"/>""" }.joinToString("")}</Relationships>""",
        )
        sheets.indices.forEach { i ->
            parts["xl/worksheets/sheet${i + 1}.xml"] = """<worksheet><sheetData><row r="1"><c r="A1"><v>${i + 1}</v></c></row></sheetData></worksheet>"""
        }
        OoxmlEditor.zipBytes(out, parts.mapValues { it.value.toByteArray(Charsets.UTF_8) })
        return out.toByteArray()
    }

    @Test
    fun `append goes after the last paragraph when an earlier section ends inside a paragraph`() {
        val bytes = docxXml("""<w:p><w:pPr><w:sectPr><w:cols w:num="2"/></w:sectPr></w:pPr><w:r><w:t>第一节</w:t></w:r></w:p><w:p><w:r><w:t>第二节</w:t></w:r></w:p><w:sectPr><w:cols w:num="1"/></w:sectPr>""")
        val edited = OoxmlEditor.editDocx(bytes, ops("""[{"op":"append","text":"结尾"}]"""))
        assertEquals("第一节\n第二节\n结尾", OoxmlEditor.extractDocxText(edited.bytes))
        assertTrue(documentXml(edited.bytes).contains("""<w:pPr><w:sectPr><w:cols w:num="2"/></w:sectPr></w:pPr><w:r><w:t>第一节"""))
    }

    @Test
    fun `inserted paragraph does not copy the section break or paragraph mark format`() {
        val bytes = docxXml("""<w:p><w:pPr><w:jc w:val="center"/><w:rPr><w:vanish/></w:rPr><w:sectPr><w:cols w:num="2"/></w:sectPr></w:pPr><w:r><w:rPr><w:b/></w:rPr><w:t>标题</w:t></w:r></w:p>""")
        val xml = documentXml(OoxmlEditor.editDocx(bytes, ops("""[{"op":"insert_paragraph","after_index":0,"text":"新段"}]""")).bytes)
        val inserted = OoxmlEditor.docxParagraphs(xml)[1]
        assertFalse(inserted.contains("w:sectPr"))
        assertTrue(inserted.contains("""<w:jc w:val="center"/>"""))
        assertTrue(inserted.contains("""<w:r><w:rPr><w:b/></w:rPr>"""))
    }

    @Test
    fun `replace keeps line breaks and tabs in the paragraph`() {
        val bytes = docxXml("""<w:p><w:r><w:t>甲方：张三</w:t><w:br/><w:t>电话</w:t><w:tab/><w:t>123</w:t></w:r></w:p>""")
        val xml = documentXml(OoxmlEditor.editDocx(bytes, ops("""[{"op":"replace","find":"张三","replace":"李四"}]""")).bytes)
        assertTrue(xml.contains("<w:br/>"))
        assertTrue(xml.contains("<w:tab/>"))
        assertEquals("甲方：李四\n电话\t123", OoxmlEditor.docxParagraphText(OoxmlEditor.docxParagraphs(xml).single()))
    }

    @Test
    fun `escaped entities are decoded exactly once`() {
        assertEquals("&#65; &lt;", OoxmlEditor.unescapeXml("&amp;#65; &amp;lt;"))
        assertEquals("AB", OoxmlEditor.unescapeXml("&#65;&#x42;"))
        assertEquals("ab", OoxmlEditor.unescapeXml("a&#9999999;b"))
    }

    @Test
    fun `control characters that would make the file unreadable are removed`() {
        assertEquals("a\tb\nc", OoxmlEditor.escapeXml("a\tb\nc\u0000\u0008\u001b"))
        assertEquals("&lt;&amp;&gt;", OoxmlEditor.escapeXml("<&>"))
    }

    @Test
    fun `absolute relationship targets resolve from the package root`() {
        // openpyxl 写出的就是这种绝对路径
        val text = OoxmlEditor.extractXlsxText(workbook(Triple("数据", "1", "/xl/worksheets/sheet1.xml")))
        assertEquals("Sheet: 数据\n1", text)
    }

    @Test
    fun `sheet with a numeric name is matched by name before position`() {
        val source = workbook(Triple("2023", "1", "worksheets/sheet1.xml"), Triple("2024", "2", "worksheets/sheet2.xml"))
        val edited = OoxmlEditor.editXlsx(source, ops("""[{"op":"set_cell","sheet":"2024","cell":"A1","value":"改"},{"op":"set_cell","sheet":"1","cell":"A1","value":"一"}]"""))
        assertEquals("Sheet: 2023\n一\n\nSheet: 2024\n改", OoxmlEditor.extractXlsxText(edited.bytes))
    }

    @Test
    fun `insert_sheet does not reuse an existing sheet id`() {
        // 删除过中间的工作表后，张数加一等于现存编号
        val source = workbook(Triple("A", "1", "worksheets/sheet1.xml"), Triple("C", "3", "worksheets/sheet2.xml"))
        val edited = OoxmlEditor.editXlsx(source, ops("""[{"op":"insert_sheet","name":"D"}]"""))
        val xml = String(OoxmlEditor.zipEntries(edited.bytes)["xl/workbook.xml"]!!, Charsets.UTF_8)
        val ids = Regex("sheetId=\"(\\d+)\"").findAll(xml).map { it.groupValues[1] }.toList()
        assertEquals(ids.distinct(), ids)
    }

    @Test
    fun `set_cell keeps the existing cell style`() {
        val source = xlsxXml("""<worksheet><sheetData><row r="1"><c r="A1" s="7"><v>1</v></c></row></sheetData></worksheet>""")
        val edited = OoxmlEditor.editXlsx(source, ops("""[{"op":"set_cell","cell":"A1","value":"x"}]"""))
        assertTrue(String(OoxmlEditor.zipEntries(edited.bytes)["xl/worksheets/sheet1.xml"]!!).contains("""<c r="A1" s="7" """))
    }

    @Test
    fun `invalid cell references are rejected instead of written to the file`() {
        for (cell in listOf("A0", "ZZZZ1", "A99999999999", "1A")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                OoxmlEditor.editXlsx(xlsxShared(), ops("""[{"op":"set_cell","cell":"$cell","value":"x"}]"""))
            }
        }
    }

    @Test
    fun `far away column references do not allocate huge rows`() {
        val xml = """<sheetData><row r="1"><c r="A1"><v>1</v></c><c r="ZZZZZZ1"><v>2</v></c></row></sheetData>"""
        assertEquals(listOf(listOf("1")), OoxmlEditor.parseSheetRows(xml, emptyList()))
    }

    @Test
    fun `inspect reports real row numbers when blank rows are skipped`() {
        val source = xlsxXml("""<worksheet><sheetData><row r="1"><c r="A1"><v>1</v></c></row><row r="5"><c r="A5"><v>5</v></c></row></sheetData></worksheet>""")
        val sheet = OoxmlEditor.inspectXlsx(source).sheets.single()
        assertEquals(listOf("1", "5"), sheet.previewRows)
        assertEquals(listOf(1, 5), sheet.previewRowNumbers)
    }

    @Test
    fun `unpacked size is limited by the bytes actually read`() {
        val out = ByteArrayOutputStream()
        // 流式写入的条目不带大小字段，旧实现的 entry.size 为 -1 会绕过上限
        OoxmlEditor.zipBytes(out, mapOf("a.xml" to ByteArray(3_000_000), "b.xml" to "ok".toByteArray()))
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            OoxmlEditor.zipEntries(out.toByteArray(), 1_000_000)
        }
        assertEquals(setOf("b.xml"), OoxmlEditor.zipEntries(out.toByteArray(), 1_000_000) { it == "b.xml" }.keys)
    }

    private fun sheetXml(bytes: ByteArray, part: String = "xl/worksheets/sheet1.xml") =
        String(OoxmlEditor.zipEntries(bytes)[part]!!, Charsets.UTF_8)

    private fun sheetOf(rows: String) =
        """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>$rows</sheetData></worksheet>"""

    /** 每个单元格都必须在行内；自闭合的空行曾让新单元格落到 sheetData 下面。 */
    @Test
    fun `set_cell expands a self closing row`() {
        val source = xlsxXml(sheetOf("""<row r="5" ht="30" customHeight="1"/><row r="6"><c r="A6"><v>1</v></c></row>"""))
        val xml = sheetXml(OoxmlEditor.editXlsx(source, ops("""[{"op":"set_cell","cell":"B5","value":"x"}]""")).bytes)
        assertTrue(xml, xml.contains("""<row r="5" ht="30" customHeight="1"><c r="B5""""))
        assertTrue(xml, xml.contains("""</c></row><row r="6">"""))
    }

    @Test
    fun `numbers are stored as numbers but identifiers stay text`() {
        val source = xlsxXml(sheetOf("""<row r="1"><c r="A1"><v>1</v></c></row>"""))
        val xml = sheetXml(OoxmlEditor.editXlsx(source, ops("""[{"op":"append_row","values":["500","-1.5","007","6901234567892","1e5"]}]""")).bytes)
        assertTrue(xml, xml.contains("""<c r="A2"><v>500</v></c><c r="B2"><v>-1.5</v></c>"""))
        listOf("C2" to "007", "D2" to "6901234567892", "E2" to "1e5").forEach { (ref, text) ->
            assertTrue(xml, xml.contains("""<c r="$ref" t="inlineStr"><is><t xml:space="preserve">$text</t>"""))
        }
    }

    @Test
    fun `editing cells invalidates cached formula results and the calculation chain`() {
        val parts = OoxmlEditor.zipEntries(xlsxXml(sheetOf("""<row r="1"><c r="A1"><v>1</v></c><c r="B1"><f>A1*2</f><v>2</v></c></row>"""))).toMutableMap()
        parts["xl/calcChain.xml"] = "<calcChain/>".toByteArray()
        parts["[Content_Types].xml"] = """<Types><Override PartName="/xl/calcChain.xml" ContentType="c"/><Override PartName="/xl/workbook.xml" ContentType="w"/></Types>""".toByteArray()
        val source = ByteArrayOutputStream().also { OoxmlEditor.zipBytes(it, parts) }.toByteArray()
        val outcome = OoxmlEditor.editXlsx(source, ops("""[{"op":"set_cell","cell":"A1","value":"5"}]"""))
        val edited = OoxmlEditor.zipEntries(outcome.bytes)
        assertFalse("xl/calcChain.xml" in edited)
        assertEquals("""<Types><Override PartName="/xl/workbook.xml" ContentType="w"/></Types>""", String(edited["[Content_Types].xml"]!!))
        assertTrue(String(edited["xl/workbook.xml"]!!).contains("""</sheets><calcPr fullCalcOnLoad="1"/>"""))
        assertTrue(outcome.warnings.toString(), outcome.warnings.any { it.contains("重新计算") })
    }

    @Test
    fun `overwriting the origin of a shared formula is refused unless the whole group goes`() {
        val source = xlsxXml(sheetOf(
            """<row r="1"><c r="B1"><f t="shared" ref="B1:B2" si="0">A1*2</f><v>2</v></c></row><row r="2"><c r="B2"><f t="shared" si="0"/><v>4</v></c></row>""",
        ))
        assertThrows(IllegalArgumentException::class.java) {
            OoxmlEditor.editXlsx(source, ops("""[{"op":"set_cell","cell":"B1","value":"9"}]"""))
        }
        OoxmlEditor.editXlsx(source, ops("""[{"op":"set_cell","cell":"B2","value":"9"}]"""))
        OoxmlEditor.editXlsx(source, ops("""[{"op":"clear_range","range":"B1:B2"}]"""))
        // 从上到下逐格改写整组：中途缺起点，最终结果合法。
        assertEquals(2, OoxmlEditor.editXlsx(source, ops("""[{"op":"set_cell","cell":"B1","value":"8"},{"op":"set_cell","cell":"B2","value":"9"}]""")).applied)
    }

    @Test
    fun `deleting the only paragraph of a cell or one that ends a section keeps the file valid`() {
        val source = docxXml(
            "<w:tbl><w:tr><w:tc><w:tcPr/><w:p><w:r><w:t>甲</w:t></w:r></w:p></w:tc>" +
                "<w:tc><w:p><w:r><w:t>乙</w:t></w:r></w:p><w:p><w:r><w:t>丙</w:t></w:r></w:p></w:tc></w:tr></w:tbl>" +
                "<w:p><w:pPr><w:sectPr/></w:pPr><w:r><w:t>丁</w:t></w:r></w:p>",
        )
        fun delete(index: Int) = documentXml(OoxmlEditor.editDocx(source, ops("""[{"op":"delete_paragraph","index":$index}]""")).bytes)
        assertTrue(delete(0), delete(0).contains("<w:tc><w:tcPr/><w:p></w:p></w:tc>"))
        assertTrue(delete(2), delete(2).contains("乙</w:t></w:r></w:p></w:tc>"))
        assertTrue(delete(3), delete(3).contains("<w:p><w:pPr><w:sectPr/></w:pPr></w:p>"))
    }

    @Test
    fun `replace inside one run keeps images and formatting around it`() {
        val source = docxXml("""<w:p><w:r><w:rPr><w:b/></w:rPr><w:t>合同甲方</w:t></w:r><w:r><w:drawing/></w:r><w:r><w:t>乙方</w:t></w:r></w:p>""")
        val inRun = OoxmlEditor.editDocx(source, ops("""[{"op":"replace","find":"甲方","replace":"A & B"}]"""))
        assertTrue(documentXml(inRun.bytes), documentXml(inRun.bytes).contains("<w:rPr><w:b/></w:rPr><w:t xml:space=\"preserve\">合同A &amp; B</w:t></w:r><w:r><w:drawing/>"))
        assertTrue(inRun.warnings.isEmpty())
        // 命中跨越两个 run 时只能重写整段，丢掉图片必须告知。
        val acrossRuns = OoxmlEditor.editDocx(source, ops("""[{"op":"replace","find":"方乙","replace":"-"}]"""))
        assertEquals(1, acrossRuns.applied)
        assertEquals(1, acrossRuns.warnings.size)
    }

    /** openpyxl 把 r 前缀声明在每个 sheet 元素上，根元素没有。 */
    @Test
    fun `inserted sheet is well formed when the root does not declare the r prefix`() {
        val source = xlsxXml(sheetOf(""), """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheets><sheet xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" name="A" sheetId="1" r:id="rId1"/></sheets></workbook>""")
        val workbook = OoxmlEditor.zipEntries(OoxmlEditor.editXlsx(source, ops("""[{"op":"insert_sheet","name":"B"}]""")).bytes)["xl/workbook.xml"]!!
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        assertEquals(2, parser.parse(workbook.inputStream()).getElementsByTagName("sheet").length)
    }

    @Test
    fun `sheet names are made valid and unique`() {
        val out = ByteArrayOutputStream()
        OoxmlEditor.writeXlsx("Sheet: 收入/支出\n1\nSheet: 收入:支出\n2", out)
        assertEquals(listOf("收入_支出", "收入_支出 (2)"), OoxmlEditor.inspectXlsx(out.toByteArray()).sheets.map { it.name })
        val inserted = OoxmlEditor.editXlsx(xlsxShared(), ops("""[{"op":"insert_sheet","name":"2024/01"},{"op":"append_row","sheet":"2024/01","values":["x"]}]"""))
        assertEquals("2024_01", OoxmlEditor.inspectXlsx(inserted.bytes).sheets.last().name)
        assertEquals(1, inserted.warnings.size)
    }

    @Test
    fun `shared strings are decoded once and cannot expand without limit`() {
        fun shared(text: String, cells: Int): ByteArray {
            val parts = OoxmlEditor.zipEntries(xlsxXml(sheetOf((1..cells).joinToString("") { """<row r="$it"><c r="A$it" t="s"><v>0</v></c></row>""" }))).toMutableMap()
            parts["xl/sharedStrings.xml"] = "<sst><si><t>$text</t></si></sst>".toByteArray()
            return ByteArrayOutputStream().also { OoxmlEditor.zipBytes(it, parts) }.toByteArray()
        }
        assertTrue(OoxmlEditor.extractXlsxText(shared("&amp;#65;", 1)).endsWith("&#65;"))
        assertThrows(IllegalStateException::class.java) { OoxmlEditor.extractXlsxText(shared("x".repeat(100_000), 5_000)) }
    }
}

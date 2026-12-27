package com.safeopen.viewer

import com.safeopen.viewer.edit.EditableDoc
import com.safeopen.viewer.render.DocxRenderer
import com.safeopen.viewer.render.PptxRenderer
import com.safeopen.viewer.render.XlsxRenderer
import com.safeopen.viewer.render.XmlFactory
import com.safeopen.viewer.security.FileKind
import com.safeopen.viewer.security.Scanner
import com.safeopen.viewer.security.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.kxml2.io.KXmlParser
import java.io.File
import java.util.zip.ZipFile

class EditorTest {

    companion object {
        @JvmStatic @BeforeClass fun setup() { XmlFactory.provider = { KXmlParser() } }
    }

    @get:Rule val tmp = TemporaryFolder()

    private fun fixture(name: String) = File(javaClass.classLoader!!.getResource("fixtures/$name")!!.toURI())

    private fun roundTrip(name: String, kind: FileKind, edit: (EditableDoc) -> Map<Int, String>): Pair<EditableDoc, EditableDoc> {
        val doc = EditableDoc.load(fixture(name), kind)
        val out = tmp.newFile("out-$name")
        doc.save(edit(doc), out)
        // Still a valid, clean file of the same kind.
        val r = Scanner.scan(out, name)
        assertEquals(kind, r.kind)
        assertEquals(Verdict.SAFE, r.verdict)
        return doc to EditableDoc.load(out, kind)
    }

    @Test fun wordParagraphIsReplacedAndRestKept() {
        val (before, after) = roundTrip("sample.docx", FileKind.DOCX) { d ->
            val i = d.segments.indexOfFirst { it.text.isNotBlank() }
            mapOf(i to "مرحبا يا عالم\tمع تاب\nوسطر جديد")
        }
        val i = before.segments.indexOfFirst { it.text.isNotBlank() }
        assertEquals("مرحبا يا عالم\tمع تاب\nوسطر جديد", after.segments[i].text)
        assertEquals(before.segments.size, after.segments.size)
        for (k in before.segments.indices) if (k != i) assertEquals(before.segments[k].text, after.segments[k].text)
        val html = DocxRenderer.render(File(tmp.root, "out-sample.docx"))
        assertTrue(html.contains("مرحبا يا عالم"))
    }

    @Test fun wordUntouchedPartsAreByteIdentical() {
        val src = fixture("sample.docx")
        val doc = EditableDoc.load(src, FileKind.DOCX)
        val out = tmp.newFile("same.docx")
        doc.save(mapOf(0 to "x"), out)
        ZipFile(src).use { a -> ZipFile(out).use { b ->
            assertEquals(a.entries().toList().map { it.name }, b.entries().toList().map { it.name })
            for (e in a.entries()) if (!e.name.startsWith("word/document") && !e.name.startsWith("word/header") && !e.name.startsWith("word/footer") && !e.name.contains("notes")) {
                assertTrue(e.name, a.getInputStream(e).readBytes().contentEquals(b.getInputStream(b.getEntry(e.name)).readBytes()))
            }
        } }
    }

    @Test fun powerPointTextAndLineBreaks() {
        val (before, after) = roundTrip("sample.pptx", FileKind.PPTX) { d -> mapOf(0 to "عنوان جديد\nسطر ثاني") }
        assertTrue(before.segments.isNotEmpty())
        assertEquals("عنوان جديد\nسطر ثاني", after.segments[0].text)
        assertTrue(PptxRenderer.render(File(tmp.root, "out-sample.pptx")).contains("عنوان جديد"))
    }

    @Test fun excelTextNumberAndFormulaRules() {
        val doc = EditableDoc.load(fixture("sample.xlsx"), FileKind.XLSX)
        val text = doc.segments.indexOfFirst { it.editable && it.text.toDoubleOrNull() == null }
        val num = doc.segments.indexOfFirst { it.editable && it.text.toDoubleOrNull() != null }
        assertTrue(text >= 0 && num >= 0)
        val out = tmp.newFile("out.xlsx")
        doc.save(mapOf(text to "نص معدّل", num to "1234.5"), out)
        val again = EditableDoc.load(out, FileKind.XLSX)
        assertEquals("نص معدّل", again.segments[text].text)
        assertEquals("1234.5", again.segments[num].text)
        // Formulas recalculate on next open.
        val wb = ZipFile(out).use { z -> String(z.getInputStream(z.getEntry("xl/workbook.xml")).readBytes()) }
        assertTrue(wb.contains("fullCalcOnLoad=\"1\""))
        val html = XlsxRenderer.render(out).joinToString { it.html }
        assertTrue(html.contains("نص معدّل"))
        // Formula cells, if any, are never offered for editing.
        assertFalse(again.segments.any { !it.editable && it.text == "1234.5" })
    }

    @Test fun doctypeIsRefused() {
        val f = tmp.newFile("evil.docx")
        java.util.zip.ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("[Content_Types].xml")); z.write("<Types/>".toByteArray()); z.closeEntry()
            z.putNextEntry(java.util.zip.ZipEntry("word/document.xml"))
            z.write("<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY a SYSTEM \"file:///etc/passwd\">]><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>&a;</w:t></w:r></w:p></w:body></w:document>".toByteArray())
            z.closeEntry()
        }
        try { EditableDoc.load(f, FileKind.DOCX); org.junit.Assert.fail() } catch (e: IllegalStateException) { assertEquals("DOCTYPE", e.message) }
    }
}

package com.safeopen.viewer.edit

import com.safeopen.viewer.security.FileKind
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Edits the text of Word, PowerPoint and Excel files in place. Only the text changes: styles,
 * pictures, tables and everything else in the file are copied through untouched.
 *
 * Word: one field per paragraph (tabs and line breaks kept as \t and \n).
 * PowerPoint: one field per text paragraph on each slide.
 * Excel: one field per cell that has a value (formula cells are read-only).
 */
class EditableDoc internal constructor(
    val kind: FileKind,
    val segments: List<Segment>,
    private val source: File,
    private val parts: Map<String, Document>,
    private val writers: List<(Map<Int, String>) -> Unit>
) {
    class Segment(val id: Int, val group: String, val label: String, val text: String, val editable: Boolean = true)

    /** Writes a new file to [out] with [changes] (segment id → new text) applied. */
    fun save(changes: Map<Int, String>, out: File) {
        for (w in writers) w(changes)
        ZipFile(source).use { zin ->
            ZipOutputStream(out.outputStream().buffered()).use { zout ->
                val seen = HashSet<String>()
                for (e in zin.entries()) {
                    if (!seen.add(e.name)) continue
                    val doc = parts[e.name]
                    val ne = ZipEntry(e.name)
                    if (e.name == "mimetype") {   // must stay first and stored (ODF/EPUB rule; harmless elsewhere)
                        ne.method = ZipEntry.STORED; ne.size = e.size; ne.compressedSize = e.size; ne.crc = e.crc
                    }
                    zout.putNextEntry(ne)
                    if (doc != null) zout.write(serialize(doc)) else zin.getInputStream(e).use { it.copyTo(zout) }
                    zout.closeEntry()
                }
            }
        }
    }

    companion object {
        const val MAX_SEGMENTS = 20_000

        val EDITABLE_KINDS = setOf(FileKind.DOCX, FileKind.PPTX, FileKind.XLSX)

        fun load(file: File, kind: FileKind): EditableDoc = when (kind) {
            FileKind.DOCX -> Docx(file).build()
            FileKind.PPTX -> Pptx(file).build()
            FileKind.XLSX -> Xlsx(file).build()
            else -> throw IllegalArgumentException("not editable: $kind")
        }
    }
}

// ------------------------------------------------------------------------------------ XML ----

internal const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
internal const val A = "http://schemas.openxmlformats.org/drawingml/2006/main"
internal const val S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
internal const val XML_NS = "http://www.w3.org/XML/1998/namespace"

internal fun parse(zip: ZipFile, name: String, max: Int = 64 * 1024 * 1024): Document? {
    val e = zip.getEntry(name) ?: return null
    if (e.size > max) throw IllegalStateException("part too large")
    val bytes = zip.getInputStream(e).use { inp ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val r = inp.read(buf); if (r < 0) break
            out.write(buf, 0, r)
            if (out.size() > max) throw IllegalStateException("part too large")
        }
        out.toByteArray()
    }
    // Office never uses DTDs; refusing them rules out entity expansion and external entity tricks.
    if (String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1).contains("<!DOCTYPE", ignoreCase = true)) {
        throw IllegalStateException("DOCTYPE")
    }
    val f = DocumentBuilderFactory.newInstance()
    f.isNamespaceAware = true
    f.isExpandEntityReferences = false
    f.isXIncludeAware = false
    for (feature in listOf(
        "http://apache.org/xml/features/disallow-doctype-decl" to true,
        "http://xml.org/sax/features/external-general-entities" to false,
        "http://xml.org/sax/features/external-parameter-entities" to false
    )) try { f.setFeature(feature.first, feature.second) } catch (_: Exception) {}
    val doc = f.newDocumentBuilder().parse(bytes.inputStream())
    doc.xmlStandalone = true
    return doc
}

internal fun serialize(doc: Document): ByteArray {
    val t = TransformerFactory.newInstance().newTransformer()
    t.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    t.setOutputProperty(OutputKeys.INDENT, "no")
    val out = ByteArrayOutputStream()
    t.transform(DOMSource(doc), StreamResult(out))
    return out.toByteArray()
}

internal fun Node.elements(ns: String, local: String): List<Element> {
    val out = ArrayList<Element>()
    var c = firstChild
    while (c != null) {
        if (c is Element && c.namespaceURI == ns && c.localName == local) out += c
        c = c.nextSibling
    }
    return out
}

internal fun Element.descendants(ns: String, local: String): List<Element> {
    val nl = getElementsByTagNameNS(ns, local)
    return (0 until nl.length).map { nl.item(it) as Element }
}

/** Nearest ancestor element with the given name. */
internal fun Node.ancestor(ns: String, local: String): Element? {
    var p = parentNode
    while (p != null) {
        if (p is Element && p.namespaceURI == ns && p.localName == local) return p
        p = p.parentNode
    }
    return null
}

private fun zipNames(zip: ZipFile) = zip.entries().toList().map { it.name }

private fun numbered(names: List<String>, prefix: String): List<String> =
    names.filter { it.startsWith(prefix) && it.endsWith(".xml") && !it.substring(prefix.length).contains('/') }
        .sortedBy { Regex("(\\d+)\\.xml$").find(it)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }

// ----------------------------------------------------------------------------------- Word ----

private class Docx(val file: File) {
    val segments = ArrayList<EditableDoc.Segment>()
    val parts = LinkedHashMap<String, Document>()
    val paras = ArrayList<Element>()

    fun build(): EditableDoc {
        ZipFile(file).use { z ->
            val names = zipNames(z)
            val order = listOf("word/document.xml") +
                names.filter { Regex("word/header\\d*\\.xml").matches(it) }.sorted() +
                names.filter { Regex("word/footer\\d*\\.xml").matches(it) }.sorted() +
                listOf("word/footnotes.xml", "word/endnotes.xml")
            for (name in order) {
                val doc = parse(z, name) ?: continue
                parts[name] = doc
                val group = when {
                    name == "word/document.xml" -> "document"
                    name.startsWith("word/header") -> "header"
                    name.startsWith("word/footer") -> "footer"
                    else -> "notes"
                }
                for (p in doc.documentElement.descendants(W, "p")) {
                    if (segments.size >= EditableDoc.MAX_SEGMENTS) break
                    val text = readPara(p)
                    // Empty paragraphs in the body stay editable so text can be added there.
                    if (text.isEmpty() && group != "document") continue
                    segments += EditableDoc.Segment(paras.size, group, "", text)
                    paras += p
                }
            }
        }
        return EditableDoc(FileKind.DOCX, segments, file, parts, listOf { ch -> apply(ch) })
    }

    /** Text runs that belong to this paragraph (not to a paragraph nested in a text box). */
    fun runs(p: Element) = p.descendants(W, "r").filter { it.ancestor(W, "p") === p }

    fun readPara(p: Element): String = buildString {
        for (r in runs(p)) {
            var c = r.firstChild
            while (c != null) {
                if (c is Element && c.namespaceURI == W) when (c.localName) {
                    "t" -> append(c.textContent)
                    "tab" -> append('\t')
                    "br", "cr" -> append('\n')
                    "noBreakHyphen" -> append('\u2011')
                }
                c = c.nextSibling
            }
        }
    }

    fun apply(changes: Map<Int, String>) {
        for ((id, newText) in changes) {
            val p = paras.getOrNull(id) ?: continue
            if (readPara(p) == newText) continue
            val doc = p.ownerDocument
            val rs = runs(p)
            val textual = setOf("t", "tab", "br", "cr", "noBreakHyphen")
            // Keep the formatting of the first run that had text.
            val first = rs.firstOrNull { r -> r.elements(W, "t").isNotEmpty() } ?: rs.firstOrNull()
                ?: doc.createElementNS(W, "w:r").also { p.appendChild(it) }
            for (r in rs) {
                var c = r.firstChild
                while (c != null) {
                    val next = c.nextSibling
                    if (c is Element && c.namespaceURI == W && c.localName in textual) r.removeChild(c)
                    c = next
                }
            }
            val parts = Regex("(\t|\n)").split(newText)
            val seps = Regex("(\t|\n)").findAll(newText).map { it.value }.toList()
            for ((i, piece) in parts.withIndex()) {
                if (piece.isNotEmpty()) {
                    val t = doc.createElementNS(W, "w:t")
                    t.setAttributeNS(XML_NS, "xml:space", "preserve")
                    t.textContent = piece
                    first.appendChild(t)
                }
                if (i < seps.size) first.appendChild(doc.createElementNS(W, if (seps[i] == "\t") "w:tab" else "w:br"))
            }
        }
    }
}

// ----------------------------------------------------------------------------- PowerPoint ----

private class Pptx(val file: File) {
    val segments = ArrayList<EditableDoc.Segment>()
    val parts = LinkedHashMap<String, Document>()
    val paras = ArrayList<Element>()

    fun build(): EditableDoc {
        ZipFile(file).use { z ->
            val names = zipNames(z)
            val slides = numbered(names, "ppt/slides/slide")
            for ((i, name) in slides.withIndex()) {
                val doc = parse(z, name) ?: continue
                parts[name] = doc
                for (p in doc.documentElement.descendants(A, "p")) {
                    if (segments.size >= EditableDoc.MAX_SEGMENTS) break
                    val text = readPara(p)
                    if (text.isEmpty()) continue
                    segments += EditableDoc.Segment(paras.size, "slide:${i + 1}", "", text)
                    paras += p
                }
            }
            val notes = numbered(names, "ppt/notesSlides/notesSlide")
            for (name in notes) {
                val doc = parse(z, name) ?: continue
                parts[name] = doc
                val n = Regex("(\\d+)\\.xml$").find(name)?.groupValues?.get(1) ?: "?"
                for (p in doc.documentElement.descendants(A, "p")) {
                    if (segments.size >= EditableDoc.MAX_SEGMENTS) break
                    val text = readPara(p)
                    // Slide-number placeholders in notes are just digits: not worth editing.
                    if (text.isBlank() || text.all { it.isDigit() }) continue
                    segments += EditableDoc.Segment(paras.size, "notes:$n", "", text)
                    paras += p
                }
            }
        }
        return EditableDoc(FileKind.PPTX, segments, file, parts, listOf { ch -> apply(ch) })
    }

    fun readPara(p: Element): String = buildString {
        var c = p.firstChild
        while (c != null) {
            if (c is Element && c.namespaceURI == A) when (c.localName) {
                "r", "fld" -> c.elements(A, "t").forEach { append(it.textContent) }
                "br" -> append('\n')
            }
            c = c.nextSibling
        }
    }

    fun apply(changes: Map<Int, String>) {
        for ((id, newText) in changes) {
            val p = paras.getOrNull(id) ?: continue
            if (readPara(p) == newText) continue
            val doc = p.ownerDocument
            val runs = p.elements(A, "r") + p.elements(A, "fld")
            val template = p.elements(A, "r").firstOrNull()
            // Remove all text runs/breaks; keep pPr and endParaRPr.
            for (n in runs + p.elements(A, "br")) p.removeChild(n)
            val anchor = p.elements(A, "endParaRPr").firstOrNull()
            val lines = newText.split('\n')
            for ((i, line) in lines.withIndex()) {
                if (i > 0) {
                    val br = doc.createElementNS(A, "a:br")
                    template?.elements(A, "rPr")?.firstOrNull()?.let { br.appendChild(it.cloneNode(true)) }
                    p.insertBefore(br, anchor)
                }
                if (line.isEmpty()) continue
                val r = doc.createElementNS(A, "a:r")
                template?.elements(A, "rPr")?.firstOrNull()?.let { r.appendChild(it.cloneNode(true)) }
                val t = doc.createElementNS(A, "a:t")
                t.textContent = line
                r.appendChild(t)
                p.insertBefore(r, anchor)
            }
        }
    }
}

// ---------------------------------------------------------------------------------- Excel ----

private class Xlsx(val file: File) {
    val segments = ArrayList<EditableDoc.Segment>()
    val parts = LinkedHashMap<String, Document>()
    val cells = ArrayList<Element>()
    val original = ArrayList<String>()
    var workbook: Document? = null

    fun build(): EditableDoc {
        ZipFile(file).use { z ->
            val shared = parse(z, "xl/sharedStrings.xml")?.documentElement?.elements(S, "si")?.map { siText(it) } ?: emptyList()
            val wb = parse(z, "xl/workbook.xml")
            workbook = wb
            val rels = parse(z, "xl/_rels/workbook.xml.rels")
            val relTarget = HashMap<String, String>()
            rels?.documentElement?.let { root ->
                val nl = root.getElementsByTagNameNS("*", "Relationship")
                for (i in 0 until nl.length) {
                    val r = nl.item(i) as Element
                    val target = r.getAttribute("Target").removePrefix("/")
                    relTarget[r.getAttribute("Id")] = if (target.startsWith("xl/")) target else "xl/$target"
                }
            }
            val sheets = wb?.documentElement?.descendants(S, "sheet") ?: emptyList()
            for (s in sheets) {
                val rid = s.getAttributeNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
                val path = relTarget[rid] ?: continue
                if (path.contains("..")) continue
                val doc = parse(z, path) ?: continue
                parts[path] = doc
                val sheetName = s.getAttribute("name")
                for (c in doc.documentElement.descendants(S, "c")) {
                    if (segments.size >= EditableDoc.MAX_SEGMENTS) break
                    val ref = c.getAttribute("r")
                    val t = c.getAttribute("t")
                    val v = c.elements(S, "v").firstOrNull()?.textContent
                    val text = when (t) {
                        "s" -> v?.toIntOrNull()?.let { shared.getOrNull(it) }
                        "inlineStr" -> c.elements(S, "is").firstOrNull()?.let { siText(it) }
                        "b" -> if (v == "1") "TRUE" else if (v != null) "FALSE" else null
                        else -> v
                    } ?: continue
                    val formula = c.elements(S, "f").isNotEmpty()
                    segments += EditableDoc.Segment(cells.size, "sheet:$sheetName", ref, text, editable = !formula)
                    cells += c
                    original += text
                }
            }
        }
        return EditableDoc(FileKind.XLSX, segments, file, parts, listOf { ch -> apply(ch) })
    }

    fun siText(si: Element): String = buildString {
        // <t> directly, or rich-text runs <r><t>; phonetic <rPh> is skipped.
        si.elements(S, "t").forEach { append(it.textContent) }
        si.elements(S, "r").forEach { r -> r.elements(S, "t").forEach { append(it.textContent) } }
    }

    fun apply(changes: Map<Int, String>) {
        var changed = false
        for ((id, newText) in changes) {
            val c = cells.getOrNull(id) ?: continue
            if (original[id] == newText || c.elements(S, "f").isNotEmpty()) continue
            changed = true
            val doc = c.ownerDocument
            for (n in c.elements(S, "v") + c.elements(S, "is")) c.removeChild(n)
            val number = newText.trim().takeIf { it.isNotEmpty() }?.let { s ->
                s.toDoubleOrNull()?.takeIf { d -> d.isFinite() && Regex("[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?").matches(s) }
            }
            when {
                newText.isEmpty() -> c.removeAttribute("t")
                number != null -> {
                    c.removeAttribute("t")
                    c.appendChild(doc.createElementNS(S, "v").also { it.textContent = newText.trim() })
                }
                else -> {
                    c.setAttribute("t", "inlineStr")
                    val isEl = doc.createElementNS(S, "is")
                    val t = doc.createElementNS(S, "t")
                    t.setAttributeNS(XML_NS, "xml:space", "preserve")
                    t.textContent = newText
                    isEl.appendChild(t)
                    c.appendChild(isEl)
                }
            }
        }
        // Formulas that depend on edited cells are recalculated when the file is next opened.
        val wb = workbook
        if (changed && wb != null) {
            val root = wb.documentElement
            val calc = root.elements(S, "calcPr").firstOrNull()
                ?: wb.createElementNS(S, "calcPr").also { el ->
                    // calcPr comes after sheets/definedNames in the schema order.
                    val after = (root.elements(S, "definedNames") + root.elements(S, "sheets")).firstOrNull()
                    root.insertBefore(el, after?.nextSibling)
                }
            calc.setAttribute("fullCalcOnLoad", "1")
            parts["xl/workbook.xml"] = wb
        }
    }
}

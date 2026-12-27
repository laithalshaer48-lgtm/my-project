package com.safeopen.viewer.ui

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.safeopen.viewer.R
import com.safeopen.viewer.edit.EditableDoc
import com.safeopen.viewer.render.TextRenderer
import com.safeopen.viewer.security.FileKind
import com.safeopen.viewer.security.Scanner
import com.safeopen.viewer.util.Bytes
import com.safeopen.viewer.util.FileAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Edits the text of a file that has already been scanned. Works on a private copy; the result is
 * written either over the original (when the app is allowed to) or as a new file the user picks.
 */
class EditorActivity : BaseActivity() {

    companion object {
        private const val EXTRA_TEMP = "temp"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_KIND = "kind"
        const val MAX_TEXT_EDIT = 2 * 1024 * 1024

        val TEXT_KINDS = setOf(FileKind.TEXT, FileKind.CSV, FileKind.HTML, FileKind.SVG)

        fun canEdit(kind: FileKind) = kind in EditableDoc.EDITABLE_KINDS || kind in TEXT_KINDS

        fun intent(ctx: Context, copy: File, source: Uri?, name: String, kind: FileKind): Intent =
            Intent(ctx, EditorActivity::class.java)
                .putExtra(EXTRA_TEMP, copy.absolutePath).putExtra(EXTRA_NAME, name).putExtra(EXTRA_KIND, kind.name)
                .also { if (source != null) it.setData(source) }   // same app: our URI grants already apply
    }

    private lateinit var root: FrameLayout
    private var file: File? = null
    private var name = ""
    private var kind = FileKind.TEXT
    private var source: Uri? = null

    private var doc: EditableDoc? = null
    private var values: Array<String> = emptyArray()
    private var textEditor: EditText? = null
    private var originalText = ""
    private var dirty = false
    private var saving = false

    private val createCopy = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if (uri != null) save(uri, replacing = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        root = FrameLayout(this)
        setContentView(root)
        name = intent.getStringExtra(EXTRA_NAME) ?: "file"
        kind = runCatching { FileKind.valueOf(intent.getStringExtra(EXTRA_KIND) ?: "") }.getOrNull() ?: run { finish(); return }
        source = intent.data
        title = getString(R.string.edit_title, name)

        val path = intent.getStringExtra(EXTRA_TEMP) ?: run { finish(); return }
        val f = File(path).canonicalFile
        // Only our own private work folder is accepted.
        if (!f.path.startsWith(FileAccess.workDir(this).canonicalPath) || !f.isFile) { finish(); return }
        file = f

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = confirmLeave()
        })
        load(f)
    }

    // ---------------------------------------------------------------------------------- load ----

    private fun load(f: File) {
        root.addView(ProgressBar(this), FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        lifecycleScope.launch {
            try {
                if (kind in TEXT_KINDS) {
                    if (f.length() > MAX_TEXT_EDIT) { message(getString(R.string.edit_too_large)); return@launch }
                    originalText = withContext(Dispatchers.IO) { TextRenderer.decode(Bytes.readHead(f, MAX_TEXT_EDIT)) }
                    showText()
                } else {
                    val d = withContext(Dispatchers.Default) { EditableDoc.load(f, kind) }
                    doc = d
                    values = Array(d.segments.size) { d.segments[it].text }
                    if (d.segments.isEmpty()) message(getString(R.string.edit_nothing)) else showSegments(d)
                }
            } catch (e: Throwable) {
                message(getString(R.string.edit_failed))
            }
        }
    }

    private fun message(msg: String) {
        root.removeAllViews()
        root.addView(TextView(this).apply { text = msg; gravity = Gravity.CENTER; textSize = 16f; setPadding(dp(24), dp(24), dp(24), dp(24)) })
    }

    private fun showText() {
        root.removeAllViews()
        val e = EditText(this).apply {
            setText(originalText)
            gravity = Gravity.TOP or Gravity.START
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 14f
            setHorizontallyScrolling(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = null
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addTextChangedListener(simpleWatcher { if (!dirty) { dirty = true; invalidateOptionsMenu() } })
        }
        textEditor = e
        root.addView(e, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun showSegments(d: EditableDoc) {
        root.removeAllViews()
        val rows = ArrayList<Any>()   // String = group header, Int = segment index
        var lastGroup: String? = null
        for ((i, s) in d.segments.withIndex()) {
            if (s.group != lastGroup) { rows += groupTitle(s.group); lastGroup = s.group }
            rows += i
        }
        val rv = RecyclerView(this)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = SegmentAdapter(rows, d)
        rv.setPadding(0, 0, 0, dp(80)); rv.clipToPadding = false
        root.addView(rv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        supportActionBar?.subtitle = getString(R.string.edit_hint)
    }

    private fun groupTitle(g: String): String {
        val (type, arg) = g.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        return when (type) {
            "document" -> getString(R.string.edit_group_document)
            "header" -> getString(R.string.edit_group_header)
            "footer" -> getString(R.string.edit_group_footer)
            "notes" -> if (arg.isEmpty()) getString(R.string.edit_group_notes) else getString(R.string.edit_group_slide_notes, arg)
            "slide" -> getString(R.string.edit_group_slide, arg)
            "sheet" -> getString(R.string.edit_group_sheet, arg)
            else -> g
        }
    }

    private inner class SegmentAdapter(val rows: List<Any>, val d: EditableDoc) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        inner class Header(val tv: TextView) : RecyclerView.ViewHolder(tv)
        inner class Field(val box: LinearLayout, val label: TextView, val edit: EditText) : RecyclerView.ViewHolder(box) {
            var index = -1
            val watcher = simpleWatcher { s ->
                if (index >= 0 && values[index] != s) {
                    values[index] = s
                    if (!dirty) { dirty = true; invalidateOptionsMenu() }
                }
            }
        }

        override fun getItemViewType(position: Int) = if (rows[position] is String) 0 else 1
        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == 0) {
                return Header(TextView(parent.context).apply {
                    textSize = 13f; alpha = 0.75f; setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(dp(16), dp(18), dp(16), dp(4))
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                })
            }
            val box = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(2), dp(12), dp(2))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val label = TextView(parent.context).apply { textSize = 11f; alpha = 0.6f; setPadding(dp(4), dp(4), dp(4), 0) }
            val edit = EditText(parent.context).apply {
                textSize = 15f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                minHeight = dp(44)
            }
            box.addView(label); box.addView(edit)
            return Field(box, label, edit).also { edit.addTextChangedListener(it.watcher) }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            if (holder is Header) { holder.tv.text = row as String; return }
            holder as Field
            val i = row as Int
            val seg = d.segments[i]
            holder.index = -1   // setText below must not count as an edit
            holder.edit.setText(values[i])
            holder.edit.isEnabled = seg.editable
            holder.label.text = when {
                !seg.editable -> getString(R.string.edit_formula, seg.label)
                seg.label.isNotEmpty() -> seg.label
                else -> ""
            }
            holder.label.visibility = if (holder.label.text.isEmpty()) View.GONE else View.VISIBLE
            holder.index = i
        }
    }

    private fun simpleWatcher(on: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = on(s?.toString() ?: "")
    }

    // ---------------------------------------------------------------------------------- save ----

    private fun canReplace(): Boolean = source != null

    private fun askSave() {
        if (saving) return
        currentFocus?.clearFocus()
        val options = ArrayList<Pair<String, () -> Unit>>()
        if (canReplace()) options += getString(R.string.save_replace) to { save(source!!, replacing = true) }
        options += getString(R.string.save_copy) to {
            val ext = Scanner.extensionOf(name)
            val base = if (ext.isEmpty()) name else name.dropLast(ext.length + 1)
            createCopy.launch(getString(R.string.edited_name, base) + if (ext.isEmpty()) "" else ".$ext")
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.save)
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun save(target: Uri, replacing: Boolean) {
        val f = file ?: return
        saving = true
        lifecycleScope.launch {
            val out = FileAccess.newTempFile(this@EditorActivity)
            try {
                withContext(Dispatchers.IO) {
                    val d = doc
                    if (d != null) {
                        val changes = HashMap<Int, String>()
                        for (i in values.indices) if (values[i] != d.segments[i].text) changes[i] = values[i]
                        d.save(changes, out)
                    } else {
                        out.writeText(textEditor?.text?.toString() ?: originalText, Charsets.UTF_8)
                    }
                    write(out, target)
                    // The edited version becomes the new starting point.
                    out.copyTo(f, overwrite = true)
                }
                dirty = false
                if (doc != null) {
                    // Reload so the next save compares against what is now on disk.
                    val nd = withContext(Dispatchers.Default) { EditableDoc.load(f, kind) }
                    doc = nd
                    values = Array(nd.segments.size) { nd.segments[it].text }
                    (root.getChildAt(0) as? RecyclerView)?.adapter = null
                    showSegments(nd)
                }
                invalidateOptionsMenu()
                Toast.makeText(this@EditorActivity, R.string.saved, Toast.LENGTH_SHORT).show()
                if (replacing) setResult(RESULT_OK)
            } catch (e: SecurityException) {
                saveFailed(replacing)
            } catch (e: Exception) {
                saveFailed(replacing)
            } finally {
                out.delete()
                saving = false
            }
        }
    }

    private fun saveFailed(replacing: Boolean) {
        val b = AlertDialog.Builder(this).setMessage(if (replacing) R.string.save_replace_failed else R.string.save_failed)
        if (replacing) b.setPositiveButton(R.string.save_copy) { _, _ ->
            val ext = Scanner.extensionOf(name)
            val base = if (ext.isEmpty()) name else name.dropLast(ext.length + 1)
            createCopy.launch(getString(R.string.edited_name, base) + if (ext.isEmpty()) "" else ".$ext")
        }
        b.setNegativeButton(android.R.string.cancel, null).show()
    }

    /** Copies [data] to [target]: a content:// document, or a shared-storage file:// path. */
    private fun write(data: File, target: Uri) {
        when (target.scheme) {
            ContentResolver.SCHEME_CONTENT -> {
                if (target.authority?.startsWith(packageName) == true) throw SecurityException("own provider")
                contentResolver.openOutputStream(target, "wt")?.use { o -> data.inputStream().use { it.copyTo(o) } }
                    ?: throw IllegalStateException("no stream")
            }
            ContentResolver.SCHEME_FILE -> {
                val safe = FileAccess.validate(this, target)   // never inside the app's private folders
                val dest = File(safe.path!!)
                val tmp = File(dest.parentFile, ".${dest.name}.saving")
                data.copyTo(tmp, overwrite = true)
                if (!tmp.renameTo(dest)) { tmp.delete(); throw IllegalStateException("rename") }
            }
            else -> throw SecurityException("scheme")
        }
    }

    // ---------------------------------------------------------------------------------- menu ----

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (doc != null || textEditor != null) {
            menu.add(0, 1, 0, R.string.save).setIcon(R.drawable.ic_save)
                .setEnabled(dirty)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> { confirmLeave(); return true }
            1 -> { askSave(); return true }
        }
        return super.onOptionsItemSelected(item)
    }

    private fun confirmLeave() {
        if (!dirty) { finish(); return }
        AlertDialog.Builder(this)
            .setMessage(R.string.discard_changes)
            .setPositiveButton(R.string.save) { _, _ -> askSave() }
            .setNegativeButton(R.string.discard) { _, _ -> finish() }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) file?.delete()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}

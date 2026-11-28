package app.exotomp4

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max

private const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT

class MainActivity : Activity() {

    companion object {
        const val REQ_CONV_SRC = 1
        const val REQ_CONV_DST = 2
        const val REQ_VIDEO = 3
        const val REQ_AUDIO = 4
        const val REQ_MAN_DST = 5
        const val REQ_AUTO_SRC = 6
        const val REQ_AUTO_DST = 7
    }

    private val keyFor = mapOf(
        REQ_CONV_SRC to "conv_src",
        REQ_CONV_DST to "conv_dst",
        REQ_MAN_DST to "man_dst",
        REQ_AUTO_SRC to "auto_src",
        REQ_AUTO_DST to "auto_dst"
    )
    private val prefs by lazy { getSharedPreferences("exo", MODE_PRIVATE) }
    private val pathViews = HashMap<String, TextView>()

    private var running = false
    private var deleteExo = false
    private var tol = 1
    private var mVideo: Tap? = null
    private var mAudio: Tap? = null
    private var manualWarn = ""

    private lateinit var scroll: ScrollView
    private lateinit var panels: List<View>
    private lateinit var tabs: List<TextView>
    private lateinit var vSlot: Slot
    private lateinit var aSlot: Slot
    private lateinit var noteView: TextView

    private class Slot(val card: LinearLayout, val name: TextView, val dur: TextView)

    // ------------------------------------------------------------------ avvio

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tol = prefs.getInt("tol", 1)

        val root = vbox()
        root.setPadding(dp(16), dp(20), dp(16), dp(28))

        val title = tv("Da exo a MP4", 20f, bold = true)
        title.gravity = Gravity.CENTER
        root.addView(title)

        val tabRow = LinearLayout(this)
        tabRow.background = box(c(R.color.fill2), null, 10)
        tabRow.setPadding(dp(3), dp(3), dp(3), dp(3))
        val names = listOf("Converti", "Manuale", "Automatico")
        tabs = names.mapIndexed { i, n ->
            val t = tv(n, 13f)
            t.gravity = Gravity.CENTER
            t.setOnClickListener { selectTab(i) }
            t
        }
        for (t in tabs) tabRow.addView(t, LinearLayout.LayoutParams(0, dp(34), 1f))
        root.addv(tabRow, 14)

        panels = listOf(buildConvert(), buildManual(), buildAuto())
        for (p in panels) root.addv(p, 12)
        selectTab(0)

        scroll = ScrollView(this)
        scroll.setBackgroundColor(c(R.color.bg))
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun selectTab(i: Int) {
        for ((j, p) in panels.withIndex()) p.visibility = if (i == j) View.VISIBLE else View.GONE
        for ((j, t) in tabs.withIndex()) {
            val on = i == j
            t.background = if (on) box(c(R.color.surface), null, 8) else null
            t.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    // ------------------------------------------------------------------ pannelli

    private fun buildConvert(): View {
        val panel = vbox()
        panel.addView(folderCard("Cartella con i file .exo", "conv_src", REQ_CONV_SRC))
        panel.addv(folderCard("Cartella di destinazione", "conv_dst", REQ_CONV_DST))

        val sw = card()
        sw.orientation = LinearLayout.HORIZONTAL
        sw.gravity = Gravity.CENTER_VERTICAL
        sw.addView(tv("Elimina i .exo dopo la conversione", 14f), LinearLayout.LayoutParams(0, WRAP, 1f))
        val toggle = Switch(this)
        toggle.setOnCheckedChangeListener { _, checked -> deleteExo = checked }
        sw.addView(toggle)
        panel.addv(sw)
        panel.addv(
            tv("I .exo che non si possono convertire in MP4 vengono sempre eliminati.", 12f, c(R.color.text2)),
            6
        )

        val run = RunView()
        val btn = button("Unisci e converti", true) {}
        btn.setOnClickListener {
            if (running) return@setOnClickListener
            val s = uriPref("conv_src")
            val d = uriPref("conv_dst")
            if (s == null || d == null) {
                run.clear()
                run.add(Item(WARN, 1, "Scegli entrambe le cartelle", ""))
                return@setOnClickListener
            }
            startJob(run, btn) {
                Engine.convert(contentResolver, s, d, deleteExo,
                    { t, p -> ui { run.show(t, p) } },
                    { it2 -> ui { run.add(it2) } })
            }
        }
        panel.addv(btn)
        panel.addv(run.root)
        return panel
    }

    private fun buildManual(): View {
        val panel = vbox()
        vSlot = slot("File video", REQ_VIDEO)
        aSlot = slot("File audio", REQ_AUDIO)
        panel.addView(vSlot.card)
        panel.addv(aSlot.card)

        noteView = tv("", 12f)
        panel.addv(noteView, 10)
        panel.addv(folderCard("Cartella di destinazione", "man_dst", REQ_MAN_DST), 10)

        val run = RunView()
        val btn = button("Unisci video e audio", true) {}
        btn.setOnClickListener {
            if (running) return@setOnClickListener
            val v = mVideo
            val a = mAudio
            val d = uriPref("man_dst")
            if (v == null || a == null) {
                manualWarn = "Scegli prima sia il video sia l'audio."
                refreshManual()
                return@setOnClickListener
            }
            if (d == null) {
                manualWarn = "Scegli la cartella di destinazione."
                refreshManual()
                return@setOnClickListener
            }
            manualWarn = ""
            refreshManual()
            startJob(run, btn) {
                val outName = "${baseName(v.name)}+${baseName(a.name)}.MP4"
                ui { run.show("Unisco video e audio", 0) }
                val res = Engine.mux(contentResolver, v.uri, a.uri, d, outName) { pct ->
                    ui { run.show("Unisco video e audio", pct) }
                }
                ui {
                    if (res.err == null) {
                        run.show("Finito", 100)
                        run.add(Item(CHECK, 0, outName, "video e audio uniti\n${res.info}"))
                    } else {
                        run.add(Item(WARN, 1, outName, "${res.err}\n${res.info}"))
                    }
                }
            }
        }
        panel.addv(btn)
        panel.addv(run.root)
        refreshManual()
        return panel
    }

    private fun buildAuto(): View {
        val panel = vbox()
        panel.addView(folderCard("Cartella con gli MP4 convertiti", "auto_src", REQ_AUTO_SRC))
        panel.addv(folderCard("Cartella di destinazione", "auto_dst", REQ_AUTO_DST))

        val tolCard = card()
        tolCard.addView(tv("Tolleranza durata", 13f, c(R.color.text2)))
        val tolVal = tv("$tol s", 18f, bold = true)
        tolVal.gravity = Gravity.CENTER
        val minus = button("\u2212", false) {
            if (tol > 0) {
                tol--
                prefs.edit().putInt("tol", tol).apply()
                tolVal.text = "$tol s"
            }
        }
        val plus = button("+", false) {
            if (tol < 10) {
                tol++
                prefs.edit().putInt("tol", tol).apply()
                tolVal.text = "$tol s"
            }
        }
        val tolRow = LinearLayout(this)
        tolRow.gravity = Gravity.CENTER_VERTICAL
        tolRow.addView(minus, LinearLayout.LayoutParams(dp(56), WRAP))
        tolRow.addView(tolVal, LinearLayout.LayoutParams(0, WRAP, 1f))
        tolRow.addView(plus, LinearLayout.LayoutParams(dp(56), WRAP))
        tolCard.addv(tolRow, 8)
        tolCard.addv(
            tv("Video e audio si abbinano se la durata differisce al massimo di questo valore.", 12f, c(R.color.text2)),
            8
        )
        panel.addv(tolCard)

        val run = RunView()
        val btn = button("Cerca coppie e unisci", true) {}
        btn.setOnClickListener {
            if (running) return@setOnClickListener
            val s = uriPref("auto_src")
            val d = uriPref("auto_dst")
            if (s == null || d == null) {
                run.clear()
                run.add(Item(WARN, 1, "Scegli entrambe le cartelle", ""))
                return@setOnClickListener
            }
            val t = tol
            startJob(run, btn) {
                Engine.auto(contentResolver, s, d, t,
                    { text, p -> ui { run.show(text, p) } },
                    { it2 -> ui { run.add(it2) } })
            }
        }
        panel.addv(btn)
        panel.addv(run.root)
        panel.addv(
            tv(
                "Dopo un'unione riuscita i due file singoli vengono eliminati.\n" +
                    "Tocca una riga con la freccia per abbinarla a mano.",
                12f, c(R.color.text2)
            ),
            10
        )
        return panel
    }

    // ------------------------------------------------------------------ modalità manuale

    private fun slot(title: String, req: Int): Slot {
        val card = card()
        card.addView(tv(title, 13f, c(R.color.text2)))
        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        val name = tv("", 13f)
        name.maxLines = 1
        name.ellipsize = TextUtils.TruncateAt.MIDDLE
        row.addView(name, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(button("Scegli", false) { pickFile(req) })
        card.addv(row, 8)
        val dur = tv("", 12f, c(R.color.text2))
        card.addv(dur, 6)
        return Slot(card, name, dur)
    }

    private fun fillSlot(s: Slot, t: Tap?, otherSet: Boolean) {
        if (t != null) {
            s.name.text = t.name
            s.name.setTextColor(c(R.color.text))
            s.dur.text = if (t.seconds > 0) "Durata ${durFmt(t.seconds, t.format)}"
            else if (t.format.isNotEmpty()) "Durata non disponibile · ${t.format}"
            else "Durata non disponibile"
            s.card.background = box(c(R.color.surface), c(R.color.border), 12)
        } else {
            s.name.text = "Nessun file scelto"
            s.name.setTextColor(c(R.color.muted))
            s.dur.text = ""
            val stroke = if (otherSet) c(R.color.accent) else c(R.color.border)
            s.card.background = box(c(R.color.surface), stroke, 12)
        }
    }

    private fun refreshManual() {
        val v = mVideo
        val a = mAudio
        fillSlot(vSlot, v, a != null)
        fillSlot(aSlot, a, v != null)
        var text = ""
        var color = c(R.color.warning)
        if (manualWarn.isNotEmpty()) {
            text = manualWarn
        } else if (v != null && a == null) {
            text = "Scegli l'audio da abbinare a ${v.name}."
            if (v.hint.isNotEmpty()) text += "\n${v.hint}"
            color = c(R.color.accent)
        } else if (a != null && v == null) {
            text = "Scegli il video da abbinare a ${a.name}."
            if (a.hint.isNotEmpty()) text += "\n${a.hint}"
            color = c(R.color.accent)
        } else if (v != null && a != null && abs(v.seconds - a.seconds) >= 1) {
            text = "Durate diverse: il file finale dura quanto il più lungo."
        }
        noteView.text = text
        noteView.setTextColor(color)
        noteView.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun openManual(t: Tap) {
        if (t.isVideo) {
            mVideo = t
            mAudio = null
        } else {
            mAudio = t
            mVideo = null
        }
        manualWarn = ""
        refreshManual()
        selectTab(1)
        scroll.scrollTo(0, 0)
    }

    private fun setManualFile(isVideo: Boolean, uri: Uri) {
        Thread {
            val name = Engine.displayName(contentResolver, uri) ?: "file"
            val p = Engine.probe(contentResolver, uri)
            ui {
                val sec = p?.seconds ?: 0
                val f = p?.format ?: ""
                if (isVideo) mVideo = Tap(uri, name, sec, true, "", f) else mAudio = Tap(uri, name, sec, false, "", f)
                manualWarn = when {
                    p == null -> "Non riesco a leggere $name."
                    isVideo && !p.hasVideo -> "$name non contiene una traccia video."
                    !isVideo && !p.hasAudio -> "$name non contiene una traccia audio."
                    else -> ""
                }
                refreshManual()
            }
        }.start()
    }

    // ------------------------------------------------------------------ selettori di sistema

    private fun pickFolder(req: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        i.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        startActivityForResult(i, req)
    }

    private fun pickFile(req: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        startActivityForResult(i, req)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        if (requestCode == REQ_VIDEO || requestCode == REQ_AUDIO) {
            setManualFile(requestCode == REQ_VIDEO, uri)
            return
        }
        val key = keyFor[requestCode] ?: return
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (ignored: Exception) {
        }
        prefs.edit().putString(key, uri.toString()).apply()
        pathViews[key]?.text = folderLabel(uri.toString())
    }

    private fun uriPref(key: String): Uri? = prefs.getString(key, null)?.let { Uri.parse(it) }

    private fun folderLabel(s: String?): String {
        if (s == null) return "Nessuna cartella"
        return try {
            val id = DocumentsContract.getTreeDocumentId(Uri.parse(s))
            val path = if (id.contains(':')) id.substringAfter(':') else id
            if (path.isEmpty()) "Memoria interna" else path
        } catch (e: Exception) {
            s
        }
    }

    // ------------------------------------------------------------------ lavori in background

    private fun ui(f: () -> Unit) {
        runOnUiThread { f() }
    }

    private fun startJob(run: RunView, btn: Button, job: () -> Unit) {
        if (running) return
        running = true
        btn.isEnabled = false
        run.clear()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread {
            try {
                job()
            } catch (e: Exception) {
                ui { run.add(Item(WARN, 1, "Errore", e.message ?: e.javaClass.simpleName)) }
            }
            ui {
                running = false
                btn.isEnabled = true
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }.start()
    }

    /** Barra di avanzamento + elenco dei risultati. */
    private inner class RunView {
        val root = vbox()
        private val label = tv("", 13f, c(R.color.text2))
        private val pct = tv("", 13f, bold = true)
        private val bar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal)
        private val list = vbox()

        init {
            bar.max = 100
            bar.progressTintList = ColorStateList.valueOf(c(R.color.accent))
            bar.progressBackgroundTintList = ColorStateList.valueOf(c(R.color.fill2))
            list.background = box(c(R.color.surface), c(R.color.border), 12)

            val top = LinearLayout(this@MainActivity)
            top.addView(label, LinearLayout.LayoutParams(0, WRAP, 1f))
            top.addView(pct)
            root.addView(top)
            val lp = LinearLayout.LayoutParams(MATCH, dp(10))
            lp.topMargin = dp(6)
            root.addView(bar, lp)
            root.addv(list, 10)
            root.visibility = View.GONE
        }

        fun clear() {
            list.removeAllViews()
            root.visibility = View.GONE
        }

        fun show(text: String, p: Int) {
            root.visibility = View.VISIBLE
            label.text = text
            pct.text = "$p%"
            bar.progress = p
        }

        fun add(item: Item) {
            root.visibility = View.VISIBLE
            if (list.childCount > 0) {
                val line = View(this@MainActivity)
                line.setBackgroundColor(c(R.color.border))
                list.addView(line, LinearLayout.LayoutParams(MATCH, 1))
            }
            val row = LinearLayout(this@MainActivity)
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(12), dp(10), dp(12), dp(10))
            val toneColor = when (item.tone) {
                0 -> R.color.success
                1 -> R.color.warning
                3 -> R.color.accent
                else -> R.color.muted
            }
            val lead = tv(item.lead, 16f, c(toneColor))
            lead.minWidth = dp(34)
            row.addView(lead)

            val mid = vbox()
            mid.addView(tv(item.title, 14f))
            if (item.sub.isNotEmpty()) mid.addView(tv(item.sub, 12f, c(R.color.text2)))
            row.addView(mid, LinearLayout.LayoutParams(0, WRAP, 1f))

            val tap = item.tap
            if (tap != null) {
                row.addView(tv("\u203A", 20f, c(R.color.muted)))
                row.setOnClickListener { openManual(tap) }
            }
            list.addView(row)
        }
    }

    // ------------------------------------------------------------------ piccoli attrezzi grafici

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun c(id: Int): Int = getColor(id)

    private fun vbox(): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        return l
    }

    private fun LinearLayout.addv(v: View, topDp: Int = 12): View {
        val lp = LinearLayout.LayoutParams(MATCH, WRAP)
        lp.topMargin = dp(topDp)
        addView(v, lp)
        return v
    }

    private fun box(fill: Int, stroke: Int?, radiusDp: Int): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(fill)
        g.cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) g.setStroke(max(1, dp(1) / 2), stroke)
        return g
    }

    private fun card(): LinearLayout {
        val l = vbox()
        l.background = box(c(R.color.surface), c(R.color.border), 12)
        l.setPadding(dp(12), dp(12), dp(12), dp(12))
        return l
    }

    private fun tv(text: CharSequence, sp: Float = 14f, color: Int = c(R.color.text), bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = sp
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        return t
    }

    private fun button(label: String, primary: Boolean, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.textSize = 14f
        b.stateListAnimator = null
        b.minHeight = 0
        b.minWidth = 0
        b.minimumHeight = dp(if (primary) 46 else 40)
        b.minimumWidth = 0
        if (primary) {
            b.setTextColor(c(R.color.on_primary))
            b.background = box(c(R.color.primary), null, 10)
        } else {
            b.setTextColor(c(R.color.text))
            b.background = box(c(R.color.surface), c(R.color.border_strong), 10)
        }
        b.setOnClickListener { onClick() }
        return b
    }

    private fun folderCard(title: String, key: String, req: Int): LinearLayout {
        val card = card()
        card.addView(tv(title, 13f, c(R.color.text2)))
        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        val path = tv(folderLabel(prefs.getString(key, null)), 13f)
        path.maxLines = 1
        path.ellipsize = TextUtils.TruncateAt.MIDDLE
        pathViews[key] = path
        row.addView(path, LinearLayout.LayoutParams(0, WRAP, 1f))
        row.addView(button("Scegli", false) { pickFolder(req) })
        card.addv(row, 8)
        return card
    }
}

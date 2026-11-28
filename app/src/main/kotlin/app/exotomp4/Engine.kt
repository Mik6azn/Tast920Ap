package app.exotomp4

import android.content.ContentResolver
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

const val FILM = "\uD83C\uDF9E\uFE0F"
const val NOTE = "\uD83C\uDFB5"
const val CHECK = "\u2713"
const val WARN = "\u26A0"

data class Doc(val name: String, val size: Long, val uri: Uri)

data class Probe(val hasVideo: Boolean, val hasAudio: Boolean, val videoUs: Long, val audioUs: Long) {
    val kind: String
        get() = if (hasVideo && hasAudio) "both" else if (hasVideo) "video" else if (hasAudio) "audio" else "none"

    val seconds: Int
        get() {
            val us = when (kind) {
                "video" -> videoUs
                "audio" -> audioUs
                else -> max(videoUs, audioUs)
            }
            return (us / 1_000_000.0).roundToInt()
        }
}

/** File da portare nella modalità manuale. */
data class Tap(val uri: Uri, val name: String, val seconds: Int, val isVideo: Boolean, val hint: String = "")

/** Una riga dell'elenco dei risultati. tone: 0 ok, 1 avviso, 2 neutro, 3 evidenziato. */
data class Item(val lead: String, val tone: Int, val title: String, val sub: String, val tap: Tap? = null)

private class Entry(val doc: Doc, val sec: Int)

fun fmt(sec: Int): String =
    if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, (sec % 3600) / 60, sec % 60)
    else "%02d:%02d".format(sec / 60, sec % 60)

fun baseName(name: String): String = name.substringBeforeLast('.')

fun kindLabel(kind: String): String = when (kind) {
    "video" -> "$FILM solo video"
    "audio" -> "$NOTE solo audio"
    "both" -> "$FILM$NOTE video + audio"
    else -> "tipo non riconosciuto"
}

fun typeIcons(kind: String): String = when (kind) {
    "video" -> FILM
    "audio" -> NOTE
    "both" -> FILM + NOTE
    else -> "?"
}

object Engine {

    private val EXO = Regex("""^(.+)\.(\d+)\.(\d+)\.v\d+\.exo$""", RegexOption.IGNORE_CASE)

    private fun sortKey(name: String): Long = name.substringBefore('.').toLongOrNull() ?: Long.MAX_VALUE

    // ---------------------------------------------------------------- cartelle e file

    fun children(cr: ContentResolver, tree: Uri): List<Doc> {
        val out = ArrayList<Doc>()
        val parentId = DocumentsContract.getTreeDocumentId(tree)
        val query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE,
            Document.COLUMN_MIME_TYPE
        )
        cr.query(query, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val mime = c.getString(3) ?: ""
                if (mime == Document.MIME_TYPE_DIR) continue
                val id = c.getString(0) ?: continue
                val size = if (c.isNull(2)) 0L else c.getLong(2)
                out.add(Doc(c.getString(1) ?: "", size, DocumentsContract.buildDocumentUriUsingTree(tree, id)))
            }
        }
        return out
    }

    private fun walk(cr: ContentResolver, tree: Uri, parentId: String, depth: Int, out: MutableList<Doc>) {
        val query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE,
            Document.COLUMN_MIME_TYPE
        )
        val dirs = ArrayList<String>()
        cr.query(query, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val mime = c.getString(3) ?: ""
                if (mime == Document.MIME_TYPE_DIR) {
                    dirs.add(id)
                } else {
                    val size = if (c.isNull(2)) 0L else c.getLong(2)
                    out.add(Doc(c.getString(1) ?: "", size, DocumentsContract.buildDocumentUriUsingTree(tree, id)))
                }
            }
        }
        if (depth < 8) {
            for (id in dirs) walk(cr, tree, id, depth + 1, out)
        }
    }

    /** Tutti i file della cartella scelta e delle sue sottocartelle, come se fossero in un'unica cartella. */
    fun listAll(cr: ContentResolver, tree: Uri): List<Doc> {
        val out = ArrayList<Doc>()
        walk(cr, tree, DocumentsContract.getTreeDocumentId(tree), 0, out)
        return out
    }

    fun displayName(cr: ContentResolver, uri: Uri): String? =
        cr.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun sizeOf(cr: ContentResolver, uri: Uri): Long =
        cr.query(uri, arrayOf(Document.COLUMN_SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
        } ?: -1L

    private fun createFile(cr: ContentResolver, tree: Uri, name: String): Uri? {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val created: Uri? = try {
            DocumentsContract.createDocument(cr, parent, "video/mp4", name)
        } catch (e: Exception) {
            null
        }
        if (created == null) return null
        var uri: Uri = created
        // Alcuni provider cambiano l'estensione in minuscolo: la riporto come .MP4
        val shown = displayName(cr, uri)
        if (shown != null && shown != name) {
            try {
                val renamed = DocumentsContract.renameDocument(cr, uri, name)
                if (renamed != null) uri = renamed
            } catch (ignored: Exception) {
            }
        }
        return uri
    }

    private fun deleteDoc(cr: ContentResolver, uri: Uri) {
        try {
            DocumentsContract.deleteDocument(cr, uri)
        } catch (ignored: Exception) {
        }
    }

    private fun readHeader(cr: ContentResolver, uri: Uri): ByteArray? =
        cr.openInputStream(uri)?.use { ins ->
            val b = ByteArray(12)
            var n = 0
            while (n < b.size) {
                val r = ins.read(b, n, b.size - n)
                if (r < 0) break
                n += r
            }
            if (n == b.size) b else null
        }

    // ---------------------------------------------------------------- analisi dei file

    private fun durUs(f: MediaFormat): Long =
        if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L

    private fun scanDuration(ex: MediaExtractor, track: Int): Long {
        ex.selectTrack(track)
        var last = 0L
        while (true) {
            val t = ex.sampleTime
            if (t < 0) break
            last = t
            if (!ex.advance()) break
        }
        ex.unselectTrack(track)
        ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        return last
    }

    fun probe(cr: ContentResolver, uri: Uri): Probe? {
        val pfd = try {
            cr.openFileDescriptor(uri, "r")
        } catch (e: Exception) {
            null
        }
        if (pfd == null) return null
        val ex = MediaExtractor()
        try {
            ex.setDataSource(pfd.fileDescriptor)
            var v = false
            var a = false
            var vu = 0L
            var au = 0L
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                val isV = mime.startsWith("video/")
                val isA = mime.startsWith("audio/")
                if (!isV && !isA) continue
                var d = durUs(f)
                if (d <= 0L) d = scanDuration(ex, i)
                if (isV) {
                    v = true
                    vu = max(vu, d)
                } else {
                    a = true
                    au = max(au, d)
                }
            }
            return Probe(v, a, vu, au)
        } catch (e: Exception) {
            return null
        } finally {
            ex.release()
            try {
                pfd.close()
            } catch (ignored: Exception) {
            }
        }
    }

    // ---------------------------------------------------------------- modalità "Converti"

    private class Piece(val pos: Long, val ts: Long, val doc: Doc)
    private class Group(val key: String) {
        val pieces = ArrayList<Piece>()
    }
    private class Job(val label: String, val outName: String, val pieces: List<Piece>, val total: Long)

    fun convert(
        cr: ContentResolver, src: Uri, dst: Uri, deleteExo: Boolean,
        progress: (String, Int) -> Unit, item: (Item) -> Unit
    ) {
        val groups = LinkedHashMap<String, Group>()
        for (d in listAll(cr, src)) {
            if (!d.name.endsWith(".exo", true)) continue
            val m = EXO.matchEntire(d.name)
            if (m == null) {
                item(Item(WARN, 1, d.name, "nome non riconosciuto, ignorato"))
                continue
            }
            val key = m.groupValues[1]
            val g = groups.getOrPut(key) { Group(key) }
            g.pieces.add(Piece(m.groupValues[2].toLong(), m.groupValues[3].toLong(), d))
        }
        if (groups.isEmpty()) {
            item(Item(WARN, 1, "Nessun file .exo valido", "controlla la cartella scelta"))
            return
        }

        val jobs = ArrayList<Job>()
        for (g in groups.values.sortedWith(compareBy<Group>({ sortKey(it.key) }, { it.key }))) {
            val label = g.key
            // se ci sono due pezzi alla stessa posizione tengo il più recente
            val byPos = HashMap<Long, Piece>()
            for (p in g.pieces) {
                val old = byPos[p.pos]
                if (old == null || p.ts > old.ts) byPos[p.pos] = p
            }
            val ordered = byPos.values.sortedBy { it.pos }
            val head = ordered[0]
            if (head.pos != 0L) {
                item(Item(WARN, 1, label, "manca il pezzo iniziale"))
                continue
            }
            val header = readHeader(cr, head.doc.uri)
            if (header == null || String(header, 4, 4, Charsets.ISO_8859_1) != "ftyp") {
                item(Item(WARN, 1, label, "formato non MP4, saltato"))
                continue
            }
            var expected = 0L
            var gapAt = -1L
            for (p in ordered) {
                if (p.pos != expected) {
                    gapAt = expected
                    break
                }
                expected = p.pos + p.doc.size
            }
            if (gapAt >= 0L) {
                item(Item(WARN, 1, label, "buco nei dati a byte $gapAt, saltato"))
                continue
            }
            jobs.add(Job(label, "${g.key}.MP4", ordered, expected))
        }
        if (jobs.isEmpty()) {
            progress("Nessun video da creare", 100)
            return
        }

        val totalAll = max(1L, jobs.sumOf { it.total })
        var done = 0L
        val buf = ByteArray(1 shl 20)
        for ((i, job) in jobs.withIndex()) {
            val label = "File ${i + 1} di ${jobs.size}"
            progress(label, (done * 100 / totalAll).toInt())
            val outName = job.outName
            val out = createFile(cr, dst, outName)
            if (out == null) {
                item(Item(WARN, 1, outName, "non riesco a creare il file"))
                done += job.total
                continue
            }
            try {
                val os = cr.openOutputStream(out, "w") ?: throw IllegalStateException("scrittura non disponibile")
                os.use { o ->
                    for (p in job.pieces) {
                        val ins = cr.openInputStream(p.doc.uri) ?: throw IllegalStateException("lettura non disponibile")
                        ins.use { s ->
                            while (true) {
                                val n = s.read(buf)
                                if (n < 0) break
                                o.write(buf, 0, n)
                                done += n
                                progress(label, (done * 100 / totalAll).toInt())
                            }
                        }
                    }
                }
                val sizeOk = sizeOf(cr, out) == job.total
                val pr = probe(cr, out)
                val readable = pr != null && pr.kind != "none"
                val kind = if (pr != null) kindLabel(pr.kind) else "tipo non riconosciuto"
                var sub = "$kind · ${job.pieces.size} pezzi · ${"%.1f".format(job.total / 1048576.0)} MB"
                if (deleteExo) {
                    if (sizeOk && readable) {
                        for (p in job.pieces) deleteDoc(cr, p.doc.uri)
                        sub += " · .exo eliminati"
                    } else {
                        sub += " · .exo NON eliminati (controllo fallito)"
                    }
                }
                val good = sizeOk && readable
                item(Item(if (good) CHECK else WARN, if (good) 0 else 1, outName, sub))
            } catch (e: Exception) {
                deleteDoc(cr, out)
                item(Item(WARN, 1, outName, "errore: ${e.message ?: e.javaClass.simpleName}"))
            }
        }
        progress("Finito", 100)
    }

    // ---------------------------------------------------------------- modalità "Automatico"

    fun auto(
        cr: ContentResolver, src: Uri, dst: Uri, tol: Int,
        progress: (String, Int) -> Unit, item: (Item) -> Unit
    ) {
        val files = children(cr, src)
            .filter { it.name.endsWith(".mp4", true) }
            .sortedWith(compareBy<Doc>({ sortKey(it.name) }, { it.name }))
        if (files.isEmpty()) {
            item(Item(WARN, 1, "Nessun file .MP4", "controlla la cartella scelta"))
            return
        }

        val videos = ArrayList<Entry>()
        val audios = ArrayList<Entry>()
        val complete = ArrayList<Doc>()
        val unreadable = ArrayList<Doc>()
        for ((i, f) in files.withIndex()) {
            progress("Analizzo i file ${i + 1} di ${files.size}", i * 100 / files.size)
            val p = probe(cr, f.uri)
            if (p == null) {
                unreadable.add(f)
                continue
            }
            when (p.kind) {
                "video" -> videos.add(Entry(f, p.seconds))
                "audio" -> audios.add(Entry(f, p.seconds))
                "both" -> complete.add(f)
                else -> unreadable.add(f)
            }
        }

        // Elenco "nome (durata)" dei file indicati
        fun nameList(es: List<Entry>): String = es.joinToString(", ") { "${it.doc.name} (${fmt(it.sec)})" }

        // Il file più vicino come durata, anche fuori tolleranza
        fun closest(target: Int, pool: List<Entry>): String {
            val best = pool.minByOrNull { abs(it.sec - target) } ?: return ""
            val diff = best.sec - target
            val sign = if (diff >= 0) "+" else "\u2212"
            return "il più vicino è ${best.doc.name} (${fmt(best.sec)}, $sign${abs(diff)} s)"
        }

        class Open(val e: Entry, val isVideo: Boolean, val sub: String, val hint: String, val tone: Int)

        val pairs = ArrayList<Pair<Entry, Entry>>()
        val open = ArrayList<Open>()
        val vCand = videos.map { v -> audios.filter { abs(it.sec - v.sec) <= tol } }
        val aCand = audios.map { a -> videos.filter { abs(a.sec - it.sec) <= tol } }
        val pairedAudio = HashSet<Int>()
        for ((i, v) in videos.withIndex()) {
            val cand = vCand[i]
            if (cand.size == 1 && aCand[audios.indexOf(cand[0])].size == 1) {
                pairs.add(Pair(v, cand[0]))
                pairedAudio.add(audios.indexOf(cand[0]))
            }
        }
        for ((i, v) in videos.withIndex()) {
            val cand = vCand[i]
            if (cand.size == 1 && pairedAudio.contains(audios.indexOf(cand[0]))) continue
            if (cand.isEmpty()) {
                val near = closest(v.sec, audios)
                val sub = if (near.isEmpty()) "nessun audio abbinabile" else "nessun audio compatibile · $near"
                open.add(Open(v, true, sub, near.replaceFirstChar { it.uppercase() }, 2))
            } else {
                val names = nameList(cand)
                val others = cand.flatMap { a -> aCand[audios.indexOf(a)] }.filter { it !== v }.distinct()
                var sub = if (cand.size == 1) "audio compatibile: $names" else "audio compatibili: $names"
                if (others.isNotEmpty()) sub += " · conteso con ${others.joinToString(", ") { it.doc.name }}"
                open.add(Open(v, true, sub, "Compatibili: $names", 1))
            }
        }
        for ((j, a) in audios.withIndex()) {
            if (pairedAudio.contains(j)) continue
            val cand = aCand[j]
            if (cand.isEmpty()) {
                val near = closest(a.sec, videos)
                val sub = if (near.isEmpty()) "nessun video abbinabile" else "nessun video compatibile · $near"
                open.add(Open(a, false, sub, near.replaceFirstChar { it.uppercase() }, 2))
            } else {
                val names = nameList(cand)
                val sub = if (cand.size == 1) "video compatibile: $names" else "video compatibili: $names"
                open.add(Open(a, false, sub, "Compatibili: $names", 1))
            }
        }

        for ((i, pr) in pairs.withIndex()) {
            val v = pr.first
            val a = pr.second
            val label = "Coppia ${i + 1} di ${pairs.size}"
            progress(label, i * 100 / pairs.size)
            val outName = "${baseName(v.doc.name)}+${baseName(a.doc.name)}.MP4"
            val err = mux(cr, v.doc.uri, a.doc.uri, dst, outName) { pct ->
                progress(label, (i * 100 + pct) / pairs.size)
            }
            val title = "${v.doc.name} + ${a.doc.name}"
            if (err == null) {
                val d = fmt(v.sec) + if (v.sec != a.sec) " / " + fmt(a.sec) else ""
                item(Item(CHECK, 0, title, d))
            } else {
                item(Item(WARN, 1, title, err))
            }
        }
        progress(if (pairs.isEmpty()) "Nessuna coppia trovata" else "Finito", 100)

        for (o in open.sortedBy { it.tone }) {
            val lead = if (o.isVideo) FILM else NOTE
            val title = "${o.e.doc.name} (${fmt(o.e.sec)})"
            item(Item(lead, o.tone, title, o.sub, Tap(o.e.doc.uri, o.e.doc.name, o.e.sec, o.isVideo, o.hint)))
        }
        for (d in complete) {
            item(Item(FILM + NOTE, 2, d.name, "completo, escluso"))
        }
        for (d in unreadable) {
            item(Item(WARN, 1, d.name, "file non leggibile"))
        }
    }

    // ---------------------------------------------------------------- unione video + audio

    private fun findTrack(ex: MediaExtractor, prefix: String): Int {
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }

    private fun sizeHint(f: MediaFormat): Int =
        if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0

    /** Unisce la traccia video di un file con la traccia audio di un altro, senza ricodificare. */
    fun mux(
        cr: ContentResolver, videoUri: Uri, audioUri: Uri, dst: Uri, outName: String,
        onPct: (Int) -> Unit
    ): String? {
        val holder = arrayOfNulls<Uri>(1)
        val err: String? = try {
            muxCore(cr, videoUri, audioUri, dst, outName, holder, onPct)
        } catch (e: IllegalArgumentException) {
            "codec non supportato da questo telefono (${e.message})"
        } catch (e: Exception) {
            "errore: ${e.message ?: e.javaClass.simpleName}"
        }
        val created = holder[0]
        if (err != null && created != null) deleteDoc(cr, created)
        return err
    }

    private fun muxCore(
        cr: ContentResolver, videoUri: Uri, audioUri: Uri, dst: Uri, outName: String,
        holder: Array<Uri?>, onPct: (Int) -> Unit
    ): String? {
        val vp = cr.openFileDescriptor(videoUri, "r") ?: return "non riesco ad aprire il video"
        val ap = cr.openFileDescriptor(audioUri, "r")
        if (ap == null) {
            vp.close()
            return "non riesco ad aprire l'audio"
        }
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        var outPfd: ParcelFileDescriptor? = null
        var muxer: MediaMuxer? = null
        try {
            vEx.setDataSource(vp.fileDescriptor)
            aEx.setDataSource(ap.fileDescriptor)
            val vi = findTrack(vEx, "video/")
            val ai = findTrack(aEx, "audio/")
            if (vi < 0) return "nel file video non c'è una traccia video"
            if (ai < 0) return "nel file audio non c'è una traccia audio"
            vEx.selectTrack(vi)
            aEx.selectTrack(ai)
            val vf = vEx.getTrackFormat(vi)
            val af = aEx.getTrackFormat(ai)

            val out = createFile(cr, dst, outName) ?: return "non riesco a creare il file"
            holder[0] = out
            val pfdOut = cr.openFileDescriptor(out, "rw") ?: return "non riesco a scrivere il file"
            outPfd = pfdOut

            val m = MediaMuxer(pfdOut.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            if (vf.containsKey(MediaFormat.KEY_ROTATION)) {
                m.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
            }
            val vTrack = m.addTrack(vf)
            val aTrack = m.addTrack(af)
            m.start()

            val buf = ByteBuffer.allocate(max(4 shl 20, max(sizeHint(vf), sizeHint(af))))
            val info = MediaCodec.BufferInfo()
            val totalUs = max(durUs(vf), durUs(af))
            var lastPct = -1
            var vT = vEx.sampleTime
            var aT = aEx.sampleTime
            while (vT >= 0 || aT >= 0) {
                val useV = vT >= 0 && (aT < 0 || vT <= aT)
                val ex = if (useV) vEx else aEx
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) {
                    if (useV) vT = -1 else aT = -1
                    continue
                }
                val t = ex.sampleTime
                val flags =
                    if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_SYNC_FRAME else 0
                info.set(0, size, t, flags)
                m.writeSampleData(if (useV) vTrack else aTrack, buf, info)
                ex.advance()
                if (useV) vT = ex.sampleTime else aT = ex.sampleTime
                if (totalUs > 0) {
                    val pct = min(100L, t * 100 / totalUs).toInt()
                    if (pct != lastPct) {
                        lastPct = pct
                        onPct(pct)
                    }
                }
            }
            m.stop()
            onPct(100)
            return null
        } finally {
            try {
                muxer?.release()
            } catch (ignored: Exception) {
            }
            try {
                outPfd?.close()
            } catch (ignored: Exception) {
            }
            vEx.release()
            aEx.release()
            try {
                vp.close()
            } catch (ignored: Exception) {
            }
            try {
                ap.close()
            } catch (ignored: Exception) {
            }
        }
    }
}

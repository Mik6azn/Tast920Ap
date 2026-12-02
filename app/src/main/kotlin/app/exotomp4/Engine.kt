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
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

const val FILM = "\uD83C\uDF9E\uFE0F"
const val NOTE = "\uD83C\uDFB5"
const val CHECK = "\u2713"
const val WARN = "\u26A0"
const val TRASH = "\uD83D\uDDD1\uFE0F"

data class Doc(val name: String, val size: Long, val uri: Uri)

data class Probe(
    val hasVideo: Boolean, val hasAudio: Boolean, val videoUs: Long, val audioUs: Long,
    val videoFmt: String = "", val audioFmt: String = ""
) {
    /** Formato leggibile, es. "H.264 1920×1080 + AAC 44,1 kHz 2 ch". */
    val format: String
        get() = listOf(videoFmt, audioFmt).filter { it.isNotEmpty() }.joinToString(" + ")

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
data class Tap(
    val uri: Uri, val name: String, val seconds: Int, val isVideo: Boolean,
    val hint: String = "", val format: String = ""
)

/** Una riga dell'elenco dei risultati. tone: 0 ok, 1 avviso, 2 neutro, 3 evidenziato. */
data class Item(val lead: String, val tone: Int, val title: String, val sub: String, val tap: Tap? = null)

private class Entry(val doc: Doc, val sec: Int, val format: String = "")

/** Nome breve del codec. */
fun codecName(mime: String): String = when (mime) {
    "video/avc" -> "H.264"
    "video/hevc" -> "H.265"
    "video/x-vnd.on2.vp8" -> "VP8"
    "video/x-vnd.on2.vp9" -> "VP9"
    "video/av01" -> "AV1"
    "video/mp4v-es" -> "MPEG-4"
    "audio/mp4a-latm" -> "AAC"
    "audio/opus" -> "Opus"
    "audio/vorbis" -> "Vorbis"
    "audio/mpeg" -> "MP3"
    "audio/ac3" -> "AC-3"
    "audio/eac3" -> "E-AC-3"
    "audio/flac" -> "FLAC"
    else -> mime
}

/** Riga "durata · formato" per un file. */
fun durFmt(sec: Int, format: String): String {
    val d = if (sec > 0) fmt(sec) else "durata ?"
    return if (format.isEmpty()) d else "$d · $format"
}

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
        ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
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
            var vFmt = ""
            var aFmt = ""
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                val isV = mime.startsWith("video/")
                val isA = mime.startsWith("audio/")
                if (!isV && !isA) continue
                var d = durUs(f)
                if (d <= 0L) d = scanDuration(ex, i)
                if (isV) {
                    if (!v) {
                        val w = if (f.containsKey(MediaFormat.KEY_WIDTH)) f.getInteger(MediaFormat.KEY_WIDTH) else 0
                        val h = if (f.containsKey(MediaFormat.KEY_HEIGHT)) f.getInteger(MediaFormat.KEY_HEIGHT) else 0
                        vFmt = codecName(mime) + if (w > 0 && h > 0) " ${w}\u00D7$h" else ""
                    }
                    v = true
                    vu = max(vu, d)
                } else {
                    if (!a) {
                        val rate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                        val ch = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                        aFmt = codecName(mime) +
                            (if (rate > 0) " " + String.format(java.util.Locale.US, "%.1f", rate / 1000.0).replace(".0", "").replace('.', ',') + " kHz" else "") +
                            (if (ch > 0) " $ch ch" else "")
                    }
                    a = true
                    au = max(au, d)
                }
            }
            return Probe(v, a, vu, au, vFmt, aFmt)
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
    private class Job(
        val label: String, val outName: String, val pieces: List<Piece>, val total: Long,
        /** pezzi doppi (stessa posizione, più vecchi): non servono per l'unione */
        val extra: List<Doc>,
        val plan: JoinPlan
    )

    private fun tryDelete(cr: ContentResolver, uri: Uri): Boolean =
        try {
            DocumentsContract.deleteDocument(cr, uri)
        } catch (e: Exception) {
            false
        }

    /** Cancella i pezzi .exo indicati e dice com'è andata. */
    private fun deleteExoPieces(cr: ContentResolver, docs: List<Doc>): String {
        var ok = 0
        for (d in docs) if (tryDelete(cr, d.uri)) ok++
        val n = docs.size
        val word = if (n == 1) "pezzo" else "pezzi"
        return if (ok == n) ".exo eliminati ($n $word)" else ".exo eliminati $ok su $n (gli altri non si possono cancellare)"
    }

    /** true se il lettore interno trova almeno una traccia audio o video con dei campioni. */
    private fun hasMediaInside(cr: ContentResolver, uri: Uri): Boolean {
        val p = openParsed(cr, uri) ?: return false
        try {
            return p.reader.tracks.values.any { it.count > 0 }
        } finally {
            try {
                p.stream.close()
            } catch (ignored: Exception) {
            }
        }
    }

    fun convert(
        cr: ContentResolver, src: Uri, dst: Uri, deleteExo: Boolean,
        progress: (String, Int) -> Unit, item: (Item) -> Unit
    ) {
        val groups = LinkedHashMap<String, Group>()
        for (d in listAll(cr, src)) {
            if (!d.name.endsWith(".exo", true)) continue
            val m = EXO.matchEntire(d.name)
            if (m == null) {
                val ok = tryDelete(cr, d.uri)
                item(Item(TRASH, 1, d.name, "nome non riconosciuto\n" + if (ok) ".exo eliminato" else ".exo non si può cancellare"))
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
            val allDocs = g.pieces.map { it.doc }
            if (head.pos != 0L) {
                item(Item(TRASH, 1, label, "manca il pezzo iniziale\n" + deleteExoPieces(cr, allDocs)))
                continue
            }
            val header = readHeader(cr, head.doc.uri)
            if (header == null) {
                // lettura non riuscita: il file potrebbe essere buono, non cancello
                item(Item(WARN, 1, label, "non riesco a leggere il primo pezzo"))
                continue
            }
            if (String(header, 4, 4, Charsets.ISO_8859_1) != "ftyp") {
                item(Item(TRASH, 1, label, "formato non MP4\n" + deleteExoPieces(cr, allDocs)))
                continue
            }
            // buchi piccoli riempiti con zeri, byte doppi saltati
            val plan = planJoin(
                LongArray(ordered.size) { ordered[it].pos },
                LongArray(ordered.size) { ordered[it].doc.size }
            )
            if (plan.tooBigAt >= 0L) {
                item(Item(TRASH, 1, label, "buchi nei dati oltre 4 GB in totale (posizioni non valide)\n" + deleteExoPieces(cr, allDocs)))
                continue
            }
            val used = ordered.map { it.doc }.toSet()
            jobs.add(Job(label, "${g.key}.MP4", ordered, plan.total, allDocs.filter { it !in used }, plan))
        }
        if (jobs.isEmpty()) {
            progress("Nessun video da creare", 100)
            return
        }

        val totalAll = max(1L, jobs.sumOf { it.total })
        var done = 0L
        val buf = ByteArray(1 shl 20)
        val zeros = ByteArray(64 * 1024)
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
                    for ((k, p) in job.pieces.withIndex()) {
                        val step = job.plan.steps[k]
                        // byte mancanti prima di questo pezzo: li scrivo come zeri
                        var fill = step.fill
                        while (fill > 0L) {
                            val n = min(fill, zeros.size.toLong()).toInt()
                            o.write(zeros, 0, n)
                            fill -= n
                            done += n
                        }
                        if (!step.use) continue
                        val ins = cr.openInputStream(p.doc.uri) ?: throw IllegalStateException("lettura non disponibile")
                        ins.use { s ->
                            // byte già scritti dal pezzo precedente: li salto
                            var toSkip = step.skip
                            while (toSkip > 0L) {
                                val n = s.read(buf, 0, min(toSkip, buf.size.toLong()).toInt())
                                if (n < 0) break
                                toSkip -= n
                            }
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
                var final = out
                var holeNote = ""
                var repaired = false
                if (sizeOk && job.plan.filled > 0L) {
                    // Ci sono dei buchi: tengo solo fotogrammi e audio intatti in un nuovo MP4
                    progress("Riparo $outName", (done * 100 / totalAll).toInt())
                    val fixedName = "${job.label}.riparato.MP4"
                    val r = repair(cr, out, dst, fixedName, job.plan.holes)
                    val fixed = r.uri
                    if (fixed != null && probe(cr, fixed)?.let { it.kind != "none" } == true) {
                        tryDelete(cr, out)
                        final = renameTo(cr, fixed, outName) ?: fixed
                        repaired = true
                        holeNote = "parte mancante saltata (${r.info})"
                    } else {
                        if (fixed != null) tryDelete(cr, fixed)
                        holeNote = "riparazione non riuscita (${r.err ?: "file non leggibile"}): " +
                            "tenuto il file con la parte mancante vuota, prova ad aprirlo con VLC"
                    }
                }
                val pr = probe(cr, final)
                val readable = pr != null && pr.kind != "none"
                if (sizeOk && !readable && !hasMediaInside(cr, final)) {
                    // copia riuscita ma dentro non c'è niente di recuperabile
                    tryDelete(cr, final)
                    val docs = job.pieces.map { it.doc } + job.extra
                    val why = if (job.plan.filled > 0L) "illeggibile: mancano anche i dati dell'intestazione" else "né video né audio"
                    item(Item(TRASH, 1, job.label, why + "\n" + deleteExoPieces(cr, docs)))
                    continue
                }
                val kind = if (pr != null) kindLabel(pr.kind) else "tipo non riconosciuto"
                val mb = (if (repaired) sizeOf(cr, final) else job.total) / 1048576.0
                var sub = "$kind · ${job.pieces.size} pezzi · ${"%.1f".format(mb)} MB"
                if (job.plan.filled > 0L) {
                    val punti = if (job.plan.gaps == 1) "1 punto" else "${job.plan.gaps} punti"
                    val missMb = "%.1f".format(job.plan.filled / 1048576.0)
                    // stima dei secondi persi in proporzione ai byte mancanti
                    val est = if (pr != null && pr.seconds > 0 && job.total > 0L)
                        " (circa ${(pr.seconds * job.plan.filled / job.total).coerceAtLeast(1L)} s)" else ""
                    sub += "\n$WARN mancavano $missMb MB$est in $punti: $holeNote"
                }
                if (job.plan.skipped > 0L) sub += "\nsaltati ${job.plan.skipped} byte doppi"
                if (pr != null) sub += "\n" + durFmt(pr.seconds, pr.format)
                val good = sizeOk && (readable || job.plan.filled > 0L)
                if (deleteExo) {
                    if (good) {
                        sub += " · " + deleteExoPieces(cr, job.pieces.map { it.doc } + job.extra)
                    } else {
                        sub += " · .exo NON eliminati (controllo fallito)"
                    }
                }
                item(Item(if (good) CHECK else WARN, if (good && job.plan.filled == 0L) 0 else 1, outName, sub))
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
                "video" -> videos.add(Entry(f, p.seconds, p.format))
                "audio" -> audios.add(Entry(f, p.seconds, p.format))
                "both" -> complete.add(f)
                else -> unreadable.add(f)
            }
        }

        // ---- numero iniziale del nome (es. 7.MP4 -> 7): flussi creati insieme hanno spesso numeri vicini
        val idMax = 2L
        fun idOf(e: Entry): Long? = e.doc.name.substringBefore('.').toLongOrNull()
        fun idDiff(from: Entry, to: Entry): Long? {
            val x = idOf(from) ?: return null
            val y = idOf(to) ?: return null
            return y - x
        }
        fun signed(d: Long): String = if (d >= 0) "+$d" else "\u2212${-d}"
        fun compatible(v: Entry, a: Entry): Boolean = abs(v.sec - a.sec) <= tol

        // Elenco "nome (durata, numero ±n)" dei file indicati, rispetto al file di riferimento
        fun nameList(ref: Entry, es: List<Entry>): String = es.joinToString(", ") { e ->
            val d = idDiff(ref, e)
            "${e.doc.name} (${fmt(e.sec)}" + (if (d != null) ", numero ${signed(d)}" else "") + ")"
        }

        // Il file più vicino come durata, anche fuori tolleranza
        fun closest(ref: Entry, pool: List<Entry>): String {
            val best = pool.minByOrNull { abs(it.sec - ref.sec) } ?: return ""
            val diff = best.sec - ref.sec
            val sign = if (diff >= 0) "+" else "\u2212"
            val d = idDiff(ref, best)
            return "il più vicino è ${best.doc.name} (${fmt(best.sec)}, $sign${abs(diff)} s" +
                (if (d != null) ", numero ${signed(d)}" else "") + ")"
        }

        class Open(val e: Entry, val isVideo: Boolean, val sub: String, val hint: String, val tone: Int)

        val pairs = ArrayList<Pair<Entry, Entry>>()
        val byNumber = HashMap<Entry, Long>()
        val freeV = videos.toMutableList()
        val freeA = audios.toMutableList()

        fun take(v: Entry, a: Entry) {
            pairs.add(Pair(v, a))
            freeV.remove(v)
            freeA.remove(a)
        }

        var changed = true
        while (changed) {
            changed = false
            // 1) un solo audio compatibile per durata, e quell'audio va bene solo per questo video
            for (v in freeV.toList()) {
                val cand = freeA.filter { compatible(v, it) }
                if (cand.size == 1 && freeV.count { compatible(it, cand[0]) } == 1) {
                    take(v, cand[0])
                    changed = true
                }
            }
            if (changed) continue
            // 2) spareggio sul numero: tra gli audio compatibili per durata, quello col numero
            //    più vicino (al massimo $idMax), solo se è l'unico più vicino e vale anche al contrario
            for (v in freeV.toList()) {
                val ranked = freeA.filter { compatible(v, it) }
                    .mapNotNull { a -> idDiff(v, a)?.let { Pair(a, abs(it)) } }
                    .filter { it.second <= idMax }
                    .sortedBy { it.second }
                if (ranked.isEmpty()) continue
                if (ranked.size > 1 && ranked[1].second == ranked[0].second) continue
                val a = ranked[0].first
                val rivals = freeV.filter { compatible(it, a) }
                    .mapNotNull { w -> idDiff(w, a)?.let { Pair(w, abs(it)) } }
                    .sortedBy { it.second }
                if (rivals.isEmpty() || rivals[0].first !== v) continue
                if (rivals.size > 1 && rivals[1].second == rivals[0].second) continue
                byNumber[v] = idDiff(v, a) ?: 0L
                take(v, a)
                changed = true
                break
            }
        }

        val open = ArrayList<Open>()
        for (v in freeV) {
            val cand = freeA.filter { compatible(v, it) }
            if (cand.isEmpty()) {
                val near = closest(v, freeA)
                val sub = if (near.isEmpty()) "nessun audio abbinabile" else "nessun audio compatibile · $near"
                open.add(Open(v, true, sub, near.replaceFirstChar { it.uppercase() }, 2))
            } else {
                val names = nameList(v, cand)
                val others = cand.flatMap { a -> freeV.filter { compatible(it, a) } }.filter { it !== v }.distinct()
                var sub = if (cand.size == 1) "audio compatibile: $names" else "audio compatibili: $names"
                if (others.isNotEmpty()) sub += " · conteso con ${others.joinToString(", ") { it.doc.name }}"
                open.add(Open(v, true, sub, "Compatibili: $names", 1))
            }
        }
        for (a in freeA) {
            val cand = freeV.filter { compatible(it, a) }
            if (cand.isEmpty()) {
                val near = closest(a, freeV)
                val sub = if (near.isEmpty()) "nessun video abbinabile" else "nessun video compatibile · $near"
                open.add(Open(a, false, sub, near.replaceFirstChar { it.uppercase() }, 2))
            } else {
                val names = nameList(a, cand)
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
            val res = mux(cr, v.doc.uri, a.doc.uri, dst, outName) { pct ->
                progress(label, (i * 100 + pct) / pairs.size)
            }
            val title = "${v.doc.name} + ${a.doc.name}"
            if (res.err == null) {
                val d = fmt(v.sec) + (if (v.sec != a.sec) " / " + fmt(a.sec) else "") +
                    listOf(v.format, a.format).filter { it.isNotEmpty() }.joinToString(" + ").let { if (it.isEmpty()) "" else " · $it" }
                val why = byNumber[v]?.let { "\nscelto per numero vicino (${signed(it)}) tra più audio compatibili" } ?: ""
                val gone = ArrayList<String>()
                for (doc in listOf(v.doc, a.doc)) if (tryDelete(cr, doc.uri)) gone.add(doc.name)
                val delText = when (gone.size) {
                    2 -> "file singoli eliminati: ${gone[0]}, ${gone[1]}"
                    1 -> "eliminato solo ${gone[0]} (l'altro non si può cancellare)"
                    else -> "file singoli NON eliminati (non si possono cancellare)"
                }
                item(Item(CHECK, 0, title, "$d$why\n$delText\n${res.info}"))
            } else {
                item(Item(WARN, 1, title, "${res.err}\n${res.info}"))
            }
        }
        progress(if (pairs.isEmpty()) "Nessuna coppia trovata" else "Finito", 100)

        for (o in open.sortedBy { it.tone }) {
            val lead = if (o.isVideo) FILM else NOTE
            val title = "${o.e.doc.name} (${fmt(o.e.sec)})"
            val sub = if (o.e.format.isEmpty()) o.sub else "${o.e.format}\n${o.sub}"
            item(Item(lead, o.tone, title, sub, Tap(o.e.doc.uri, o.e.doc.name, o.e.sec, o.isVideo, o.hint, o.e.format)))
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

    /** Esito dell'unione: err null = riuscita; info = dettagli per capire cosa è stato scritto. */
    class MuxOut(val err: String?, val info: String)

    private const val NO_AUDIO = "nessun campione audio letto dal file audio"
    private const val NO_VIDEO = "nessun campione video letto dal file video"
    private const val NO_AUDIO_OUT = "il file creato NON contiene l'audio"

    private fun fmtMs(us: Long): String = "%.2f s".format(us / 1_000_000.0)

    private fun audioDesc(f: MediaFormat): String {
        val mime = f.getString(MediaFormat.KEY_MIME) ?: "?"
        val rate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
        val ch = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
        val csd = if (f.containsKey("csd-0")) "csd sì" else "csd NO"
        return "$mime, $rate Hz, $ch canali, $csd"
    }

    // ---- sorgenti dei campioni: il lettore di Android oppure il lettore interno

    private abstract class Src {
        abstract val name: String
        abstract val maxSize: Int
        abstract fun more(): Boolean
        abstract fun time(): Long
        abstract fun read(buf: ByteBuffer): Int
        abstract fun isSync(): Boolean
        abstract fun advance()
        abstract fun stop()
        abstract fun firstTime(): Long
    }

    private class ExSrc(private val ex: MediaExtractor) : Src() {
        private var ended = false
        private val first: Long = ex.sampleTime
        override val name: String = "lettore di Android"
        override val maxSize: Int = 0
        override fun more(): Boolean = !ended && ex.sampleTime >= 0
        override fun time(): Long = ex.sampleTime
        override fun read(buf: ByteBuffer): Int = ex.readSampleData(buf, 0)
        override fun isSync(): Boolean = (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
        override fun advance() {
            ex.advance()
        }
        override fun stop() {
            ended = true
        }
        override fun firstTime(): Long = first
    }

    private class Mp4Src(
        private val ch: FileChannel, private val t: Mp4Track, private val fileSize: Long
    ) : Src() {
        private var i = 0
        private val first: Long
        override val name: String = "lettore interno"
        override val maxSize: Int = t.maxSize

        init {
            var m = Long.MAX_VALUE
            for (k in 0 until t.count) {
                val p = t.ptsUs(k)
                if (p < m) m = p
            }
            first = if (m == Long.MAX_VALUE) 0L else m
        }

        // i campioni che finirebbero oltre la fine del file (file incompleto) vengono saltati
        override fun more(): Boolean = i < t.count && t.offset(i) + t.size(i) <= fileSize
        override fun time(): Long = t.ptsUs(i)
        override fun read(buf: ByteBuffer): Int {
            val size = t.size(i)
            if (size > buf.capacity()) return -1
            buf.clear()
            buf.limit(size)
            var p = t.offset(i)
            while (buf.hasRemaining()) {
                val n = ch.read(buf, p)
                if (n <= 0) return -1
                p += n
            }
            return size
        }
        override fun isSync(): Boolean = t.isSync(i)
        override fun advance() {
            i++
        }
        override fun stop() {
            i = t.count
        }
        override fun firstTime(): Long = first
    }

    /** Campioni scelti di una traccia, letti col lettore interno. */
    private class IdxSrc(
        private val ch: FileChannel, private val t: Mp4Track, private val idx: IntArray
    ) : Src() {
        private var k = 0
        private val first: Long
        override val name: String = "lettore interno"
        override val maxSize: Int = t.maxSize

        init {
            var m = Long.MAX_VALUE
            for (i in idx) {
                val p = t.ptsUs(i)
                if (p < m) m = p
            }
            first = if (m == Long.MAX_VALUE) 0L else m
        }

        override fun more(): Boolean = k < idx.size
        override fun time(): Long = t.ptsUs(idx[k])
        override fun read(buf: ByteBuffer): Int {
            val i = idx[k]
            val size = t.size(i)
            if (size > buf.capacity()) return -1
            buf.clear()
            buf.limit(size)
            var p = t.offset(i)
            while (buf.hasRemaining()) {
                val n = ch.read(buf, p)
                if (n <= 0) return -1
                p += n
            }
            return size
        }
        override fun isSync(): Boolean = t.isSync(idx[k])
        override fun advance() {
            k++
        }
        override fun stop() {
            k = idx.size
        }
        override fun firstTime(): Long = first
    }

    private class RepairOut(val uri: Uri?, val err: String?, val info: String)

    private fun renameTo(cr: ContentResolver, uri: Uri, name: String): Uri? =
        try {
            DocumentsContract.renameDocument(cr, uri, name)
        } catch (e: Exception) {
            null
        }

    /**
     * Crea un nuovo MP4 con i soli campioni intatti del file "src", saltando quelli che
     * toccano i buchi. I tempi restano quelli originali, così audio e video restano allineati
     * e nel punto mancante il video fa un salto.
     */
    private fun repair(cr: ContentResolver, src: Uri, dst: Uri, outName: String, holes: List<LongRange>): RepairOut {
        val parsed = openParsed(cr, src) ?: return RepairOut(null, "non riesco a leggere il file", "")
        val pfd = try {
            cr.openFileDescriptor(src, "r")
        } catch (e: Exception) {
            null
        }
        if (pfd == null) {
            try {
                parsed.stream.close()
            } catch (ignored: Exception) {
            }
            return RepairOut(null, "non riesco ad aprire il file", "")
        }
        val ex = MediaExtractor()
        var outPfd: ParcelFileDescriptor? = null
        var muxer: MediaMuxer? = null
        var created: Uri? = null
        var ok = false
        try {
            ex.setDataSource(pfd.fileDescriptor)
            val vi = findTrack(ex, "video/")
            val ai = findTrack(ex, "audio/")
            val rdr = parsed.reader
            val ch = parsed.stream.channel
            val srcs = ArrayList<Src>()
            val fmts = ArrayList<MediaFormat>()
            var lostV = 0
            var lostA = 0
            val tv = if (vi >= 0) rdr.track("vide") else null
            if (tv != null && tv.count > 0) {
                val idx = keptSamples(tv, holes, rdr.fileSize, true)
                lostV = tv.count - idx.size
                if (idx.isNotEmpty()) {
                    srcs.add(IdxSrc(ch, tv, idx))
                    fmts.add(ex.getTrackFormat(vi))
                }
            }
            val ta = if (ai >= 0) rdr.track("soun") else null
            if (ta != null && ta.count > 0) {
                val idx = keptSamples(ta, holes, rdr.fileSize, false)
                lostA = ta.count - idx.size
                if (idx.isNotEmpty()) {
                    srcs.add(IdxSrc(ch, ta, idx))
                    fmts.add(ex.getTrackFormat(ai))
                }
            }
            if (srcs.isEmpty()) return RepairOut(null, "nessun campione intatto", "")

            val out = createFile(cr, dst, outName) ?: return RepairOut(null, "non riesco a creare il file", "")
            created = out
            val p = cr.openFileDescriptor(out, "rw") ?: return RepairOut(null, "non riesco a scrivere il file", "")
            outPfd = p
            val m = MediaMuxer(p.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            if (vi >= 0) {
                val vf = ex.getTrackFormat(vi)
                if (vf.containsKey(MediaFormat.KEY_ROTATION)) m.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
            }
            val outTracks = IntArray(srcs.size) { m.addTrack(fmts[it]) }
            m.start()

            // stessa base per tutte le tracce: audio e video vengono dallo stesso file
            var base = Long.MAX_VALUE
            for (sr in srcs) base = min(base, sr.firstTime())
            base = max(0L, base)
            var biggest = 4 shl 20
            for (sr in srcs) biggest = max(biggest, sr.maxSize)
            val buf = ByteBuffer.allocate(biggest)
            val info = MediaCodec.BufferInfo()
            var written = 0L
            while (true) {
                var pick = -1
                var best = Long.MAX_VALUE
                for (k in srcs.indices) {
                    val sr = srcs[k]
                    if (sr.more()) {
                        val t = sr.time()
                        if (pick < 0 || t < best) {
                            pick = k
                            best = t
                        }
                    }
                }
                if (pick < 0) break
                val sr = srcs[pick]
                val size = sr.read(buf)
                if (size < 0) {
                    sr.stop()
                    continue
                }
                if (size == 0) {
                    sr.advance()
                    continue
                }
                buf.position(0)
                buf.limit(size)
                val flags = if (sr.isSync()) MediaCodec.BUFFER_FLAG_SYNC_FRAME else 0
                info.set(0, size, max(0L, sr.time() - base), flags)
                m.writeSampleData(outTracks[pick], buf, info)
                written++
                sr.advance()
            }
            if (written == 0L) return RepairOut(null, "nessun campione scritto", "")
            m.stop()
            ok = true
            val parts = ArrayList<String>()
            if (lostV > 0) parts.add("tolti $lostV fotogrammi rovinati")
            if (lostA > 0) parts.add("tolti $lostA blocchi audio rovinati")
            return RepairOut(out, null, if (parts.isEmpty()) "nessun campione rovinato" else parts.joinToString(", "))
        } catch (e: Exception) {
            return RepairOut(null, e.message ?: e.javaClass.simpleName, "")
        } finally {
            try {
                muxer?.release()
            } catch (ignored: Exception) {
            }
            try {
                outPfd?.close()
            } catch (ignored: Exception) {
            }
            ex.release()
            try {
                pfd.close()
            } catch (ignored: Exception) {
            }
            try {
                parsed.stream.close()
            } catch (ignored: Exception) {
            }
            val c = created
            if (!ok && c != null) tryDelete(cr, c)
        }
    }

    /** File aperto con il lettore interno: lo stream va chiuso alla fine. */
    private class Parsed(val stream: ParcelFileDescriptor.AutoCloseInputStream, val reader: Mp4Reader)

    private fun openParsed(cr: ContentResolver, uri: Uri): Parsed? {
        val pfd = try {
            cr.openFileDescriptor(uri, "r")
        } catch (e: Exception) {
            null
        } ?: return null
        val ins = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        return try {
            Parsed(ins, Mp4Reader(ins.channel).parse())
        } catch (e: Exception) {
            try {
                ins.close()
            } catch (ignored: Exception) {
            }
            null
        }
    }

    /**
     * Unisce la traccia video di un file con la traccia audio di un altro, senza ricodificare.
     * Primo tentativo con il lettore di Android; se da un file non arrivano campioni,
     * secondo tentativo leggendo quel file con il lettore interno.
     */
    fun mux(
        cr: ContentResolver, videoUri: Uri, audioUri: Uri, dst: Uri, outName: String,
        onPct: (Int) -> Unit
    ): MuxOut {
        val first = muxAttempt(cr, videoUri, audioUri, dst, outName, false, false, onPct)
        val e = first.err ?: return first
        val retryV = e == NO_VIDEO
        val retryA = e == NO_AUDIO || e == NO_AUDIO_OUT
        if (!retryV && !retryA) return first
        val second = muxAttempt(cr, videoUri, audioUri, dst, outName, retryV, retryA, onPct)
        return MuxOut(second.err, "2° tentativo col lettore interno · " + second.info)
    }

    private fun muxAttempt(
        cr: ContentResolver, videoUri: Uri, audioUri: Uri, dst: Uri, outName: String,
        parserV: Boolean, parserA: Boolean, onPct: (Int) -> Unit
    ): MuxOut {
        val holder = arrayOfNulls<Uri>(1)
        val diag = StringBuilder()
        var err: String? = try {
            muxCore(cr, videoUri, audioUri, dst, outName, holder, diag, parserV, parserA, onPct)
        } catch (e: IllegalArgumentException) {
            "codec non supportato da questo telefono (${e.message})"
        } catch (e: Exception) {
            "errore: ${e.message ?: e.javaClass.simpleName}"
        }
        val created = holder[0]
        if (err == null && created != null) {
            // Controllo il file appena scritto: deve contenere davvero video e audio
            val p = probe(cr, created)
            when {
                p == null -> err = "il file creato non è leggibile"
                !p.hasAudio -> err = NO_AUDIO_OUT
                !p.hasVideo -> err = "il file creato NON contiene il video"
                else -> diag.append(" · risultato: video + audio")
            }
        }
        if (err != null && created != null) deleteDoc(cr, created)
        return MuxOut(err, diag.toString())
    }

    private fun muxCore(
        cr: ContentResolver, videoUri: Uri, audioUri: Uri, dst: Uri, outName: String,
        holder: Array<Uri?>, diag: StringBuilder, parserV: Boolean, parserA: Boolean,
        onPct: (Int) -> Unit
    ): String? {
        val vp = cr.openFileDescriptor(videoUri, "r") ?: return "non riesco ad aprire il video"
        val ap = cr.openFileDescriptor(audioUri, "r")
        if (ap == null) {
            vp.close()
            return "non riesco ad aprire l'audio"
        }
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        var vParsed: Parsed? = null
        var aParsed: Parsed? = null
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
            vEx.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            aEx.selectTrack(ai)
            aEx.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val vf = vEx.getTrackFormat(vi)
            val af = aEx.getTrackFormat(ai)

            // Il file audio lo leggo sempre anche col lettore interno: serve per la struttura
            // nei dettagli e, se manca, per ricostruire la configurazione AAC.
            val aP = openParsed(cr, audioUri)
            aParsed = aP
            val aTrack = aP?.reader?.track("soun")
            diag.append("audio: ").append(audioDesc(af))
            if (aP != null) diag.append(" · struttura audio: ").append(aP.reader.structureText())
            if (!af.containsKey("csd-0")) {
                val asc = aTrack?.asc
                if (asc != null) {
                    af.setByteBuffer("csd-0", ByteBuffer.wrap(asc))
                    diag.append(" · configurazione audio ricostruita")
                }
            }

            val aSrc: Src
            if (!parserA && aEx.sampleTime >= 0) {
                aSrc = ExSrc(aEx)
            } else {
                if (aP == null || aTrack == null || aTrack.count == 0) {
                    val why = aP?.reader?.error?.let { " ($it)" } ?: ""
                    return "nessun campione audio, né col lettore di Android né con quello interno$why"
                }
                aSrc = Mp4Src(aP.stream.channel, aTrack, aP.reader.fileSize)
            }

            val vSrc: Src
            if (!parserV && vEx.sampleTime >= 0) {
                vSrc = ExSrc(vEx)
            } else {
                val vP = openParsed(cr, videoUri)
                vParsed = vP
                val vTrack = vP?.reader?.track("vide")
                if (vP == null || vTrack == null || vTrack.count == 0) {
                    return "nessun campione video, né col lettore di Android né con quello interno"
                }
                vSrc = Mp4Src(vP.stream.channel, vTrack, vP.reader.fileSize)
                diag.append(" · lettura video: ").append(vSrc.name)
            }
            diag.append(" · lettura audio: ").append(aSrc.name)

            val out = createFile(cr, dst, outName) ?: return "non riesco a creare il file"
            holder[0] = out
            val pfdOut = cr.openFileDescriptor(out, "rw") ?: return "non riesco a scrivere il file"
            outPfd = pfdOut

            val m = MediaMuxer(pfdOut.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            if (vf.containsKey(MediaFormat.KEY_ROTATION)) {
                m.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
            }
            val vTrackOut = m.addTrack(vf)
            val aTrackOut = m.addTrack(af)
            m.start()

            val buf = ByteBuffer.allocate(maxOf(4 shl 20, sizeHint(vf), sizeHint(af), vSrc.maxSize, aSrc.maxSize))
            val info = MediaCodec.BufferInfo()
            val totalUs = max(durUs(vf), durUs(af))
            var lastPct = -1
            // Ogni traccia viene fatta partire da 0: se un file ha i tempi spostati
            // (succede con i flussi a pezzi), l'audio finirebbe fuori dal video.
            val vBase = max(0L, vSrc.firstTime())
            val aBase = max(0L, aSrc.firstTime())
            var vCount = 0L
            var aCount = 0L
            var vLast = 0L
            var aLast = 0L
            while (true) {
                val vMore = vSrc.more()
                val aMore = aSrc.more()
                if (!vMore && !aMore) break
                val useV = vMore && (!aMore || vSrc.time() - vBase <= aSrc.time() - aBase)
                val src = if (useV) vSrc else aSrc
                val size = src.read(buf)
                if (size < 0) {
                    src.stop()
                    continue
                }
                if (size == 0) {
                    src.advance()
                    continue
                }
                val t = max(0L, src.time() - if (useV) vBase else aBase)
                val flags = if (src.isSync()) MediaCodec.BUFFER_FLAG_SYNC_FRAME else 0
                buf.position(0)
                buf.limit(size)
                info.set(0, size, t, flags)
                m.writeSampleData(if (useV) vTrackOut else aTrackOut, buf, info)
                if (useV) {
                    vCount++
                    vLast = t
                } else {
                    aCount++
                    aLast = t
                }
                src.advance()
                if (totalUs > 0) {
                    val pct = min(100L, t * 100 / totalUs).toInt()
                    if (pct != lastPct) {
                        lastPct = pct
                        onPct(pct)
                    }
                }
            }
            if (aCount == 0L) return NO_AUDIO
            if (vCount == 0L) return NO_VIDEO
            m.stop()
            onPct(100)
            diag.append(" · campioni audio $aCount (inizio ${fmtMs(aBase)}, fine ${fmtMs(aLast)})")
            diag.append(" · campioni video $vCount (inizio ${fmtMs(vBase)}, fine ${fmtMs(vLast)})")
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
            for (ps in listOf(vParsed, aParsed)) {
                try {
                    ps?.stream?.close()
                } catch (ignored: Exception) {
                }
            }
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

package app.exotomp4

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.min

/*
 * Lettore interno dei file MP4.
 *
 * Serve quando il lettore di Android (MediaExtractor) riconosce una traccia ma non ne
 * restituisce i campioni. Legge da solo la struttura del file e trova dove stanno i dati
 * di ogni campione, sia negli MP4 normali (tabelle in moov/stbl) sia negli MP4
 * "frammentati" dei flussi a pezzi (moof/traf/trun).
 */

private fun ByteBuffer.u8(): Int = get().toInt() and 0xFF
private fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF
private fun ByteBuffer.u32(): Long = int.toLong() and 0xFFFFFFFFL
private fun ByteBuffer.skip(n: Int) {
    position(position() + n)
}

/** Lista di Long che cresce senza creare un oggetto per ogni elemento. */
class LongList {
    private var data = LongArray(256)
    var size = 0
        private set

    fun add(v: Long) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size] = v
        size++
    }

    operator fun get(i: Int): Long = data[i]
}

/** Lista di Int che cresce senza creare un oggetto per ogni elemento. */
class IntList {
    private var data = IntArray(256)
    var size = 0
        private set

    fun add(v: Int) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size] = v
        size++
    }

    operator fun get(i: Int): Int = data[i]
}

/** Una traccia del file con la posizione e i tempi di tutti i suoi campioni. */
class Mp4Track(val id: Int) {
    var handler = ""
    var timescale = 0L
    /** Configurazione AAC (AudioSpecificConfig) letta dal file, se presente. */
    var asc: ByteArray? = null
    var maxSize = 0
        private set

    private val offsets = LongList()
    private val sizes = IntList()
    private val dts = LongList()
    private val cto = IntList()
    private val sync = IntList()

    val count: Int
        get() = sizes.size

    fun addSample(offset: Long, size: Int, decodeTime: Long, compOffset: Int, isSync: Boolean) {
        offsets.add(offset)
        sizes.add(size)
        dts.add(decodeTime)
        cto.add(compOffset)
        sync.add(if (isSync) 1 else 0)
        if (size > maxSize) maxSize = size
    }

    fun offset(i: Int): Long = offsets[i]
    fun size(i: Int): Int = sizes[i]
    fun isSync(i: Int): Boolean = sync[i] == 1

    /** Tempo di presentazione del campione in microsecondi. */
    fun ptsUs(i: Int): Long =
        if (timescale <= 0L) 0L else (dts[i] + cto[i]) * 1_000_000L / timescale
}

class Mp4Reader(private val ch: FileChannel) {

    val fileSize: Long = ch.size()
    /** Tipi dei blocchi principali del file, nell'ordine (ftyp, moov, moof, mdat…). */
    val structure = ArrayList<String>()
    val tracks = LinkedHashMap<Int, Mp4Track>()
    var error: String? = null
        private set
    /** Quante volte la lettura ha dovuto saltare dati rovinati per ritrovare un frammento. */
    var resyncs = 0
        private set

    private class Box(val type: String, val start: Long, val body: Long, val end: Long)
    private class Trex(val duration: Long, val size: Long, val flags: Long)

    private val trex = HashMap<Int, Trex>()
    private val nextDecode = HashMap<Int, Long>()

    fun parse(): Mp4Reader {
        try {
            var pos = 0L
            while (pos + 8 <= fileSize) {
                val b = header(pos, fileSize)
                if (b == null || !plausible(b.type)) {
                    // dati mancanti (riempiti con zeri) o rovinati: cerco il frammento successivo
                    val next = findBox("moof", pos + 1)
                    if (next < 0L) break
                    resyncs++
                    pos = next
                    continue
                }
                structure.add(b.type)
                when (b.type) {
                    "moov" -> parseMoov(b)
                    "moof" -> parseMoof(b)
                }
                if (b.end <= pos) break
                pos = b.end
            }
        } catch (e: Exception) {
            note(e)
        }
        return this
    }

    /** Un tipo di blocco vero è fatto di 4 lettere, cifre o spazi. */
    private fun plausible(type: String): Boolean =
        type.length == 4 && type.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == ' ' }

    /** Posizione del primo blocco del tipo indicato a partire da "from", oppure -1. */
    private fun findBox(type: String, from: Long): Long {
        val sig = type.toByteArray(Charsets.ISO_8859_1)
        val chunk = 1 shl 20
        var p = from
        while (p + 8 <= fileSize) {
            val len = min(chunk.toLong(), fileSize - p).toInt()
            val bb = read(p, len)
            val a = bb.array()
            val n = bb.remaining()
            var i = 4
            while (i + 4 <= n) {
                if (a[i] == sig[0] && a[i + 1] == sig[1] && a[i + 2] == sig[2] && a[i + 3] == sig[3]) {
                    val start = p + i - 4
                    val h = header(start, fileSize)
                    if (h != null && h.type == type && h.end - h.body >= 8) return start
                }
                i++
            }
            if (p + len >= fileSize || len <= 8) break
            p += len - 8
        }
        return -1L
    }

    /** La traccia del tipo indicato ("soun" o "vide") con più campioni. */
    fun track(handler: String): Mp4Track? =
        tracks.values.filter { it.handler == handler }.maxByOrNull { it.count }

    /** Struttura in breve, es. "ftyp, moov, sidx, moof, mdat, moof… · moof ×72". */
    fun structureText(): String {
        val head = structure.take(6).joinToString(", ")
        val more = if (structure.size > 6) "…" else ""
        val moofs = structure.count { it == "moof" }
        return head + more + if (moofs > 0) " · moof ×$moofs" else ""
    }

    // ------------------------------------------------------------------ lettura dei blocchi

    private fun note(e: Exception) {
        if (error == null) error = e.message ?: e.javaClass.simpleName
    }

    private fun read(pos: Long, len: Int): ByteBuffer {
        val bb = ByteBuffer.allocate(len)
        var p = pos
        while (bb.hasRemaining()) {
            val n = ch.read(bb, p)
            if (n <= 0) break
            p += n
        }
        bb.flip()
        return bb
    }

    private fun header(pos: Long, limit: Long): Box? {
        if (pos + 8 > limit) return null
        val h = read(pos, 16)
        if (h.remaining() < 8) return null
        val size32 = h.u32()
        val t = ByteArray(4)
        h.get(t)
        val type = String(t, Charsets.ISO_8859_1)
        var hdr = 8L
        var size = size32
        if (size32 == 1L) {
            if (h.remaining() < 8) return null
            size = h.long
            hdr = 16L
        } else if (size32 == 0L) {
            size = limit - pos
        }
        if (size < hdr) return null
        val end = min(pos + size, limit)
        return Box(type, pos, pos + hdr, end)
    }

    private fun kids(parent: Box): List<Box> = kidsIn(parent.body, parent.end)

    private fun kidsIn(from: Long, to: Long): List<Box> {
        val out = ArrayList<Box>()
        var p = from
        while (p + 8 <= to) {
            val b = header(p, to) ?: break
            out.add(b)
            if (b.end <= p) break
            p = b.end
        }
        return out
    }

    private fun body(b: Box, max: Int = Int.MAX_VALUE): ByteBuffer {
        val len = min(b.end - b.body, max.toLong()).toInt()
        return read(b.body, len)
    }

    // ------------------------------------------------------------------ moov

    private fun parseMoov(moov: Box) {
        for (b in kids(moov)) {
            if (b.type == "trak") {
                try {
                    parseTrak(b)
                } catch (e: Exception) {
                    note(e)
                }
            } else if (b.type == "mvex") {
                for (x in kids(b)) {
                    if (x.type != "trex") continue
                    val d = body(x, 24)
                    d.skip(4)
                    val id = d.int
                    d.skip(4)
                    val dur = d.u32()
                    val size = d.u32()
                    val flags = d.u32()
                    trex[id] = Trex(dur, size, flags)
                }
            }
        }
    }

    private fun parseTrak(trak: Box) {
        var id = -1
        var handler = ""
        var timescale = 0L
        var stbl: Box? = null
        for (b in kids(trak)) {
            if (b.type == "tkhd") {
                val d = body(b, 32)
                val v = d.u8()
                d.skip(3)
                if (v == 1) d.skip(16) else d.skip(8)
                id = d.int
            } else if (b.type == "mdia") {
                for (m in kids(b)) {
                    if (m.type == "mdhd") {
                        val d = body(m, 32)
                        val v = d.u8()
                        d.skip(3)
                        if (v == 1) d.skip(16) else d.skip(8)
                        timescale = d.u32()
                    } else if (m.type == "hdlr") {
                        val d = body(m, 16)
                        d.skip(8)
                        val t = ByteArray(4)
                        d.get(t)
                        handler = String(t, Charsets.ISO_8859_1)
                    } else if (m.type == "minf") {
                        for (n in kids(m)) {
                            if (n.type == "stbl") stbl = n
                        }
                    }
                }
            }
        }
        if (id < 0 || (handler != "soun" && handler != "vide")) return
        val track = Mp4Track(id)
        track.handler = handler
        track.timescale = timescale
        tracks[id] = track
        val s = stbl
        if (s != null) parseStbl(track, s)
    }

    private fun parseStbl(t: Mp4Track, stbl: Box) {
        var stts: ByteBuffer? = null
        var ctts: ByteBuffer? = null
        var stsc: ByteBuffer? = null
        var stsz: ByteBuffer? = null
        var stco: ByteBuffer? = null
        var co64 = false
        var stss: ByteBuffer? = null
        for (b in kids(stbl)) {
            when (b.type) {
                "stsd" -> parseStsd(t, b)
                "stts" -> stts = body(b)
                "ctts" -> ctts = body(b)
                "stsc" -> stsc = body(b)
                "stsz" -> stsz = body(b)
                "stco" -> stco = body(b)
                "co64" -> {
                    stco = body(b)
                    co64 = true
                }
                "stss" -> stss = body(b)
            }
        }
        // Negli MP4 frammentati queste tabelle sono vuote: i campioni stanno nei moof.
        val sz = stsz ?: return
        val co = stco ?: return
        val sc = stsc ?: return

        sz.skip(4)
        val fixed = sz.u32()
        val count = sz.u32().toInt()
        if (count <= 0) return
        val sizes = IntArray(count)
        for (i in 0 until count) sizes[i] = if (fixed != 0L) fixed.toInt() else sz.int

        co.skip(4)
        val chunks = co.u32().toInt()
        val chunkOff = LongArray(chunks)
        for (i in 0 until chunks) chunkOff[i] = if (co64) co.long else co.u32()

        sc.skip(4)
        val scN = sc.u32().toInt()
        val scFirst = IntArray(scN)
        val scPer = IntArray(scN)
        for (i in 0 until scN) {
            scFirst[i] = sc.int
            scPer[i] = sc.int
            sc.skip(4)
        }

        val dts = LongArray(count)
        val tt = stts
        if (tt != null) {
            tt.skip(4)
            val n = tt.u32().toInt()
            var k = 0
            var cur = 0L
            for (i in 0 until n) {
                val c = tt.u32()
                val delta = tt.u32()
                var j = 0L
                while (j < c && k < count) {
                    dts[k] = cur
                    k++
                    cur += delta
                    j++
                }
            }
            while (k < count) {
                dts[k] = cur
                k++
            }
        }

        val cto = IntArray(count)
        val ct = ctts
        if (ct != null) {
            ct.skip(4)
            val n = ct.u32().toInt()
            var k = 0
            for (i in 0 until n) {
                val c = ct.u32()
                val off = ct.int
                var j = 0L
                while (j < c && k < count) {
                    cto[k] = off
                    k++
                    j++
                }
            }
        }

        var syncSet: BooleanArray? = null
        val ss = stss
        if (ss != null) {
            ss.skip(4)
            val n = ss.u32().toInt()
            val arr = BooleanArray(count)
            for (i in 0 until n) {
                val s = ss.u32().toInt() - 1
                if (s in 0 until count) arr[s] = true
            }
            syncSet = arr
        }

        var sample = 0
        var e = 0
        for (c in 0 until chunks) {
            val chunkNo = c + 1
            while (e + 1 < scN && scFirst[e + 1] <= chunkNo) e++
            val per = if (scN > 0) scPer[e] else 0
            var off = chunkOff[c]
            for (j in 0 until per) {
                if (sample >= count) break
                val s = sizes[sample]
                val isSync = syncSet?.get(sample) ?: true
                t.addSample(off, s, dts[sample], cto[sample], isSync)
                off += s
                sample++
            }
        }
    }

    // ------------------------------------------------------------------ configurazione AAC

    private fun parseStsd(t: Mp4Track, stsd: Box) {
        val entry = kidsIn(stsd.body + 8, stsd.end).firstOrNull() ?: return
        if (entry.type != "mp4a") return
        val d = read(entry.body, 28)
        if (d.remaining() < 28) return
        d.skip(8)
        val version = d.u16()
        var childStart = entry.body + 28
        if (version == 1) childStart += 16 else if (version == 2) childStart += 36
        findEsds(t, childStart, entry.end, 0)
    }

    private fun findEsds(t: Mp4Track, from: Long, to: Long, depth: Int) {
        for (b in kidsIn(from, to)) {
            if (b.type == "esds") {
                t.asc = parseEsds(body(b, 4096))
                return
            }
            if (b.type == "wave" && depth < 2) findEsds(t, b.body, b.end, depth + 1)
        }
    }

    private fun descLen(d: ByteBuffer): Int {
        var len = 0
        for (i in 0 until 4) {
            val b = d.u8()
            len = (len shl 7) or (b and 0x7F)
            if ((b and 0x80) == 0) break
        }
        return len
    }

    private fun parseEsds(d: ByteBuffer): ByteArray? {
        try {
            d.skip(4)
            if (d.u8() != 0x03) return null
            descLen(d)
            d.skip(2)
            val fl = d.u8()
            if ((fl and 0x80) != 0) d.skip(2)
            if ((fl and 0x40) != 0) d.skip(d.u8())
            if ((fl and 0x20) != 0) d.skip(2)
            if (d.u8() != 0x04) return null
            descLen(d)
            d.skip(13)
            if (d.u8() != 0x05) return null
            val n = descLen(d)
            if (n <= 0 || n > d.remaining()) return null
            val out = ByteArray(n)
            d.get(out)
            return out
        } catch (e: Exception) {
            return null
        }
    }

    // ------------------------------------------------------------------ moof (MP4 frammentati)

    private fun parseMoof(moof: Box) {
        for (b in kids(moof)) {
            if (b.type != "traf") continue
            try {
                parseTraf(moof, b)
            } catch (e: Exception) {
                note(e)
            }
        }
    }

    private fun parseTraf(moof: Box, traf: Box) {
        var track: Mp4Track? = null
        var base = moof.start
        var defDur = 0L
        var defSize = 0L
        var defFlags = 0L
        var decode = 0L
        var dataPtr = moof.start
        for (b in kids(traf)) {
            if (b.type == "tfhd") {
                val d = body(b)
                val flags = d.int and 0xFFFFFF
                val id = d.int
                track = tracks[id]
                val tx = trex[id]
                if (tx != null) {
                    defDur = tx.duration
                    defSize = tx.size
                    defFlags = tx.flags
                }
                if ((flags and 0x1) != 0) base = d.long
                if ((flags and 0x2) != 0) d.skip(4)
                if ((flags and 0x8) != 0) defDur = d.u32()
                if ((flags and 0x10) != 0) defSize = d.u32()
                if ((flags and 0x20) != 0) defFlags = d.u32()
                dataPtr = base
                decode = nextDecode[id] ?: 0L
            } else if (b.type == "tfdt") {
                val d = body(b, 16)
                val v = d.u8()
                d.skip(3)
                decode = if (v == 1) d.long else d.u32()
            } else if (b.type == "trun") {
                val t = track
                if (t != null) {
                    val d = body(b)
                    val flags = d.int and 0xFFFFFF
                    val n = d.u32().toInt()
                    if ((flags and 0x1) != 0) dataPtr = base + d.int
                    var firstFlags = -1L
                    if ((flags and 0x4) != 0) firstFlags = d.u32()
                    var ptr = dataPtr
                    var cur = decode
                    for (i in 0 until n) {
                        val dur = if ((flags and 0x100) != 0) d.u32() else defDur
                        val size = if ((flags and 0x200) != 0) d.u32() else defSize
                        var sf = if ((flags and 0x400) != 0) d.u32() else defFlags
                        if (i == 0 && firstFlags >= 0L) sf = firstFlags
                        val c = if ((flags and 0x800) != 0) d.int else 0
                        val isSync = ((sf shr 16) and 1L) == 0L
                        t.addSample(ptr, size.toInt(), cur, c, isSync)
                        ptr += size
                        cur += dur
                    }
                    dataPtr = ptr
                    decode = cur
                    nextDecode[t.id] = cur
                }
            }
        }
    }
}

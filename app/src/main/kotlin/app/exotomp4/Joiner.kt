package app.exotomp4

/*
 * Piano di unione dei pezzi .exo.
 *
 * In un MP4 l'intestazione indica la posizione esatta (in byte) dei dati di ogni campione.
 * Per questo i byte mancanti non si possono saltare: tutto ciò che viene dopo si sposterebbe
 * e il file diventerebbe illeggibile. Si riempie invece il buco con degli zeri, così ogni
 * posizione resta corretta; poi il video viene "riparato" tenendo solo i campioni intatti.
 * Se due pezzi si sovrappongono, i byte doppi vengono saltati.
 */

/**
 * Tetto di sicurezza per i byte da riempire in un video (4 GB): serve solo a non riempire
 * la memoria del telefono se le posizioni dei pezzi fossero assurde.
 */
const val MAX_FILL = 4L shl 30

/** Per un pezzo: zeri da scrivere prima, byte da saltare all'inizio, se usarlo. */
class PiecePlan(val fill: Long, val skip: Long, val use: Boolean)

class JoinPlan(
    val steps: List<PiecePlan>,
    /** Dimensione del file finale. */
    val total: Long,
    /** Byte mancanti riempiti con zeri. */
    val filled: Long,
    /** In quanti punti mancavano dei byte. */
    val gaps: Int,
    /** Byte doppi saltati (pezzi sovrapposti). */
    val skipped: Long,
    /** Dove stanno i buchi nel file finale (inizio fino a fine, fine esclusa). */
    val holes: List<LongRange>,
    /** -1, oppure la posizione oltre la quale si supererebbe il tetto di sicurezza. */
    val tooBigAt: Long
)

/**
 * pos e size: posizione e dimensione dei pezzi, già ordinati per posizione.
 * Il primo pezzo deve partire da 0 (controllato prima).
 */
fun planJoin(pos: LongArray, size: LongArray, maxFill: Long = MAX_FILL): JoinPlan {
    val steps = ArrayList<PiecePlan>()
    val holes = ArrayList<LongRange>()
    var end = 0L
    var filled = 0L
    var gaps = 0
    var skipped = 0L
    for (i in pos.indices) {
        val p = pos[i]
        val s = size[i]
        if (p > end) {
            val gap = p - end
            if (filled + gap > maxFill) return JoinPlan(steps, end, filled, gaps, skipped, holes, end)
            steps.add(PiecePlan(gap, 0L, true))
            holes.add(end until p)
            filled += gap
            gaps++
            end = p + s
        } else {
            val over = end - p
            if (over >= s) {
                // pezzo già contenuto interamente nei precedenti
                steps.add(PiecePlan(0L, s, false))
                skipped += s
            } else {
                steps.add(PiecePlan(0L, over, true))
                skipped += over
                end = p + s
            }
        }
    }
    return JoinPlan(steps, end, filled, gaps, skipped, holes, -1L)
}

/**
 * Indici dei campioni di una traccia che non toccano nessun buco e stanno dentro il file.
 * Per il video, dopo un campione perso si riparte solo dal fotogramma chiave successivo:
 * i fotogrammi intermedi dipendono da quelli persi e verrebbero mostrati rovinati.
 */
fun keptSamples(t: Mp4Track, holes: List<LongRange>, fileSize: Long, video: Boolean): IntArray {
    val out = IntList()
    var needSync = video
    for (i in 0 until t.count) {
        val o = t.offset(i)
        val e = o + t.size(i)
        var bad = e > fileSize
        if (!bad) {
            for (h in holes) {
                if (o <= h.last && h.first < e) {
                    bad = true
                    break
                }
            }
        }
        if (bad) {
            if (video) needSync = true
            continue
        }
        if (needSync) {
            if (!t.isSync(i)) continue
            needSync = false
        }
        out.add(i)
    }
    return IntArray(out.size) { out[it] }
}

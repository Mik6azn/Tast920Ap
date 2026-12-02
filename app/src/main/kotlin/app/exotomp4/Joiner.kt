package app.exotomp4

/*
 * Piano di unione dei pezzi .exo.
 *
 * In un MP4 l'intestazione indica la posizione esatta (in byte) dei dati di ogni campione.
 * Per questo un byte mancante non si può saltare: tutto ciò che viene dopo si sposterebbe
 * e il file diventerebbe illeggibile. Si riempie invece il buco con degli zeri, così ogni
 * posizione resta corretta. Se due pezzi si sovrappongono, i byte doppi vengono saltati.
 */

/** Buco più grande che viene riempito (1 MB). Oltre, il video viene scartato. */
const val MAX_GAP = 1L shl 20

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
    /** Posizione di un buco troppo grande, oppure -1. */
    val tooBigAt: Long
)

/**
 * pos e size: posizione e dimensione dei pezzi, già ordinati per posizione.
 * Il primo pezzo deve partire da 0 (controllato prima).
 */
fun planJoin(pos: LongArray, size: LongArray, maxGap: Long = MAX_GAP): JoinPlan {
    val steps = ArrayList<PiecePlan>()
    var end = 0L
    var filled = 0L
    var gaps = 0
    var skipped = 0L
    for (i in pos.indices) {
        val p = pos[i]
        val s = size[i]
        if (p > end) {
            val gap = p - end
            if (gap > maxGap) return JoinPlan(steps, end, filled, gaps, skipped, end)
            steps.add(PiecePlan(gap, 0L, true))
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
    return JoinPlan(steps, end, filled, gaps, skipped, -1L)
}

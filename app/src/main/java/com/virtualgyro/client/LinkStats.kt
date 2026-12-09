package com.virtualgyro.client

import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

// Do duong truyen ESP -> app moi 1 giay, hien tren man hinh + logcat (tag VGDebug).
// Khong phu thuoc Android de test duoc tren JVM. Moi ham on*/tick chi duoc goi tu
// MOT luong (luong nhan UDP); UI chi doc `snapshot` (bat bien) va history().
//
// Cac so do:
//  - Cach nhau (ms): khoang thoi gian giua 2 goi lien tiep toi app. Muot = ~5 ms.
//    max lon / "don" (nhieu goi toi cung luc ngay sau 1 quang im) = mang/AP/dien
//    thoai giu goi lai roi nha ra mot luc.
//  - Che do: suy ra tu so thu tu. ESP gui unicast moi mau (delta 1); chua ghep
//    duoc app thi chi gui moi mau thu 3 (delta 3, ~66 goi/s = broadcast).
//  - Mat / muon: mat = so thu tu bi nhay; muon = goi toi sai thu tu / lap.
//  - Tre them (ms): CHI khi ESP co timestamp (firmware v3.1). = (luc app nhan -
//    luc ESP doc mau) tru di gia tri nho nhat ~10 giay gan day. Khong can dong ho
//    hai may khop nhau: do chenh lech so voi luc tot nhat. Day la so do "giat".
//  - ESP lay mau (ms): khoang giua 2 mau theo dong ho ESP. Lon = chinh ESP bi
//    ket (khong phai mang).
//  - App xu ly (us): tu luc receive() tra ve toi luc ghi xong xuong relay.
class LinkStats(private val nowNs: () -> Long = { System.nanoTime() }) {

    class Snapshot(
        val valid: Boolean = true,
        val atNs: Long = 0L,
        val atMs: Long = 0L,
        val pps: Int = 0,
        val mode: String? = null,        // UNICAST | BROADCAST | KHONG RO | null = goi cu 12 byte
        val lost: Int = 0,
        val late: Int = 0,
        val gapAvg: Float = 0f,
        val gapP95: Float = 0f,
        val gapMax: Float = 0f,
        val burst: Int = 0,
        val hasTs: Boolean = false,
        val extraAvg: Float = 0f,
        val extraP95: Float = 0f,
        val extraMax: Float = 0f,
        val espAvg: Float = 0f,
        val espMax: Float = 0f,
        val procAvgUs: Int = 0,
        val procMaxUs: Int = 0,
        val writeMaxUs: Int = 0,
        val helloSent: Int = 0,
        val helloFail: Int = 0,
        val errors: Int = 0,
        val lastError: String = "",
        val relayConnects: Int = 0,
        val extra: String = "",
    )

    companion object {
        const val WINDOW_NS = 1_000_000_000L
        const val STALE_MS = 2500L
        private const val CAP = 2048
        private const val RING = 10               // nho gia tri nho nhat cua 10 cua so gan nhat
        private const val REANCHOR_US = 5_000_000 // lech > 5 s: ESP khoi dong lai / troi dong ho
        private const val HISTORY_LINES = 120
    }

    @Volatile var snapshot = Snapshot(valid = false)
        private set

    /** Goi (tren luong nhan) moi khi co snapshot moi - service dung de ghi logcat. */
    @Volatile var onRoll: ((Snapshot) -> Unit)? = null

    /** Dong phu (vd bias) lay luc chot cua so; chay tren luong nhan. */
    @Volatile var extraLine: (() -> String)? = null

    private val history = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    // ---- tich luy qua nhieu cua so ----
    private var errors = 0
    private var lastError = ""
    private var relayConnects = 0
    private var havePrev = false
    private var prevArrival = 0L
    private var havePrevSeq = false
    private var prevSeq = 0
    private var havePrevEsp = false
    private var prevEsp = 0
    private var haveBase = false
    private var baseOff = 0
    private val ring = IntArray(RING)
    private var ringN = 0
    private var ringPos = 0

    // ---- trong 1 cua so ----
    private var started = false
    private var windowStart = 0L
    private var n = 0
    private val gaps = FloatArray(CAP)
    private var gapN = 0
    private var gapSum = 0.0
    private var burst = 0
    private var c1 = 0
    private var c3 = 0
    private var cOther = 0
    private var late = 0
    private var lossStep1 = 0
    private var lossStep3 = 0
    private val rels = IntArray(CAP)
    private val ex = FloatArray(CAP)
    private var relN = 0
    private var winMin = Int.MAX_VALUE
    private var espSum = 0.0
    private var espN = 0
    private var espMax = 0f
    private var procSumNs = 0L
    private var procN = 0
    private var procMaxNs = 0L
    private var writeMaxNs = 0L
    private var helloSent = 0
    private var helloFail = 0

    /**
     * Moi goi toi. hasSeq=false cho goi cu 12 byte (khong co so thu tu).
     * arrivalNs = System.nanoTime() ngay sau khi receive() tra ve.
     */
    fun onPacket(hasSeq: Boolean, seq: Int, hasTs: Boolean, espMicros: Int, arrivalNs: Long) {
        rollIfDue(arrivalNs)
        n++

        if (havePrev) {
            val g = (arrivalNs - prevArrival) / 1_000_000f
            if (gapN < CAP) gaps[gapN++] = g
            gapSum += g
            if (g < 0.5f) burst++
        }
        prevArrival = arrivalNs
        havePrev = true

        var delta = 1
        if (hasSeq) {
            if (havePrevSeq) {
                delta = (seq - prevSeq) and 0xFF
                when {
                    delta == 1 -> c1++
                    delta == 3 -> { c3++; lossStep1 += 2 }
                    delta == 0 || delta > 128 -> late++       // lap hoac toi sai thu tu
                    else -> { cOther++; lossStep1 += delta - 1; lossStep3 += max(0, delta - 3) }
                }
            }
            prevSeq = seq
            havePrevSeq = true
        }

        if (hasTs) {
            // Dong ho ESP lui hoac nhay > 10 s giua 2 goi = ESP khoi dong lai: dat lai moc do.
            val dEsp = espMicros - prevEsp                    // Int tran so co chu y: hieu van dung
            val rebooted = havePrevEsp && (dEsp < 0 || dEsp > 10_000_000)
            if (rebooted) resetBaseline()

            // ESP lay mau: khoang giua 2 mau theo dong ho ESP, chia theo so mau bi nhay.
            if (havePrevEsp && !rebooted && delta in 1..8) {
                val per = dEsp / 1000f / delta
                if (per > 0f && per < 1000f) {
                    espSum += per; espN++; espMax = max(espMax, per)
                }
            }
            prevEsp = espMicros
            havePrevEsp = true

            // Tre them: (luc nhan - luc ESP doc) - gia tri nho nhat gan day.
            val off = (arrivalNs / 1000).toInt() - espMicros
            if (!haveBase) { baseOff = off; haveBase = true }
            var rel = off - baseOff
            if (rel > REANCHOR_US || rel < -REANCHOR_US) {    // troi dong ho nhieu gio
                resetBaseline(); baseOff = off; haveBase = true; rel = 0
            }
            if (relN < CAP) rels[relN++] = rel
            if (rel < winMin) winMin = rel
        }
    }

    private fun resetBaseline() {
        haveBase = false
        ringN = 0; ringPos = 0
        relN = 0; winMin = Int.MAX_VALUE
    }

    /** Sau khi ghi xong xuong relay. */
    fun onProcessed(procNs: Long, writeNs: Long) {
        procSumNs += procNs
        procN++
        if (procNs > procMaxNs) procMaxNs = procNs
        if (writeNs > writeMaxNs) writeMaxNs = writeNs
    }

    fun onHello(ok: Boolean) {
        helloSent++
        if (!ok) helloFail++
    }

    fun onError(msg: String) {
        errors++
        lastError = msg
    }

    fun onRelayConnect() { relayConnects++ }

    /** Goi khi receive() het gio (khong co goi) de van chot cua so, hien dung "0 goi/s". */
    fun tick(now: Long) = rollIfDue(now)

    private fun rollIfDue(now: Long) {
        if (!started) { started = true; windowStart = now; return }
        val dur = now - windowStart
        if (dur < WINDOW_NS) return
        publish(now, dur)
        resetWindow()
        windowStart = now
    }

    private fun p95(a: FloatArray, count: Int): Float =
        if (count == 0) 0f else a[min(count - 1, (count * 0.95f).toInt())]

    private fun publish(now: Long, durNs: Long) {
        val pps = Math.round(n * 1e9 / durNs).toInt()

        Arrays.sort(gaps, 0, gapN)
        val gAvg = if (gapN > 0) (gapSum / gapN).toFloat() else 0f
        val gP95 = p95(gaps, gapN)
        val gMax = if (gapN > 0) gaps[gapN - 1] else 0f

        val nSeq = c1 + c3 + cOther
        val mode: String? = when {
            nSeq == 0 -> null
            c1 * 2 >= nSeq -> "UNICAST"
            c3 * 2 >= nSeq -> "BROADCAST"
            else -> "KHONG RO"
        }
        val lost = if (mode == "BROADCAST") lossStep3 / 3 else lossStep1

        var exAvg = 0f; var exP95 = 0f; var exMax = 0f
        val hasTs = relN > 0
        if (hasTs) {
            var base = winMin
            for (i in 0 until ringN) base = min(base, ring[i])
            var sum = 0.0
            for (i in 0 until relN) {
                val e = (rels[i] - base) / 1000f
                ex[i] = e; sum += e
            }
            Arrays.sort(ex, 0, relN)
            exAvg = (sum / relN).toFloat(); exP95 = p95(ex, relN); exMax = ex[relN - 1]
            ring[ringPos] = winMin
            ringPos = (ringPos + 1) % RING
            if (ringN < RING) ringN++
        }

        val extra = try { extraLine?.invoke() ?: "" } catch (_: Exception) { "" }
        val s = Snapshot(
            valid = true, atNs = now, atMs = System.currentTimeMillis(),
            pps = pps, mode = mode, lost = lost, late = late,
            gapAvg = gAvg, gapP95 = gP95, gapMax = gMax, burst = burst,
            hasTs = hasTs, extraAvg = exAvg, extraP95 = exP95, extraMax = exMax,
            espAvg = if (espN > 0) (espSum / espN).toFloat() else 0f, espMax = espMax,
            procAvgUs = if (procN > 0) (procSumNs / procN / 1000).toInt() else 0,
            procMaxUs = (procMaxNs / 1000).toInt(), writeMaxUs = (writeMaxNs / 1000).toInt(),
            helloSent = helloSent, helloFail = helloFail,
            errors = errors, lastError = lastError, relayConnects = relayConnects,
            extra = extra,
        )
        snapshot = s
        synchronized(history) {
            history.addLast(oneLine(s))
            while (history.size > HISTORY_LINES) history.removeFirst()
        }
        try { onRoll?.invoke(s) } catch (_: Exception) {}
    }

    private fun resetWindow() {
        n = 0; gapN = 0; gapSum = 0.0; burst = 0
        c1 = 0; c3 = 0; cOther = 0; late = 0; lossStep1 = 0; lossStep3 = 0
        relN = 0; winMin = Int.MAX_VALUE
        espSum = 0.0; espN = 0; espMax = 0f
        procSumNs = 0; procN = 0; procMaxNs = 0; writeMaxNs = 0
        helloSent = 0; helloFail = 0
    }

    // ---------------------------- hien thi ----------------------------

    private fun f1(x: Float) = String.format(Locale.US, "%.1f", x)

    /** Mot dong gon cho logcat / sao chep gui nguoi khac. */
    fun oneLine(s: Snapshot): String {
        val t = clock.format(Date(s.atMs))
        val mode = s.mode ?: "OLD12"
        val ex = if (s.hasTs) "${f1(s.extraAvg)}/${f1(s.extraP95)}/${f1(s.extraMax)}" else "-"
        val esp = if (s.hasTs) "${f1(s.espAvg)}/${f1(s.espMax)}" else "-"
        return "$t pps=${s.pps} mode=$mode lost=${s.lost} late=${s.late} " +
            "gap=${f1(s.gapAvg)}/${f1(s.gapP95)}/${f1(s.gapMax)} burst=${s.burst} " +
            "extra=$ex esp=$esp app=${s.procAvgUs}/${s.procMaxUs}/${s.writeMaxUs}us " +
            "hello=${s.helloSent}/${s.helloFail} err=${s.errors} conn=${s.relayConnects}"
    }

    /** Noi dung bang debug tren man hinh (goi tu luong UI). */
    fun render(): String {
        val s = snapshot
        if (!s.valid) return "Chưa có số liệu (chưa nhận gói nào từ ESP)"
        val sb = StringBuilder()
        val ageMs = (nowNs() - s.atNs) / 1_000_000
        if (ageMs > STALE_MS) sb.append("⚠ số liệu cũ ${ageMs / 1000}s - không có gói mới\n")
        sb.append("Nhận ${s.pps}/s  ${s.mode ?: "gói cũ 12B"}  mất ${s.lost}  muộn ${s.late}\n")
        sb.append("Cách nhau ms: tb ${f1(s.gapAvg)} p95 ${f1(s.gapP95)} max ${f1(s.gapMax)}\n")
        sb.append("Dồn (<0.5ms): ${s.burst}\n")
        if (s.hasTs) {
            sb.append("Trễ thêm ms: tb ${f1(s.extraAvg)} p95 ${f1(s.extraP95)} max ${f1(s.extraMax)}\n")
            sb.append("ESP lấy mẫu ms: tb ${f1(s.espAvg)} max ${f1(s.espMax)}\n")
        } else {
            sb.append("Trễ thêm: cần firmware v3.1 (có timestamp)\n")
        }
        sb.append("App xử lý µs: tb ${s.procAvgUs} max ${s.procMaxUs} | ghi relay max ${s.writeMaxUs}\n")
        sb.append("VGHI gửi ${s.helloSent} lỗi ${s.helloFail} | nối relay ${s.relayConnects} | lỗi vòng ${s.errors}")
        if (s.lastError.isNotEmpty()) sb.append("\nLỗi cuối: ${s.lastError}")
        if (s.extra.isNotEmpty()) sb.append("\n${s.extra}")
        return sb.toString()
    }

    /** Toi da ~2 phut gan nhat, moi giay 1 dong - de sao chep gui di. */
    fun history(): String = synchronized(history) { history.joinToString("\n") }
}

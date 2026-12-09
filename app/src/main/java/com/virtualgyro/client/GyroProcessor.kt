package com.virtualgyro.client

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

// Xu ly du lieu THO tu ESP8266 (firmware v3) thanh gyro rad/s de dua vao relay.
// Truoc day phan nay nam trong firmware (v2); gio ESP chi doc MPU6050 + gui di,
// app lam het: tru bias, tu hieu chinh khi nam yen, vung chet mem, do nhay.
//
// Goi UDP v3 tu ESP (16 byte; firmware v3.1 them 4 byte timestamp = 20 byte):
//   [0]      0xA5  (magic)
//   [1]      so thu tu (uint8, quay vong)
//   [2..15]  14 byte thanh ghi MPU6050 0x3B..0x48, big-endian, y nguyen:
//            AX AY AZ TEMP GX GY GZ  (moi gia tri int16)
//   [16..19] (chi v3.1) micros() cua ESP luc doc mau, uint32 little-endian
//            -> chi dung de do tre trong bang debug, khong anh huong gyro.
// Thang gyro +-1000 deg/s (GYRO_CONFIG = 0x10) -> 32.8 LSB/(deg/s).
//
// Class nay KHONG phu thuoc Android de test duoc tren JVM thuong.

/** Noi luu bias de lan mo app sau khoi do lai (SharedPreferences o service). */
interface BiasStore {
    /** deg/s, 3 phan tu; null neu chua co. */
    fun load(): FloatArray?
    fun save(bias: FloatArray)
}

class GyroProcessor(
    private val store: BiasStore? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    companion object {
        const val PACKET_LEN = 16
        const val PACKET_LEN_TS = 20
        const val PACKET_MAGIC = 0xA5

        // Phai khop SEND_HZ trong firmware. Chi dung de dinh cua so "nam yen"
        // ~1 giay; lech nhe chi doi do dai cua so, khong hong gi.
        const val SAMPLE_HZ = 200

        const val GYRO_LSB_PER_DPS = 32.8f   // thang +-1000 deg/s

        // Tu hieu chinh: 1 cua so 1 giay duoc coi la "nam yen" neu ca gyro lan
        // gia toc gan nhu khong dao dong. Tay cam luon rung hon muc nay.
        const val STILL_SAMPLES = SAMPLE_HZ
        const val STILL_GYRO_P2P = 1.5f      // deg/s, dinh-dinh
        const val STILL_ACCEL_P2P = 800      // ~0.05 g
        const val MAX_BIAS_DPS = 25.0f       // datasheet MPU6050: +-20 deg/s
        const val TRACK_LIMIT_DPS = 2.0f     // lech it: bam theo ngay
        const val RECOVER_WINDOWS = 5        // lech nhieu: can 5 giay yen lien tiep

        const val SAVE_INTERVAL_MS = 60_000L // han che ghi bo nho
        private val DEG_TO_RAD = (Math.PI / 180.0).toFloat()
    }

    // ---- Chinh o day (truoc nam trong firmware) ----
    @Volatile var sensitivity = 1.5f      // 1.0 = dung toc do xoay that
    @Volatile var deadzoneLow = 0.35f     // deg/s: duoi muc nay coi la dung yen
    @Volatile var deadzoneHigh = 1.0f     // deg/s: tren muc nay giu nguyen

    /** false cho toi khi cam bien nam yen ~1 giay lan dau (hoac co bias da luu). */
    @Volatile var calibrated = false
        private set

    // Thong tin goi vua xu ly xong (cho bang debug). Chi doc tu luong nhan.
    var lastSeq = 0
        private set
    var lastHasTs = false
        private set
    var lastEspMicros = 0
        private set

    /** Bias hien tai (deg/s) cua truc i - chi de hien thi debug. */
    fun biasDps(i: Int): Float = bias[i]

    private val bias = FloatArray(3)
    private val savedBias = FloatArray(3)
    private var haveSaved = false
    private var lastSaveMs = clockMs()

    // Cua so phat hien dung yen
    private var winCount = 0
    private val gMin = FloatArray(3)
    private val gMax = FloatArray(3)
    private val gSum = FloatArray(3)
    private val aMin = IntArray(3)
    private val aMax = IntArray(3)
    private val prevMean = FloatArray(3)
    private val mean = FloatArray(3)
    private var offRuns = 0

    // Mau hien tai (dung lai de khong cap phat moi goi)
    private val accel = IntArray(3)
    private val rate = FloatArray(3)

    init {
        val s = store?.load()
        if (s != null && s.size == 3 && s.all { it.isFinite() && abs(it) <= MAX_BIAS_DPS }) {
            for (i in 0 until 3) {
                bias[i] = s[i]
                savedBias[i] = s[i]
            }
            calibrated = true
            haveSaved = true
        }
    }

    /**
     * Xu ly 1 goi UDP. Tra false neu KHONG phai goi v3 (de service xu ly kieu
     * cu 12 byte). Neu true, [out] chua x,y,z (rad/s, da tru bias + vung chet +
     * do nhay); la 0,0,0 khi cam bien bao loi.
     */
    fun processPacket(buf: ByteArray, len: Int, out: FloatArray): Boolean {
        if ((len != PACKET_LEN && len != PACKET_LEN_TS) || (buf[0].toInt() and 0xFF) != PACKET_MAGIC) return false

        lastSeq = buf[1].toInt() and 0xFF
        lastHasTs = len == PACKET_LEN_TS
        if (lastHasTs) {
            lastEspMicros = (buf[16].toInt() and 0xFF) or
                ((buf[17].toInt() and 0xFF) shl 8) or
                ((buf[18].toInt() and 0xFF) shl 16) or
                ((buf[19].toInt() and 0xFF) shl 24)
        }

        for (i in 0 until 3) {
            accel[i] = s16(buf, 2 + 2 * i)
            // buf[8..9] la nhiet do - chua dung
            rate[i] = s16(buf, 10 + 2 * i) / GYRO_LSB_PER_DPS
        }
        out[0] = 0f; out[1] = 0f; out[2] = 0f

        // MPU vua bi sut nguon/reset (hoac ESP bao loi I2C bang goi toan 0):
        // binh thuong luon thay trong luc nen accel khong the = 0 het.
        if (accel[0] == 0 && accel[1] == 0 && accel[2] == 0) {
            winCount = 0
            return true
        }

        calibrate()

        for (i in 0 until 3) out[i] = rate[i] - bias[i]

        // Vung chet mem: tat nhieu khi dung yen ma khong bi "khung" khi ngam cham.
        val mag = sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2])
        var k = (mag - deadzoneLow) / (deadzoneHigh - deadzoneLow)
        if (k < 0f) k = 0f
        if (k > 1f) k = 1f

        val scale = k * sensitivity * DEG_TO_RAD
        for (i in 0 until 3) out[i] *= scale
        return true
    }

    private fun s16(b: ByteArray, off: Int): Int =
        (b[off].toInt() shl 8) or (b[off + 1].toInt() and 0xFF)

    // Goi moi mau. rate = deg/s CHUA tru bias.
    private fun calibrate() {
        for (i in 0 until 3) {
            if (winCount == 0) {
                gMin[i] = rate[i]
                gMax[i] = rate[i]
                gSum[i] = 0f
                aMin[i] = accel[i]
                aMax[i] = accel[i]
            }
            if (rate[i] < gMin[i]) gMin[i] = rate[i]
            if (rate[i] > gMax[i]) gMax[i] = rate[i]
            if (accel[i] < aMin[i]) aMin[i] = accel[i]
            if (accel[i] > aMax[i]) aMax[i] = accel[i]
            gSum[i] += rate[i]
        }
        if (++winCount < STILL_SAMPLES) return
        winCount = 0

        var err = 0f
        for (i in 0 until 3) {
            mean[i] = gSum[i] / STILL_SAMPLES
            if (gMax[i] - gMin[i] > STILL_GYRO_P2P ||
                aMax[i] - aMin[i] > STILL_ACCEL_P2P ||
                abs(mean[i]) > MAX_BIAS_DPS
            ) {
                offRuns = 0
                return  // dang cu dong
            }
            err = max(err, abs(mean[i] - bias[i]))
        }

        if (!calibrated) {
            for (i in 0 until 3) bias[i] = mean[i]
            calibrated = true
        } else if (err <= TRACK_LIMIT_DPS) {
            for (i in 0 until 3) bias[i] += 0.5f * (mean[i] - bias[i])
            offRuns = 0
        } else {
            // Lech nhieu: co the dang xoay rat deu chu khong phai bias sai. Chi
            // nhan khi nhieu cua so yen lien tiep cho cung mot ket qua.
            var same = offRuns > 0
            for (i in 0 until 3) {
                same = same && abs(mean[i] - prevMean[i]) < 0.3f
                prevMean[i] = mean[i]
            }
            offRuns = if (same) offRuns + 1 else 1
            if (offRuns < RECOVER_WINDOWS) return
            for (i in 0 until 3) bias[i] = mean[i]
            offRuns = 0
        }
        saveBiasIfChanged()
    }

    private fun saveBiasIfChanged() {
        val st = store ?: return
        val now = clockMs()
        if (haveSaved) {
            var diff = 0f
            for (i in 0 until 3) diff = max(diff, abs(bias[i] - savedBias[i]))
            if (diff < 0.3f || now - lastSaveMs < SAVE_INTERVAL_MS) return
        }
        st.save(bias.copyOf())
        for (i in 0 until 3) savedBias[i] = bias[i]
        haveSaved = true
        lastSaveMs = now
    }
}

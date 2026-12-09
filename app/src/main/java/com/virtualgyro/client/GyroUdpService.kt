package com.virtualgyro.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

// Nhan UDP tu ESP8266 (cong 47819), xu ly, roi day 12 byte (3 x float32 LE,
// rad/s) qua TCP loopback 127.0.0.1:8842 toi gyro_relay.
//
// Hai kieu goi (phan biet theo do dai):
//   - 16 byte (firmware v3): du lieu THO tu MPU6050. App tu lam het: tru bias,
//     tu hieu chinh khi nam yen, vung chet, do nhay -> xem GyroProcessor.
//   - 12 byte (firmware v1/v2): da xu ly san trong ESP, forward nguyen xi.
//
// "VGHI": cu ~0.5 giay app gui 4 byte nay ve ESP (dia chi lay tu goi vua nhan)
// de ESP biet dia chi dien thoai va chuyen tu broadcast sang unicast. Broadcast
// hay bi router giu lai den nhip DTIM roi moi phat -> tre + giat.
//
// Debug: LinkStats do moi giay (cach nhau giua cac goi, che do unicast/broadcast,
// mat goi, tre them theo timestamp ESP, thoi gian xu ly, loi vong nhan) -> hien o
// MainActivity va ghi logcat tag "VGDebug". unicastEnabled = tat/bat gui "VGHI"
// de so sanh unicast voi broadcast ngay tren may.
//
// Xu ly mat ket noi: soTimeout CHI la chu ky poll ngan (de vong lap khong
// block vinh vien), KHONG phai nguong mat ket noi. Nguong that
// (DISCONNECT_THRESHOLD_MS) tinh theo thoi gian thuc te ke tu goi cuoi cung
// nhan duoc (lastPacketAtMs) - chi khi im lang LIEN TUC qua het nguong nay
// moi gui 1 goi 12 byte toan 0 xuong relay (gyro ve 0,0,0 ngay).
//
// isPaused: co de MainActivity dieu khien nut "Tam dung"/"Tiep tuc". Dang
// tam dung van tiep tuc nhan+xu ly goi UDP (tranh don backlog, bias van duoc
// cap nhat), nhung KHONG forward xuong relay - va zero 1 lan luc vua chuyen
// sang tam dung, y het co che xu ly mat ket noi.
class GyroUdpService : Service() {

    companion object {
        private const val UDP_PORT = 47819
        private const val POLL_TIMEOUT_MS = 100          // chu ky kiem tra, KHONG phai nguong mat ket noi
        private const val DISCONNECT_THRESHOLD_MS = 600  // im lang LIEN TUC qua moc nay moi coi la mat
        private const val HELLO_EVERY_MS = 500L
        private const val NOTIF_EVERY_MS = 2000L         // Android gioi han toc do cap nhat thong bao
        private const val RELAY_HOST = "127.0.0.1"
        private const val RELAY_PORT = 8842
        private const val CHANNEL_ID = "gyro_service"
        private const val NOTIF_ID = 1
        private val HELLO = "VGHI".toByteArray(Charsets.US_ASCII)

        @Volatile var isServiceRunning = false
        @Volatile var isPaused = false

        /** So lieu duong truyen (bang debug o MainActivity). */
        val stats = LinkStats()

        /** false = ngung gui "VGHI": ESP quay lai broadcast sau ~3 giay (de so sanh). */
        @Volatile var unicastEnabled = true

        /** true khi dang nhan du lieu tho nhung cam bien chua nam yen de do bias. */
        @Volatile var needsCalibration = false
    }

    @Volatile private var running = false
    private var udpSocket: DatagramSocket? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        stats.onRoll = { Log.i("VGDebug", stats.oneLine(it)) }
        startForeground(NOTIF_ID, buildNotification("Đang chờ dữ liệu gyro..."))
        running = true
        isServiceRunning = true
        isPaused = false
        thread(start = true) { receiveLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        isServiceRunning = false
        needsCalibration = false
        try { udpSocket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun receiveLoop() {
        var relaySocket: Socket? = null
        val buf = ByteArray(64)
        val zeroBuf = ByteArray(12) // toan 0 san (3x float32 0.0f) - dung khi mat ket noi/tam dung
        val processor = GyroProcessor(PrefsBiasStore(applicationContext))
        stats.extraLine = {
            String.format(
                java.util.Locale.US, "Bias °/s %+.2f %+.2f %+.2f (%s)",
                processor.biasDps(0), processor.biasDps(1), processor.biasDps(2),
                if (processor.calibrated) "đã HC" else "chưa HC"
            )
        }
        val sample = FloatArray(3)
        val outBytes = ByteArray(12)
        val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        var packetCount = 0
        var connected = false
        var lastPacketAtMs = System.currentTimeMillis()
        var espAddr: java.net.InetAddress? = null
        var lastHelloAtMs = 0L
        var lastNotifAtMs = 0L

        while (running) {
            try {
                if (udpSocket == null) {
                    udpSocket = DatagramSocket(null).apply {
                        reuseAddress = true
                        soTimeout = POLL_TIMEOUT_MS
                        bind(InetSocketAddress(UDP_PORT))
                    }
                }
                if (relaySocket == null || relaySocket!!.isClosed) {
                    // NODELAY: moi mau 12 byte phai di ngay, khong cho gop (Nagle).
                    relaySocket = Socket(RELAY_HOST, RELAY_PORT).apply { tcpNoDelay = true }
                    stats.onRelayConnect()
                }

                // Bao dia chi dien thoai cho ESP (loi o day KHONG duoc lam rot vong lap).
                val addr = espAddr
                val nowMs = System.currentTimeMillis()
                if (unicastEnabled && addr != null && nowMs - lastHelloAtMs >= HELLO_EVERY_MS) {
                    lastHelloAtMs = nowMs
                    var ok = true
                    try {
                        udpSocket!!.send(DatagramPacket(HELLO, HELLO.size, addr, UDP_PORT))
                    } catch (_: Exception) { ok = false }
                    stats.onHello(ok)
                }

                val packet = DatagramPacket(buf, buf.size)
                try {
                    udpSocket!!.receive(packet)
                } catch (e: SocketTimeoutException) {
                    // Chi la 1 chu ky poll khong co goi - CHUA chac mat ket noi that.
                    stats.tick(System.nanoTime())
                    val silentForMs = System.currentTimeMillis() - lastPacketAtMs
                    if (connected && (isPaused || silentForMs >= DISCONNECT_THRESHOLD_MS)) {
                        connected = false
                        needsCalibration = false
                        try {
                            relaySocket?.getOutputStream()?.write(zeroBuf)
                        } catch (_: Exception) {
                            try { relaySocket?.close() } catch (_: Exception) {}
                            relaySocket = null
                        }
                        updateNotification(if (isPaused) "Đã tạm dừng - gyro về 0" else "Mất kết nối ESP8266 - gyro đã về 0")
                    }
                    continue
                }

                val t0 = System.nanoTime()  // luc app nhan goi (dung do cach nhau / tre them)

                // v3 (16/20 byte, tho) -> xu ly trong app; v1/v2 (12 byte) -> da xu ly san.
                val isRaw = processor.processPacket(buf, packet.length, sample)
                if (isRaw) {
                    stats.onPacket(true, processor.lastSeq, processor.lastHasTs, processor.lastEspMicros, t0)
                } else if (packet.length == 12) {
                    stats.onPacket(false, 0, false, 0, t0)
                }
                if (isRaw || packet.length == 12) {
                    lastPacketAtMs = System.currentTimeMillis()
                    espAddr = packet.address

                    val calibrating = isRaw && !processor.calibrated
                    if (calibrating != needsCalibration) {
                        needsCalibration = calibrating
                        lastNotifAtMs = 0L  // doi trang thai -> cap nhat thong bao ngay
                    }

                    if (isPaused) {
                        // Van nhan de khong don backlog, nhung khong forward.
                        if (connected) {
                            connected = false
                            try {
                                relaySocket?.getOutputStream()?.write(zeroBuf)
                            } catch (_: Exception) {
                                try { relaySocket?.close() } catch (_: Exception) {}
                                relaySocket = null
                            }
                            updateNotification("Đã tạm dừng - gyro về 0")
                        }
                    } else {
                        if (!connected) {
                            connected = true
                            lastNotifAtMs = System.currentTimeMillis()
                            updateNotification("Đã kết nối lại - nhận từ ${packet.address.hostAddress}")
                        }
                        val tw = System.nanoTime()
                        if (isRaw) {
                            outBuf.putFloat(0, sample[0])
                            outBuf.putFloat(4, sample[1])
                            outBuf.putFloat(8, sample[2])
                            relaySocket!!.getOutputStream().write(outBytes, 0, 12)
                        } else {
                            relaySocket!!.getOutputStream().write(buf, 0, 12)
                        }
                        val t1 = System.nanoTime()
                        stats.onProcessed(t1 - t0, t1 - tw)
                        packetCount++
                        val t = System.currentTimeMillis()
                        if (t - lastNotifAtMs >= NOTIF_EVERY_MS) {
                            lastNotifAtMs = t
                            updateNotification(
                                if (needsCalibration) "Đang hiệu chỉnh - đặt cảm biến nằm yên ~1 giây"
                                else "Đã nhận $packetCount gói từ ${packet.address.hostAddress}"
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                // relay chưa chạy (chưa root/module chưa load) hoặc mất kết nối TCP -> đóng, thử lại
                // (mỗi lần vào đây vòng nhận đứng 500 ms: bảng debug đếm "lỗi vòng" + "lỗi cuối")
                stats.onError("${e.javaClass.simpleName}: ${e.message}")
                try { relaySocket?.close() } catch (_: Exception) {}
                relaySocket = null
                connected = false
                Thread.sleep(500)
            }
        }
        try { relaySocket?.close() } catch (_: Exception) {}
    }

    private fun buildNotification(text: String): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Virtual Gyro", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Virtual Gyro")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
    }

    // notify() la loi goi binder, doi khi mat vai chuc ms: dua sang luong chinh de
    // luong nhan UDP khong bi dung (tranh "khung" dinh ky moi lan cap nhat thong bao).
    private fun updateNotification(text: String) {
        mainHandler.post {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        }
    }
}

// Luu bias trong SharedPreferences: mo lai app la co ngay, khong phai do lai.
private class PrefsBiasStore(ctx: Context) : BiasStore {
    private val prefs = ctx.getSharedPreferences("gyro_bias", Context.MODE_PRIVATE)

    override fun load(): FloatArray? {
        if (!prefs.contains("bx") || !prefs.contains("by") || !prefs.contains("bz")) return null
        return floatArrayOf(
            prefs.getFloat("bx", 0f), prefs.getFloat("by", 0f), prefs.getFloat("bz", 0f)
        )
    }

    override fun save(bias: FloatArray) {
        prefs.edit()
            .putFloat("bx", bias[0]).putFloat("by", bias[1]).putFloat("bz", bias[2])
            .apply()
    }
}

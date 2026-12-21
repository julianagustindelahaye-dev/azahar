// Copyright 2026 Azahar Emulator Project contributors
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.display

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress
import kotlin.concurrent.thread
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.features.settings.model.BooleanSetting
import org.citra.citra_emu.features.settings.model.CitraSettings
import org.citra.citra_emu.features.settings.model.IntSetting
import org.citra.citra_emu.features.settings.utils.SettingsFile
import org.citra.citra_emu.utils.Log

/**
 * Sends the 3DS bottom screen to another Android device over UDP and receives its touches.
 *
 * Idea: Azahar already renders a "secondary display" into an arbitrary Surface. Here that
 * Surface is the input surface of an H.264 encoder, so the secondary window (layout
 * BOTTOM_SCREEN, 320x240) is encoded directly on the GPU/encoder with no copies.
 * Touches received from the client are injected through the existing secondary-window
 * touch entry points. Wire format: see PROTOCOL.md.
 */
class RemoteScreenStreamer {

    companion object {
        /** True while this fork streams instead of using a real secondary display. */
        @Volatile
        var active = false

        const val PORT = 5001
        // Azahar fuerza un tamaño mínimo de ventana según el layout principal (hasta 720x240 o
        // 400x480). Si la superficie es más chica, el layout queda más grande que la imagen y
        // los toques se corren. 800x600 (4:3) supera todos los mínimos y la pantalla inferior
        // (320x240) la llena exacta, a escala 2.5.
        const val WIDTH = 800
        const val HEIGHT = 600
        const val BITRATE = 5_000_000
        const val FPS = 60
        private const val MAX_PAYLOAD = 1200
        private const val HEADER = 9
        private const val MAX_FRAGS = 200
        private const val CLIENT_TIMEOUT_NS = 3_000_000_000L

        /** Bits del mensaje de botones: A B X Y L R START SELECT UP DOWN LEFT RIGHT ZL ZR. */
        private val BUTTON_CODES = intArrayOf(
            NativeLibrary.ButtonType.BUTTON_A, NativeLibrary.ButtonType.BUTTON_B,
            NativeLibrary.ButtonType.BUTTON_X, NativeLibrary.ButtonType.BUTTON_Y,
            NativeLibrary.ButtonType.TRIGGER_L, NativeLibrary.ButtonType.TRIGGER_R,
            NativeLibrary.ButtonType.BUTTON_START, NativeLibrary.ButtonType.BUTTON_SELECT,
            NativeLibrary.ButtonType.DPAD_UP, NativeLibrary.ButtonType.DPAD_DOWN,
            NativeLibrary.ButtonType.DPAD_LEFT, NativeLibrary.ButtonType.DPAD_RIGHT,
            NativeLibrary.ButtonType.BUTTON_ZL, NativeLibrary.ButtonType.BUTTON_ZR
        )

        /** Forces "secondary display enabled, layout = bottom screen". */
        fun configureSettings() {
            val s = CitraSettings.activeSettings
            s.setByCurrentState(BooleanSetting.ENABLE_SECONDARY_DISPLAY, true)
            s.setByCurrentState(
                IntSetting.SECONDARY_DISPLAY_LAYOUT,
                SecondaryDisplayLayout.BOTTOM_SCREEN.int
            )
            SettingsFile.saveSetting(BooleanSetting.ENABLE_SECONDARY_DISPLAY, s)
            SettingsFile.saveSetting(IntSetting.SECONDARY_DISPLAY_LAYOUT, s)
        }
    }

    @Volatile private var running = false
    @Volatile private var client: SocketAddress? = null
    @Volatile private var lastSeen = 0L
    @Volatile private var framesOut = 0    // frames que salieron del codificador
    @Volatile private var touchesRx = 0    // toques recibidos del cliente
    @Volatile private var buttonMask = 0   // botones que el cliente tiene apretados
    private val lastAxes = IntArray(4)      // lx, ly, rx, ry enviados al emulador

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var socket: DatagramSocket? = null
    private val threads = mutableListOf<Thread>()

    private fun createCodec(cbr: Boolean): MediaCodec {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT)
        fmt.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2) // red de seguridad; el resto a demanda
        fmt.setInteger(
            MediaFormat.KEY_PROFILE,
            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
        )
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0) // tiempo real
        fmt.setInteger("prepend-sps-pps-to-idr-frames", 1) // lo respetan varios fabricantes
        if (Build.VERSION.SDK_INT >= 29) fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        if (cbr) {
            fmt.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            c.release()
            throw e
        }
        return c
    }

    fun start() {
        if (running) return
        running = true
        active = true

        val c = try {
            createCodec(true)
        } catch (e: Exception) {
            Log.warning("RemoteScreenStreamer: CBR no soportado, reintento sin CBR")
            createCodec(false)
        }
        val surface = c.createInputSurface()
        c.start()
        codec = c
        inputSurface = surface

        val sock = DatagramSocket(null)
        sock.reuseAddress = true
        sock.bind(InetSocketAddress(PORT))
        socket = sock

        threads.add(thread(name = "remote-rx", isDaemon = true) { rxLoop(sock) })
        threads.add(thread(name = "remote-tx", isDaemon = true) { txLoop(c, sock) })

        // El renderer nativo dibuja la "pantalla secundaria" en esta Surface.
        NativeLibrary.secondarySurfaceChanged(surface)
        Log.debug("RemoteScreenStreamer: escuchando en UDP $PORT, ${WIDTH}x$HEIGHT")
    }

    fun stop() {
        if (!running) return
        running = false
        active = false
        releaseAll()
        try { NativeLibrary.secondarySurfaceDestroyed() } catch (_: Throwable) {}
        socket?.close()
        threads.forEach { it.interrupt() }
        threads.forEach { try { it.join(300) } catch (_: Exception) {} }
        threads.clear()
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        codec = null
        inputSurface = null
        socket = null
        client = null
    }

    fun requestKeyFrame() {
        try {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (_: Exception) {}
    }

    /** Recibe HELLO / TOUCH / REQ_IDR del cliente. */
    private fun rxLoop(s: DatagramSocket) {
        val buf = ByteArray(64)
        val p = DatagramPacket(buf, buf.size)
        var lastSeq = 0
        var haveSeq = false
        var lastBtnSeq = 0
        var haveBtnSeq = false
        var touching = false

        while (running) {
            try {
                p.length = buf.size
                s.receive(p)
            } catch (e: Exception) {
                if (!running) break else continue
            }
            if (p.length < 1) continue

            val from = p.socketAddress
            if (client != from) {          // cliente nuevo (o cambió de puerto)
                client = from
                haveSeq = false
                haveBtnSeq = false
                releaseAll()
                requestKeyFrame()
            }
            lastSeen = System.nanoTime()

            when (buf[0].toInt()) {
                1 -> sendStatus(s, from)
                3 -> requestKeyFrame()
                5 -> if (p.length >= 11) {
                    val bseq = ((buf[1].toInt() and 0xFF) shl 24) or ((buf[2].toInt() and 0xFF) shl 16) or
                        ((buf[3].toInt() and 0xFF) shl 8) or (buf[4].toInt() and 0xFF)
                    if (!(haveBtnSeq && (bseq - lastBtnSeq) <= 0)) {
                        haveBtnSeq = true
                        lastBtnSeq = bseq
                        applyButtons(((buf[5].toInt() and 0xFF) shl 8) or (buf[6].toInt() and 0xFF))
                        applyAxes(buf[7].toInt(), buf[8].toInt(), buf[9].toInt(), buf[10].toInt())
                    }
                }
                4 -> if (p.length >= 7) {
                    val bseq = ((buf[1].toInt() and 0xFF) shl 24) or ((buf[2].toInt() and 0xFF) shl 16) or
                        ((buf[3].toInt() and 0xFF) shl 8) or (buf[4].toInt() and 0xFF)
                    if (!(haveBtnSeq && (bseq - lastBtnSeq) <= 0)) {
                        haveBtnSeq = true
                        lastBtnSeq = bseq
                        applyButtons(((buf[5].toInt() and 0xFF) shl 8) or (buf[6].toInt() and 0xFF))
                    }
                }
                2 -> if (p.length >= 10) {
                    val seq = ((buf[1].toInt() and 0xFF) shl 24) or
                        ((buf[2].toInt() and 0xFF) shl 16) or
                        ((buf[3].toInt() and 0xFF) shl 8) or (buf[4].toInt() and 0xFF)
                    val stale = haveSeq && (seq - lastSeq) <= 0
                    if (!stale) {
                        touchesRx++
                        haveSeq = true
                        lastSeq = seq
                        val down = buf[5].toInt() != 0
                        // El cliente manda coordenadas normalizadas 0..65535 sobre la imagen
                        val nx = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
                        val ny = ((buf[8].toInt() and 0xFF) shl 8) or (buf[9].toInt() and 0xFF)
                        val x = nx * (WIDTH - 1) / 65535f
                        val y = ny * (HEIGHT - 1) / 65535f
                        if (down) {
                            if (!touching) {
                                touching = true
                                NativeLibrary.onSecondaryTouchEvent(x, y, true)
                            } else {
                                NativeLibrary.onSecondaryTouchMoved(x, y)
                            }
                        } else if (touching) {
                            touching = false
                            NativeLibrary.onSecondaryTouchEvent(0f, 0f, false)
                        }
                    }
                }
            }
        }
        if (touching) NativeLibrary.onSecondaryTouchEvent(0f, 0f, false)
    }

    /** Suelta todo: botones y sticks. */
    private fun releaseAll() {
        applyButtons(0)
        applyAxes(0, 0, 0, 0)
    }

    /** Sticks del cliente (-127..127, y positivo = abajo, igual que el overlay de Azahar). */
    @Synchronized
    private fun applyAxes(lx: Int, ly: Int, rx: Int, ry: Int) {
        val nl = intArrayOf(lx.coerceIn(-127, 127), ly.coerceIn(-127, 127))
        val nr = intArrayOf(rx.coerceIn(-127, 127), ry.coerceIn(-127, 127))
        if (nl[0] != lastAxes[0] || nl[1] != lastAxes[1]) {
            lastAxes[0] = nl[0]; lastAxes[1] = nl[1]
            NativeLibrary.onGamePadMoveEvent(
                "DualScreenRemote", NativeLibrary.ButtonType.STICK_LEFT, nl[0] / 127f, nl[1] / 127f
            )
        }
        if (nr[0] != lastAxes[2] || nr[1] != lastAxes[3]) {
            lastAxes[2] = nr[0]; lastAxes[3] = nr[1]
            NativeLibrary.onGamePadMoveEvent(
                "DualScreenRemote", NativeLibrary.ButtonType.STICK_C, nr[0] / 127f, nr[1] / 127f
            )
        }
    }

    /** Aplica el estado de botones del cliente; solo manda al emulador los que cambiaron. */
    @Synchronized
    private fun applyButtons(newMask: Int) {
        val changed = newMask xor buttonMask
        if (changed == 0) return
        for (i in BUTTON_CODES.indices) {
            if (((changed shr i) and 1) != 0) {
                val pressed = ((newMask shr i) and 1) != 0
                NativeLibrary.onGamePadEvent("DualScreenRemote", BUTTON_CODES[i], if (pressed) 1 else 0)
            }
        }
        buttonMask = newMask
    }

    /** Respuesta al HELLO: 9 bytes [0x80][framesOut u32][touchesRx u32] para diagnóstico. */
    private fun sendStatus(s: DatagramSocket, to: SocketAddress) {
        val b = ByteArray(9)
        b[0] = 0x80.toByte()
        val f = framesOut
        b[1] = (f ushr 24).toByte(); b[2] = (f ushr 16).toByte()
        b[3] = (f ushr 8).toByte(); b[4] = f.toByte()
        val t = touchesRx
        b[5] = (t ushr 24).toByte(); b[6] = (t ushr 16).toByte()
        b[7] = (t ushr 8).toByte(); b[8] = t.toByte()
        try { s.send(DatagramPacket(b, b.size, to)) } catch (_: Exception) {}
    }

    /** Saca los frames del encoder, los parte en paquetes UDP y los manda al cliente. */
    private fun txLoop(c: MediaCodec, s: DatagramSocket) {
        val info = MediaCodec.BufferInfo()
        var csd: ByteArray? = null
        var frameId = 0
        val pkt = ByteArray(HEADER + MAX_PAYLOAD)
        val dp = DatagramPacket(pkt, pkt.size)

        while (running) {
            val i = try {
                c.dequeueOutputBuffer(info, 10_000)
            } catch (e: IllegalStateException) {
                break
            } catch (e: Exception) {
                if (!running) break else continue
            }

            if (client != null && System.nanoTime() - lastSeen > CLIENT_TIMEOUT_NS) {
                client = null   // el cliente se fue: dejamos de transmitir
                releaseAll() // y soltamos sus botones
            }
            if (i < 0) continue

            val out = c.getOutputBuffer(i)
            if (out != null && info.size > 0) {
                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    val b = ByteArray(info.size)
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    out.get(b)
                    csd = b
                } else {
                    framesOut++
                    val dest = client
                    if (dest != null) {
                        val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val cfg = csd
                        val prefix = if (key && cfg != null) cfg.size else 0
                        val frame = ByteArray(prefix + info.size)
                        if (prefix > 0 && cfg != null) System.arraycopy(cfg, 0, frame, 0, prefix)
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        out.get(frame, prefix, info.size)

                        val cnt = (frame.size + MAX_PAYLOAD - 1) / MAX_PAYLOAD
                        if (cnt in 1..MAX_FRAGS) {
                            val id = frameId++
                            for (k in 0 until cnt) {
                                val off = k * MAX_PAYLOAD
                                val len = minOf(MAX_PAYLOAD, frame.size - off)
                                pkt[0] = (id ushr 24).toByte()
                                pkt[1] = (id ushr 16).toByte()
                                pkt[2] = (id ushr 8).toByte()
                                pkt[3] = id.toByte()
                                pkt[4] = (k ushr 8).toByte()
                                pkt[5] = k.toByte()
                                pkt[6] = (cnt ushr 8).toByte()
                                pkt[7] = cnt.toByte()
                                pkt[8] = if (key) 1 else 0
                                System.arraycopy(frame, off, pkt, HEADER, len)
                                dp.setData(pkt, 0, HEADER + len)
                                dp.socketAddress = dest
                                try { s.send(dp) } catch (_: Exception) {}
                            }
                        } else {
                            requestKeyFrame()
                        }
                    }
                }
            }
            try { c.releaseOutputBuffer(i, false) } catch (_: Exception) {}
        }
    }
}

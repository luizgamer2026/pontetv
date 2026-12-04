package com.pontetv.tv

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent

/**
 * Converte o teclado e o mouse USB da TV em relatórios HID para o celular.
 *
 * v2.16: teclado e mouse têm travas SEPARADAS. Antes as duas partes usavam a mesma trava (@Synchronized no objeto): a thread do serviço de
 * bloqueio (que precisa responder ao sistema rápido) esperava a thread principal terminar de tratar até 1000 eventos/s do mouse, e se a
 * principal fosse tirada da CPU com a trava na mão, a resposta da tecla atrasava (o Android não dá prioridade à thread que segura a trava).
 */
object InputBridge {
    private val kbLock = Any()
    private val msLock = Any()
    private val keys = ArrayList<Int>()
    private var mods = 0
    @Volatile private var buttons = 0
    private var accX = 0f
    private var accY = 0f
    private var accV = 0f
    private var accH = 0f

    /** true enquanto o teclado/mouse da TV estão controlando o celular. */
    @Volatile var capturing = false

    /** Diagnóstico: pior tempo entre o evento nascer (teclado/mouse USB) e o app da TV processá-lo. Alto = a TV está sobrecarregada. */
    @Volatile var deliveryMaxMs = 0
    @Volatile var deliveryMaxAt = 0L
    @Volatile var deliveryMaxKind = ""
    /** Quantas entregas demoraram 200 ms ou mais (e quando foi a última). */
    @Volatile var spikes = 0
    @Volatile var lastSpikeAt = 0L
    /** Diagnóstico do teclado: eventos recebidos, quando/qual foi o último, teclas sem mapeamento HID e teclas que o app acha que estão apertadas. */
    @Volatile var keyEvents = 0
    @Volatile var lastKeyAt = 0L
    @Volatile var lastKeyName = ""
    @Volatile var unmapped = 0
    @Volatile var lastUnmapped = ""
    @Volatile var overflow = 0   // vezes que passou de 6 teclas ao mesmo tempo
    /** Eventos de tecla descartados por serem repetidos ou mais velhos que um que já foi aplicado (o sistema às vezes entrega a mesma tecla pelo serviço e depois pela tela). */
    @Volatile var dupes = 0
    /** Movimentos de mouse que chegaram ao app por segundo (ritmo real do mouse na TV; 1000 = mouse gamer de 1000 Hz, que sobrecarrega o filtro do sistema). */
    @Volatile var mouseRate = 0
    @Volatile var mouseRateMax = 0
    private var mWinAt = 0L
    private var mWinN = 0
    /** Quando chegou o último evento de teclado/mouse (para o bloqueio inteligente só religar com tudo parado). */
    @Volatile var lastInputAt = 0L
    private val names = HashMap<Int, String>()
    // último evento aplicado por tecla física (aparelho + scancode): evita que um DOWN atrasado, que o sistema reenvia depois do tempo limite,
    // chegue DEPOIS do UP e deixe a tecla presa (o UP já tinha sido consumido pelo serviço, ninguém mais solta a tecla)
    private val lastT = HashMap<Long, Long>()
    private val lastA = HashMap<Long, Int>()
    fun resetDiag() {
        deliveryMaxMs = 0; deliveryMaxAt = 0L; deliveryMaxKind = ""; spikes = 0; lastSpikeAt = 0L
        keyEvents = 0; lastKeyAt = 0L; lastKeyName = ""; unmapped = 0; lastUnmapped = ""; overflow = 0; dupes = 0; mouseRateMax = 0
    }

    /** Nada apertado agora (teclas, modificadores e botões do mouse). */
    fun idle(): Boolean = buttons == 0 && synchronized(kbLock) { keys.isEmpty() && mods == 0 }

    /** Teclas apertadas segundo o estado interno do app (o que ele manda ao celular agora). Só na thread principal. */
    fun heldText(): String = synchronized(kbLock) {
        val sb = StringBuilder()
        val m = arrayOf("Ctrl", "Shift", "Alt", "Meta", "CtrlD", "ShiftD", "AltD", "MetaD")
        for (i in 0..7) if ((mods and (1 shl i)) != 0) sb.append(m[i]).append(' ')
        for (u in keys) sb.append(names[u] ?: "%02x".format(u)).append(' ')
        if (sb.isEmpty()) "nenhuma" else sb.toString().trim()
    }
    private fun noteDelivery(eventTime: Long, kind: String) {
        val now = SystemClock.uptimeMillis()
        lastInputAt = now
        val d = (now - eventTime).toInt()
        if (d >= 200) { spikes++; lastSpikeAt = now }
        if (d > deliveryMaxMs) { deliveryMaxMs = d; deliveryMaxAt = now; deliveryMaxKind = kind }
        // o mouse passa pelo MESMO caminho do filtro no sistema da TV: é um sensor de atraso que funciona antes de qualquer tecla (modo inteligente)
        if (kind == "mouse") KeyFilterService.mouseProbe(d, now)
    }

    /** A tecla deste evento está apertada agora? (um "soltar" que chega sem o dispositivo — USB que sumiu — precisa ser aceito.) */
    fun isHeld(e: KeyEvent): Boolean = synchronized(kbLock) {
        val u = HidKeys.usage(e)
        if (u == 0) false
        else if (u in 0xE0..0xE7) (mods and (1 shl (u - 0xE0))) != 0 else keys.contains(u)
    }

    fun isKeyboard(e: KeyEvent): Boolean {
        val d = e.device ?: return false
        return d.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
            (d.sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
    }

    // ---------------- teclado ----------------
    fun key(e: KeyEvent) = synchronized(kbLock) { keyLocked(e) }

    private fun keyLocked(e: KeyEvent) {
        noteDelivery(e.eventTime, "tecla")
        if (e.action != KeyEvent.ACTION_DOWN && e.action != KeyEvent.ACTION_UP) return
        val down = e.action == KeyEvent.ACTION_DOWN
        // mesma tecla física, evento repetido ou mais velho que o último aplicado: ignora
        val id = (e.deviceId.toLong() shl 16) or (if (e.scanCode > 0) e.scanCode else 1000 + e.keyCode).toLong()
        val pt = lastT[id]
        if (pt != null && (e.eventTime < pt || (e.eventTime == pt && e.action == lastA[id]))) { dupes++; return }
        lastT[id] = e.eventTime; lastA[id] = e.action
        val u = HidKeys.usage(e)
        val nm = KeyEvent.keyCodeToString(e.keyCode).removePrefix("KEYCODE_")
        keyEvents++; lastKeyAt = SystemClock.uptimeMillis(); lastKeyName = (if (down) "↓" else "↑") + nm
        // quem repete a tecla é o celular; mas uma repetição de tecla que o app não tem como apertada é um "apertar" que se perdeu: aceita
        if (down && e.repeatCount > 0 && isHeld(e)) return
        if (u == 0) { unmapped++; lastUnmapped = nm; return }
        if (u in 0xE0..0xE7) {
            val bit = 1 shl (u - 0xE0)
            mods = if (down) (mods or bit) else (mods and bit.inv())
        } else if (down) {
            names[u] = nm
            if (!keys.contains(u)) {
                // 6 teclas é o limite do relatório HID. Antes, com 6 "presas" por "soltar" perdido, o teclado parava de aceitar teclas novas:
                // agora a mais antiga sai e a nova entra (nunca fica morto).
                if (keys.size >= 6) { keys.removeAt(0); overflow++ }
                keys.add(u)
            }
        } else {
            keys.removeAll { it == u }
        }
        sendKeys()
    }

    private fun sendKeys() {
        val r = ByteArray(HidDescriptor.KEYBOARD_SIZE)
        r[0] = mods.toByte()
        for (i in keys.indices) r[2 + i] = keys[i].toByte()
        HidLink.send(HidDescriptor.ID_KEYBOARD, r)
    }

    // ---------------- mouse ----------------
    /** Ponteiro capturado: o Android entrega só deslocamentos relativos (o cursor some da TV). */
    fun captured(e: MotionEvent) = synchronized(msLock) { capturedLocked(e) }

    private fun countMove(now: Long) {
        mWinN++
        if (now - mWinAt >= 1000L) { mouseRate = mWinN; if (mWinN > mouseRateMax) mouseRateMax = mWinN; mWinN = 0; mWinAt = now }
    }

    private fun capturedLocked(e: MotionEvent) {
        noteDelivery(e.eventTime, "mouse")
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                countMove(SystemClock.uptimeMillis())
                var dx = e.x
                var dy = e.y
                for (i in 0 until e.historySize) { dx += e.getHistoricalX(i); dy += e.getHistoricalY(i) }
                accX += dx; accY += dy
                flush()
            }
            MotionEvent.ACTION_SCROLL -> {
                accV += e.getAxisValue(MotionEvent.AXIS_VSCROLL)
                accH += e.getAxisValue(MotionEvent.AXIS_HSCROLL)
                flush()
            }
        }
        buttons(e)
    }

    /** Para TVs que não liberam a captura: usa os eixos relativos que o Android informa em todo evento de mouse. */
    fun softRelative(e: MotionEvent) = synchronized(msLock) { softLocked(e) }

    private fun softLocked(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.historySize) {
                    accX += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, 0, i)
                    accY += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, 0, i)
                }
                accX += e.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                accY += e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                flush()
            }
            MotionEvent.ACTION_SCROLL -> {
                accV += e.getAxisValue(MotionEvent.AXIS_VSCROLL)
                accH += e.getAxisValue(MotionEvent.AXIS_HSCROLL)
                flush()
            }
        }
        buttons(e)
    }

    private fun buttons(e: MotionEvent) {
        val cur = e.buttonState and 0x1F // esquerdo, direito, meio, voltar, avançar (mesma ordem do HID)
        if (cur != buttons) {
            flush()
            buttons = cur
            sendMouse(0, 0, 0, 0)
        }
    }

    /** Manda o movimento acumulado na hora; quem dita o ritmo e soma o excesso é o HidLink. */
    private fun flush() {
        var guard = 0
        while (guard++ < 64) {
            val ix = accX.toInt().coerceIn(-127, 127)
            val iy = accY.toInt().coerceIn(-127, 127)
            val iv = accV.toInt().coerceIn(-127, 127)
            val ih = accH.toInt().coerceIn(-127, 127)
            if (ix == 0 && iy == 0 && iv == 0 && ih == 0) break
            accX -= ix; accY -= iy; accV -= iv; accH -= ih
            sendMouse(ix, iy, iv, ih)
        }
    }

    private fun sendMouse(x: Int, y: Int, v: Int, h: Int) {
        HidLink.sendMouse(buttons, x, y, v, h)
    }

    /** Solta todas as teclas e botões no celular (ao parar de controlar, trocar de app ou desconectar). */
    fun releaseAll() { releaseKeys(); releaseMouse() }

    /** Só o teclado (v2.17: um soluço do USB do mouse não solta mais as teclas que estão apertadas no jogo). */
    fun releaseKeys() { synchronized(kbLock) { keys.clear(); mods = 0; sendKeys() } }

    /** Só o mouse (botões e movimento acumulado). */
    fun releaseMouse() { synchronized(msLock) { buttons = 0; accX = 0f; accY = 0f; accV = 0f; accH = 0f; sendMouse(0, 0, 0, 0) } }
}

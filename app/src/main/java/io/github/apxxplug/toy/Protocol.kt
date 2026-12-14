package io.github.apxxplug.toy

/**
 * XMoment "broadcast" toy protocol (AP69, AP81, AP74 ... every catalog entry with isBleDevice=false).
 *
 * Toy never accepts a connection. Phone sends commands as BLE advertisement manufacturer data:
 *   company id 0x5A53, payload = 4A 54 AA + 14-byte frame.
 *
 * Plain frame: [addr, counter, cmd, p1, p2, 0 x8, checksum]
 *   addr    0xFF = every toy in range, else device id the toy reports in its own advertisement
 *   counter bumps on every new command so toy can tell a new command from a repeat
 * Obfuscation: key = addr xor 0x68, bytes 1..12 xor key, byte 13 = sum of bytes 0..12 (after xor).
 *
 * Worked out for interoperability; matches the independent S0nna/XmomentBridge implementation.
 */
object Protocol {
    const val COMPANY_ID = 0x5A53
    const val BROADCAST: Int = 0xFF

    const val CMD_BATTERY = 0x10 // battery query; AP81 never answers (it only listens)
    const val CMD_START = 0x20 // sent by vendor app on "connect"
    const val CMD_POWER_OFF = 0x21 // vendor app never sends it; AP81 ignores it
    const val CMD_VIBRATE = 0x33 // p1 = motor A 0..100, p2 = motor B 0..100
    const val CMD_LAMP = 0x50 // light/heat toggle on toys that have one, not AP81

    private val PREFIX = byteArrayOf(0x4A, 0x54, 0xAA.toByte())

    fun vibrate(level: Int, addr: Int = BROADCAST, counter: Int): ByteArray {
        val v = level.coerceIn(0, 100)
        return payload(addr, counter, CMD_VIBRATE, v, v) // single motor: vendor app sends same value twice
    }

    fun payload(addr: Int, counter: Int, cmd: Int, p1: Int = 0, p2: Int = 0): ByteArray {
        val frame = IntArray(14)
        frame[0] = addr and 0xFF
        frame[1] = counter and 0xFF
        frame[2] = cmd and 0xFF
        frame[3] = p1 and 0xFF
        frame[4] = p2 and 0xFF
        val key = frame[0] xor 0x68
        for (i in 1..12) frame[i] = frame[i] xor key
        frame[13] = frame.take(13).sum() and 0xFF
        return PREFIX + ByteArray(14) { frame[it].toByte() }
    }
}

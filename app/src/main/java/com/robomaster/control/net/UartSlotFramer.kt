package com.robomaster.control.net

import com.robomaster.control.laser.LaserProtocol

/**
 * USB-UART 字节流 → 60B 定长槽。
 *
 * 与旧的 `LaserStreamFramer` 的区别：
 * - 输出统一 60B 槽（主控 39B 补零），网络层不再关心两类帧长度不同；
 * - **兼容主控帧后续改成 60B**：主控帧校验通过后，如果紧跟的 21 字节全是 0，
 *   就认为固件已经补零到 60B，一次吃掉 60 字节。这样固件升级前后都不用改 App。
 *
 * 帧同步沿用原策略：帧头不对滑 1 字节；校验失败计数并滑 1 字节。
 *
 * ## 2026-12 环形缓冲溢出保护
 *
 * 老实现直接 `buf[tail] = b` 再前进：一旦 `tail` 追上 `head`（队列满），
 * 这个字节会覆盖**最旧**的那个字节，而 `head` 不动 —— 于是 `available()`
 * 突然变得不可信，整块 8KB 缓冲的内容被"静默清零"式地打乱，之后所有帧都切错。
 * 现在写之前先判满：满了就推进 `head` 丢掉最旧字节，并把丢弃量记进
 * [overflowDrops]（同时也算一次坏帧），至少让问题是可观测的，而不是黑箱。
 *
 * 容量可注入（[ringSize]）只为让自测能用小缓冲**真实触发**满分支；
 * 生产路径一律用默认 8192。
 */
class UartSlotFramer(
    /** 环形缓冲容量（字节）。默认 [RING_SIZE]；自测用小容量触发"满"分支 */
    private val ringSize: Int = RING_SIZE
) {

    private val buf = ByteArray(ringSize)
    private var head = 0
    private var tail = 0

    var lidarFrames = 0L; private set
    var mcuFrames = 0L; private set
    var badFrames = 0L; private set

    /** 因环形缓冲已满而被丢掉的最旧字节数（0 = 从未溢出） */
    var overflowDrops = 0L; private set

    fun feed(data: ByteArray, out: MutableList<ByteArray>) {
        for (b in data) {
            if (isFull(head, tail, ringSize)) {
                // 满：丢最旧字节，保证新字节仍能入队（帧同步会自己重新找帧头）
                head = (head + 1) % ringSize
                overflowDrops++
                badFrames++
            }
            buf[tail] = b
            tail = (tail + 1) % ringSize
            extract(out)
        }
    }

    private fun available(): Int = (tail - head + ringSize) % ringSize

    private fun at(i: Int): Int = buf[(head + i) % ringSize].toInt() and 0xFF

    private fun extract(out: MutableList<ByteArray>) {
        while (true) {
            val avail = available()
            if (avail < 2) return
            val h = (at(0) shl 8) or at(1)

            when (h) {
                NetProto.H_LIDAR -> {
                    if (avail < NetProto.LEN_LIDAR) return
                    val frame = ByteArray(NetProto.LEN_LIDAR)
                    for (i in frame.indices) frame[i] = buf[(head + i) % ringSize]
                    if (LaserProtocol.isLidarFrame(frame)) {
                        out += frame
                        lidarFrames++
                        head = (head + NetProto.LEN_LIDAR) % ringSize
                    } else {
                        badFrames++
                        head = (head + 1) % ringSize
                    }
                }

                NetProto.H_MCU_UP -> {
                    if (avail < NetProto.LEN_MCU) return
                    val frame = ByteArray(NetProto.LEN_MCU)
                    for (i in frame.indices) frame[i] = buf[(head + i) % ringSize]
                    if (LaserProtocol.parseMaster(frame) == null) {
                        badFrames++
                        head = (head + 1) % ringSize
                    } else {
                        // 固件已补零到 60B 时，把尾部 21 个零一起吃掉
                        val padded = avail >= NetProto.SLOT &&
                            (NetProto.LEN_MCU until NetProto.SLOT).all { at(it) == 0 }
                        out += UartSlot.mcu(frame)
                        mcuFrames++
                        head = (head + if (padded) NetProto.SLOT else NetProto.LEN_MCU) % ringSize
                    }
                }

                else -> head = (head + 1) % ringSize
            }
        }
    }

    companion object {
        private const val RING_SIZE = 8192

        /**
         * 环形队列满判据：环形缓冲要留一个空位区分"空"与"满"，
         * 所以能在途的字节上限是 cap - 1。
         * 单独抽成函数便于自测（见 `SelftestNet.framerOverflowTests`）。
         */
        internal fun isFull(head: Int, tail: Int, cap: Int = RING_SIZE): Boolean =
            (tail + 1) % cap == head
    }
}

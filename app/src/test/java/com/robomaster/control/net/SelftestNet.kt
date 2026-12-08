package com.robomaster.control.net

import com.robomaster.control.laser.LaserProtocol

/**
 * 非图传流编解码自测（纯 Kotlin，无 Android 依赖）。
 *
 * 运行方式与仓库其它自测一致（用 Android Studio 自带 kotlinc，把 net 目录下的
 * NetProto / PacketCodec / FecBlock / UartSlot / UartSlotFramer 连同
 * video/ReedSolomon.kt、laser/LaserProtocol.kt 和本文件一起编译）：
 *
 *     kotlinc [上述源文件] -include-runtime -d st_net.jar && java -jar st_net.jar
 *
 * 期望：全部 PASS（末行 `net selftest: N/N`）。
 */
object SelftestNet {

    private var passed = 0
    private var failed = 0

    @JvmStatic
    fun main(args: Array<String>) {
        slotTests()
        packetTests()
        fecTests()
        keepAliveTests()
        framerTests()
        framerOverflowTests()
        uartLinkSeqTests()
        uartLinkRobustnessTests()
        println("net selftest: $passed/${passed + failed}")
        if (failed > 0) kotlin.system.exitProcess(1)
    }

    private fun check(name: String, ok: Boolean, detail: String = "") {
        if (ok) {
            passed++
        } else {
            failed++
            println("FAIL  $name  $detail")
        }
    }

    private fun slotTests() {
        val lidar = ByteArray(60) { (it * 7).toByte() }
        lidar[0] = 0x55; lidar[1] = 0xAA.toByte()
        val l = UartSlot.lidar(lidar)
        check("雷达槽长度", l.size == 60)
        check("雷达槽帧头", NetProto.headerOf(l) == NetProto.H_LIDAR)

        val mcu = ByteArray(39) { 1 }
        mcu[0] = 0xAA.toByte(); mcu[1] = 0x55
        val m = UartSlot.mcu(mcu)
        check("主控槽补零到 60", m.size == 60 && (39 until 60).all { m[it] == 0.toByte() })
        check("补零不污染原帧", (0 until 39).all { m[it] == mcu[it] })

        // 原始字节分片：55B/槽，末片按 len 截断
        val raw = ByteArray(120) { it.toByte() }
        val slots = UartSlot.uartDown(raw)
        check("120B 分 3 槽", slots.size == 3)
        val back = slots.flatMap { UartSlot.uartPayload(it)!!.toList() }.toByteArray()
        check("原始字节往返一致", back.contentEquals(raw))
        check("分片槽帧头", slots.all { NetProto.headerOf(it) == NetProto.H_UART_DOWN })

        val op = UartSlot.localOp(NetProto.OP_SWITCH_IP, byteArrayOf(192.toByte(), 168.toByte(), 1, 5))
        check("本机操作帧头", NetProto.headerOf(op) == NetProto.H_LOCAL)
        check("本机操作参数", UartSlot.localOpArg(op).contentEquals(byteArrayOf(192.toByte(), 168.toByte(), 1, 5)))
        check("本机操作不写 UART", UartSlot.uartPayload(op) == null)
    }

    private fun packetTests() {
        val slots = (0 until 20).map { i -> ByteArray(60) { (i + it).toByte() } }
        val payload = ByteArray(20 * 60)
        slots.forEachIndexed { i, s -> System.arraycopy(s, 0, payload, i * 60, 60) }
        val pkt = Packet(0, 7, 3, 2, 20, 1234, payload)
        val bytes = pkt.encode()
        check("20 槽包大小 1216", bytes.size == 1216)

        val d = Packet.decode(bytes)
        check("包头往返", d != null && d.seq == 7 && d.blockId == 3 &&
            d.shardStart == 2 && d.count == 20 && d.payload.size == 1200)

        val bad = bytes.copyOf()
        bad[5] = (bad[5].toInt() xor 0xFF).toByte()
        check("CRC 拒绝篡改", Packet.decode(bad) == null)

        bad[3] = NetProto.F_PARITY.toByte()
        check("magic 之外仍需 CRC", Packet.decode(bad) == null)

        val long = Packet(NetProto.F_LONG, 1, 9, 0, 1, 0, ByteArray(700) { 2 })
        val ld = Packet.decode(long.encode())
        check("长帧往返", ld != null && ld.isLong && ld.payload.size == 700)

        check("去重键一致", pkt.dedupeKey() == Packet.decode(bytes)!!.dedupeKey())
    }

    private fun fecTests() {
        val data = (0 until 5).map { i -> ByteArray(60) { ((i * 60 + it) % 251).toByte() } }
        val parity = FecBlock.encode(data)

        val withMissing = arrayOfNulls<ByteArray>(5)
        data.forEachIndexed { i, b -> if (i != 2) withMissing[i] = b }
        val rec = FecBlock.recover(withMissing, parity)
        check("丢 1 槽可恢复", rec != null && rec.first == 2 && rec.second.contentEquals(data[2]))

        val twoMissing = arrayOfNulls<ByteArray>(5)
        data.forEachIndexed { i, b -> if (i != 1 && i != 3) twoMissing[i] = b }
        check("丢 2 槽拒绝恢复", FecBlock.recover(twoMissing, parity) == null)

        val noParity = arrayOfNulls<ByteArray>(5)
        data.forEachIndexed { i, b -> if (i != 0) noParity[i] = b }
        check("校验丢失拒绝恢复", FecBlock.recover(noParity, null) == null)
    }

    private fun keepAliveTests() {
        val ka = UartSlot.keepAlive(41, 123456789L)
        check("KA 帧头", UartSlot.isKeepAlive(ka))
        check("KA 序号", UartSlot.kaSeq(ka) == 41)
        check("KA 时间戳", UartSlot.kaTs(ka) == 123456789L and 0xFFFFFFFFL)
        check("KA CRC", NetProto.crc16(ka, 0, 58) == NetProto.u16(ka, 58))
    }

    private fun framerTests() {
        val framer = UartSlotFramer()

        val lidar = ByteArray(60)
        lidar[0] = 0x55; lidar[1] = 0xAA.toByte()
        lidar[4] = 5; lidar[5] = 0
        lidar[6] = 100; lidar[7] = 0        // 起始角 100 (0.01°)
        lidar[56] = 0x4C; lidar[57] = 0x04  // 终止角 1100 → 跨度 1000，合法
        for (i in 8 until 56) lidar[i] = (i % 250).toByte()

        val master = LaserProtocol.buildMaster(LaserProtocol.MASTER_UP_TYPE, 3, IntArray(16) { it })
        val stream = lidar + master
        val out = ArrayList<ByteArray>()
        framer.feed(stream, out)

        check("切出 2 槽", out.size == 2)
        check("雷达槽帧头", out.getOrNull(0)?.let { NetProto.headerOf(it) } == NetProto.H_LIDAR)
        check("主控槽补零", out.getOrNull(1)?.let { it.size == 60 && (39 until 60).all { i -> it[i] == 0.toByte() } } == true)
        check("正常流不产生溢出", framer.overflowDrops == 0L)
    }

    /**
     * 环形缓冲溢出保护（2026-12 修复点）。
     *
     * 先说清楚这条分支有多难走到：`feed()` 是逐字节"写入 → 立刻抽帧"，缓冲区容量
     * 8192 而最长帧才 60B，因此**正常输入下永远填不满**（20KB 垃圾突发也填不满，
     * 见下面的用例）。它是给"驱动/固件一次吐出有帧头但永远凑不齐的畸形数据"这种
     * 异常情况兜底的，所以这里用两种方式验证：
     *
     * 1. 直接验证满判据（[UartSlotFramer.isFull]）的语义；
     * 2. 用容量 8 的实例构造必然淤积的输入（`55 AA` 帧头 + 60B 帧永远塞不下），
     *    让"满"分支真的执行，确认它丢最旧、计数、且不产生假槽、不抛异常。
     */
    private fun framerOverflowTests() {
        // 满判据本身：留一个空位区分空/满
        check("满判据-压满为真", UartSlotFramer.isFull(0, 8191, 8192))
        check("满判据-差一字节为假", !UartSlotFramer.isFull(0, 8190, 8192))
        check("满判据-空队列为假", !UartSlotFramer.isFull(0, 0, 8192))
        check("满判据-回绕后仍成立", UartSlotFramer.isFull(100, 99, 8192))

        val tiny = UartSlotFramer(ringSize = 8)
        val out = ArrayList<ByteArray>()
        // 0x55 0xAA 是合法雷达帧头，但 60B 帧在 8B 缓冲里永远凑不齐 → 必然触发"满"
        tiny.feed(byteArrayOf(0x55, 0xAA.toByte()) + ByteArray(18) { 0x00 }, out)

        check("溢出-保护被触发", tiny.overflowDrops >= 1L, "drops=${tiny.overflowDrops}")
        check("溢出-同时计入坏帧", tiny.badFrames >= tiny.overflowDrops,
            "bad=${tiny.badFrames} drops=${tiny.overflowDrops}")
        check("溢出-不产生假槽", out.isEmpty() && tiny.lidarFrames == 0L, "out=${out.size}")
        check("溢出-下次写入仍能入队（不卡死）",
            runCatching { tiny.feed(ByteArray(16) { 0x33 }, out) }.isSuccess &&
                tiny.overflowDrops >= 1L)

        // 生产容量下，>8KB 的垃圾突发既不会溢出，也不会打乱后续合法帧
        val framer = UartSlotFramer()
        val junk = ByteArray(20000) { 0x11 }      // 帧头 0x1111 → 逐字节滑动丢弃
        framer.feed(junk, ArrayList())
        check("溢出-20KB 垃圾不触发满分支", framer.overflowDrops == 0L,
            "drops=${framer.overflowDrops}（逐字节抽帧能自清）")

        val lidar = ByteArray(60)
        lidar[0] = 0x55; lidar[1] = 0xAA.toByte()
        lidar[4] = 5; lidar[5] = 0
        lidar[6] = 100; lidar[7] = 0
        lidar[56] = 0x4C; lidar[57] = 0x04
        for (i in 8 until 56) lidar[i] = (i % 250).toByte()
        val out2 = ArrayList<ByteArray>()
        framer.feed(lidar, out2)
        check("溢出-垃圾流后仍可切出雷达槽", out2.size == 1 &&
            NetProto.headerOf(out2[0]) == NetProto.H_LIDAR, "out=${out2.size}")

        // 同一实例继续喂第二个合法帧：状态没被垃圾流带歪
        val out3 = ArrayList<ByteArray>()
        framer.feed(lidar, out3)
        check("溢出-连续两帧都正确", out3.size == 1 && framer.lidarFrames == 2L,
            "lidarFrames=${framer.lidarFrames}")
    }

    /**
     * UartLink 取号并发安全（2026-12 修复点）。
     *
     * `seq` 原来是普通 Int：调用线程的 sendJson 与 net-sender 线程的 sendSlots
     * 并发 `seq++`，读-改-写丢失会让两个包拿到同一个 seq；接收端按
     * (seq, blockId, shardStart) 去重，后一个包会被当成重放副本丢掉。
     * 现在 seq 是 AtomicInteger，8 线程 × 2000 次必须拿满 16000 个互不相同的号。
     */
    private fun uartLinkSeqTests() {
        val link = UartLink("127.0.0.1")
        val perThread = 2000
        val threads = 8
        val seen = java.util.Collections.synchronizedSet(HashSet<Int>(threads * perThread * 2))
        val dup = java.util.concurrent.atomic.AtomicInteger()
        val go = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(threads)
        repeat(threads) {
            Thread {
                go.await()
                repeat(perThread) {
                    val s = link.nextSeq()
                    if (!seen.add(s)) dup.incrementAndGet()
                }
                done.countDown()
            }.apply { isDaemon = true }.start()
        }
        go.countDown()
        val finished = done.await(20, java.util.concurrent.TimeUnit.SECONDS)

        check("并发取号-线程按时完成", finished)
        check("并发取号-无重复", dup.get() == 0, "dup=${dup.get()}")
        check("并发取号-数量正确", seen.size == threads * perThread,
            "seen=${seen.size} 期望=${threads * perThread}")
        check("并发取号-序号就落在 16 位内", seen.all { it in 0..0xFFFF })

        // 自增严格单调（单线程视角）：连续取号的差值恒为 1
        val a = link.nextSeq()
        val b = link.nextSeq()
        check("并发取号-单线程连续", (b - a) and 0xFFFF == 1, "a=$a b=$b")
    }

    /**
     * 收包路径的健壮性（2026-12 加固）。
     *
     * 两条底线：
     * 1) 畸形/截断的包只能计入 rxBad，绝不能抛异常打断收包线程；
     * 2) 下游消费者（写串口/业务回调）抛异常时必须被隔离，不能连累链路
     *    （UDP 会丢后续包，TCP 会直接断连重连）。
     */
    private fun uartLinkRobustnessTests() {
        val link = UartLink("127.0.0.1")

        // 1) 截断包 / 垃圾字节
        val before = link.snapshot().rxBad
        check("收包-短包不抛",
            runCatching { link.dispatch(ByteArray(8), 8) }.isSuccess)
        check("收包-短包计入 rxBad", link.snapshot().rxBad > before,
            "rxBad=${link.snapshot().rxBad}")
        val junk = ByteArray(64) { (it * 31).toByte() }
        check("收包-垃圾包不抛",
            runCatching { link.dispatch(junk, junk.size) }.isSuccess)

        // 2) 包里声明的槽数与负载不符 → decode 拒绝（不会越界 copyOfRange）
        val slot = UartSlot.localOp(NetProto.OP_RESET_STATS)
        val badPayload = ByteArray(NetProto.SLOT / 2)     // 半个槽
        val badPkt = Packet(0, 1, 0, 0, 1, 0, badPayload).encode()
        val bad1 = link.snapshot().rxBad
        check("收包-槽数与负载不符被拒",
            runCatching { link.dispatch(badPkt, badPkt.size) }.isSuccess &&
                link.snapshot().rxBad > bad1, "rxBad=${link.snapshot().rxBad}")

        // 3) 消费者抛异常：链路不能死，且错误被记录
        var calls = 0
        link.onSlot = { _ -> calls++; throw IllegalStateException("consumer boom") }
        val goodPkt = Packet(0, 2, 0, 0, 1, 0, slot).encode()
        val ok = runCatching { link.dispatch(goodPkt, goodPkt.size) }
        check("收包-消费者抛异常不外泄", ok.isSuccess, "err=${ok.exceptionOrNull()?.message}")
        check("收包-消费者确实被调用", calls == 1, "calls=$calls")
        check("收包-消费者异常被记录", link.snapshot().lastError.contains("下行槽处理异常"),
            "lastError=${link.snapshot().lastError}")
        // 抛过一次之后还能继续收包
        val rxBefore = link.snapshot().rxPackets
        val pkt2 = Packet(0, 3, 0, 0, 1, 0, slot).encode()
        check("收包-异常后仍可继续收包",
            runCatching { link.dispatch(pkt2, pkt2.size) }.isSuccess &&
                link.snapshot().rxPackets > rxBefore, "calls=$calls")

        // 4) 长帧分片组被滥用也不应无限堆积（frags 上限 64）
        for (i in 0 until 200) {
            val frag = Packet(NetProto.F_LONG, 100 + i, i, 0, 2, 0, ByteArray(10)).encode()
            runCatching { link.dispatch(frag, frag.size) }
        }
        check("收包-半截长帧不堆积", runCatching { link.dispatch(goodPkt, goodPkt.size) }.isSuccess)
        link.onSlot = null
    }
}

package dexpatcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PoolInjector.InsnPatch.insertBeforeReturn]：在每个 `return-void` **之前**插入指令
 * （artifact-pipeline 第③层兜底 `inject-direct-load.py` 的字节层等价）。
 *
 * 关键判据：
 * 1. **每个** return-void 前都插了（不是只插最后一个 —— Compose 的 onCreate 有多条返回路径）
 * 2. `registers_size` +1（新增一个局部寄存器）
 * 3. 原指令里参数区寄存器号整体 +1（见 [RegisterRenumber]）
 * 4. 插入的 invoke 的 method_idx 被正确回填
 */
class InsertBeforeReturnTest {

    /** 造一条 `invoke-static {v0}, <待回填>` (35c, 3 字)。 */
    private fun invokeStaticV0(): ShortArray = shortArrayOf(
        // 35c: op | G<<8 | A<<12 —— 1 个寄存器（A=1），G=0
        (0x71 or (1 shl 12)).toShort(),
        0,          // method_idx 占位（要回填）
        (0).toShort(),   // C = v0
    )

    @Test
    fun `每个 return-void 前都插入了指令（不是只插最后一个）`() {
        val dex = SynthDex.hostTwoReturns()
        val before = SynthDex.insns(dex, "Lt/Host;", "run")
        assertEquals("前置：应有 2 个 return-void",
            2, before.count { it.opcode.name == "return-void" })

        val r = PoolInjector.addMethodRefs(
            dex,
            refs = listOf(PoolInjector.MethodRefRequest("Lt/Host;", "helper", emptyList(), "V")),
            insnPatch = PoolInjector.InsnPatch(
                classType = "Lt/Host;", methodName = "run", methodSig = "()V",
                newInsns = shortArrayOf(),
                methodIdxWords = emptyList(),
                insertBeforeReturn = invokeStaticV0(),
                beforeReturnMethodIdxWord = 1,
                beforeReturnMethodRef = 0,
            ),
        )
        assertTrue("应成功：$r", r is PoolInjector.Result.Ok)
        val out = (r as PoolInjector.Result.Ok).dex

        val after = SynthDex.insns(out, "Lt/Host;", "run")
        assertEquals("插入后应有 2 个 return-void 不变",
            2, after.count { it.opcode.name == "return-void" })
        assertEquals("应有 2 条 invoke-static（每个 return 前一条）",
            2, after.count { it.opcode.name == "invoke-static" })
        // 顺序：nop, invoke, return, nop, invoke, return
        val names = after.map { it.opcode.name }
        assertEquals(
            listOf("nop", "invoke-static", "return-void", "nop", "invoke-static", "return-void"),
            names,
        )
    }

    @Test
    fun `registers_size 被加了 1`() {
        val dex = SynthDex.hostTwoReturns(registers = 4)
        val co = SynthDex.codeOff(dex, "Lt/Host;", "run")
        val oldRegs = DexBuffer(dex).u16(co + DexFormat.CI_REGISTERS_SIZE)
        assertEquals(4, oldRegs)

        val r = PoolInjector.addMethodRefs(
            dex, listOf(PoolInjector.MethodRefRequest("Lt/Host;", "helper", emptyList(), "V")),
            PoolInjector.InsnPatch(
                classType = "Lt/Host;", methodName = "run", methodSig = "()V",
                newInsns = shortArrayOf(), methodIdxWords = emptyList(),
                insertBeforeReturn = invokeStaticV0(),
                beforeReturnMethodIdxWord = 1, beforeReturnMethodRef = 0,
            ),
        ) as PoolInjector.Result.Ok
        val co2 = SynthDex.codeOff(r.dex, "Lt/Host;", "run")
        assertEquals("registers_size 应 +1", 5, DexBuffer(r.dex).u16(co2 + DexFormat.CI_REGISTERS_SIZE))
    }

    @Test
    fun `插入的 invoke 的 method_idx 被回填成 helper`() {
        val dex = SynthDex.hostTwoReturns()
        val r = PoolInjector.addMethodRefs(
            dex, listOf(PoolInjector.MethodRefRequest("Lt/Host;", "helper", emptyList(), "V")),
            PoolInjector.InsnPatch(
                classType = "Lt/Host;", methodName = "run", methodSig = "()V",
                newInsns = shortArrayOf(), methodIdxWords = emptyList(),
                insertBeforeReturn = invokeStaticV0(),
                beforeReturnMethodIdxWord = 1, beforeReturnMethodRef = 0,
            ),
        ) as PoolInjector.Result.Ok

        val after = SynthDex.insns(r.dex, "Lt/Host;", "run")
        val invokes = after.filter { it.opcode.name == "invoke-static" }
        assertEquals(2, invokes.size)
        invokes.forEach { ins ->
            assertEquals("应指向 Lt/Host;->helper()V", "Lt/Host;->helper()V", SynthDex.refName(ins))
        }
    }

    @Test
    fun `带 debug_info 的方法被拒绝（多点插入需分段平移）`() {
        val dex = SynthDex.host()   // host() 默认带 2 行 debug_info
        val r = PoolInjector.addMethodRefs(
            dex, listOf(PoolInjector.MethodRefRequest("Lt/Host;", "helper", emptyList(), "V")),
            PoolInjector.InsnPatch(
                classType = "Lt/Host;", methodName = "run", methodSig = "()V",
                newInsns = shortArrayOf(), methodIdxWords = emptyList(),
                insertBeforeReturn = invokeStaticV0(),
                beforeReturnMethodIdxWord = 1, beforeReturnMethodRef = 0,
            ),
        )
        assertTrue("应 Failed，实际 $r", r is PoolInjector.Result.Failed)
        assertTrue(
            "原因应提到 debug_info",
            (r as PoolInjector.Result.Failed).reason.contains("debug_info"),
        )
    }

    @Test
    fun `产物能被 dexlib2 完整解析`() {
        val dex = SynthDex.hostTwoReturns()
        val r = PoolInjector.addMethodRefs(
            dex, listOf(PoolInjector.MethodRefRequest("Lt/Host;", "helper", emptyList(), "V")),
            PoolInjector.InsnPatch(
                classType = "Lt/Host;", methodName = "run", methodSig = "()V",
                newInsns = shortArrayOf(), methodIdxWords = emptyList(),
                insertBeforeReturn = invokeStaticV0(),
                beforeReturnMethodIdxWord = 1, beforeReturnMethodRef = 0,
            ),
        ) as PoolInjector.Result.Ok
        assertNotNull("dexlib2 应能解析", SynthDex.parse(r.dex))
    }
}

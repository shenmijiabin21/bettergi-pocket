package com.bettergi.pocket.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 触点状态机的规则单测。注入是否真的被系统接受只能在真机验证，
 * 这里锁住的是「每次注入携带全部触点、顺序稳定、动作下标正确」这些不能出错的部分。
 */
class PointerStreamTest {

    @Test
    fun `第一个触点用 DOWN 且只带一个指针`() {
        val stream = PointerStream()
        val frame = stream.down("pad", 100, 200)!!

        assertEquals(PointerEventKind.DOWN, frame.kind)
        assertEquals(0, frame.actionIndex)
        assertEquals(1, frame.pointerCount)
        assertTrue(frame.startsStream)
        assertFalse(frame.endsStream)
        assertEquals(100f, frame.xs[0], 0f)
        assertEquals(200f, frame.ys[0], 0f)
    }

    @Test
    fun `第二个触点用 POINTER_DOWN 且事件包含全部触点`() {
        val stream = PointerStream()
        stream.down("pad", 10, 20)
        val frame = stream.down("drag", 30, 40)!!

        assertEquals(PointerEventKind.POINTER_DOWN, frame.kind)
        assertEquals(1, frame.actionIndex)
        assertEquals(2, frame.pointerCount)
        assertEquals(10f, frame.xs[0], 0f)
        assertEquals(30f, frame.xs[1], 0f)
    }

    @Test
    fun `移动只改目标触点且顺序不变`() {
        val stream = PointerStream()
        stream.down("pad", 10, 20)
        stream.down("drag", 30, 40)
        val frame = stream.move("drag", 55, 66)!!

        assertEquals(PointerEventKind.MOVE, frame.kind)
        assertEquals(2, frame.pointerCount)
        assertEquals(10f, frame.xs[0], 0f)
        assertEquals(55f, frame.xs[1], 0f)
        assertEquals(66f, frame.ys[1], 0f)
    }

    @Test
    fun `抬起非最后一个触点用 POINTER_UP 且事件仍包含它`() {
        val stream = PointerStream()
        stream.down("pad", 10, 20)
        stream.down("drag", 30, 40)
        val frame = stream.up("pad")!!

        assertEquals(PointerEventKind.POINTER_UP, frame.kind)
        assertEquals(0, frame.actionIndex)
        // 事件必须还带着被抬起的触点，否则 InputDispatcher 会判定指针不一致。
        assertEquals(2, frame.pointerCount)
        assertEquals(1, stream.size())
        assertEquals(listOf("drag"), stream.names())
    }

    @Test
    fun `最后一个触点抬起用 UP 并结束整条流`() {
        val stream = PointerStream()
        stream.down("pad", 10, 20)
        val frame = stream.up("pad")!!

        assertEquals(PointerEventKind.UP, frame.kind)
        assertTrue(frame.endsStream)
        assertTrue(stream.isEmpty)
    }

    @Test
    fun `同名再次按下只算移动不会新增指针`() {
        val stream = PointerStream()
        stream.down("pad", 10, 20)
        val frame = stream.down("pad", 15, 25)!!

        assertEquals(PointerEventKind.MOVE, frame.kind)
        assertEquals(1, stream.size())
        assertEquals(15f, frame.xs[0], 0f)
    }

    @Test
    fun `releaseAll 按后进先出抬起并以 UP 收尾`() {
        val stream = PointerStream()
        stream.down("pad", 1, 1)
        stream.down("drag", 2, 2)
        stream.down("btn:jump", 3, 3)

        val frames = stream.releaseAll()

        assertEquals(3, frames.size)
        assertEquals(PointerEventKind.POINTER_UP, frames[0].kind)
        assertEquals(2, frames[0].actionIndex) // btn:jump 在下标 2
        assertEquals(PointerEventKind.POINTER_UP, frames[1].kind)
        assertEquals(1, frames[1].actionIndex) // 抬起 btn:jump 后 drag 变成下标 1
        assertEquals(PointerEventKind.UP, frames[2].kind)
        assertEquals(0, frames[2].actionIndex)
        assertTrue(stream.isEmpty)
    }

    @Test
    fun `指针编号在同一条流内不重复`() {
        val stream = PointerStream()
        val a = stream.down("pad", 1, 1)!!
        val b = stream.down("drag", 2, 2)!!
        val c = stream.down("btn:jump", 3, 3)!!

        val ids = listOf(a.pointerIds[0], b.pointerIds[1], c.pointerIds[2])
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `非法输入不产生事件`() {
        val stream = PointerStream()
        assertNull(stream.down("", 1, 1))
        assertNull(stream.down("pad", -1, 1))
        assertNull(stream.move("pad", 1, 1))
        assertNull(stream.up("pad"))
        assertTrue(stream.isEmpty)
    }

    @Test
    fun `clear 丢弃状态且不产生事件`() {
        val stream = PointerStream()
        stream.down("pad", 1, 1)
        stream.clear()

        assertTrue(stream.isEmpty)
        assertTrue(stream.releaseAll().isEmpty())
    }

    /**
     * 真机实测：`injectInputEvent` 对指针编号 ≥ 32 的事件同步返回 false，
     * 编号一旦自增越界，整条注入通道就此永久失效（自动对话约 7 秒后必现）。
     */
    @Test
    fun `连续注入两百次指针编号始终小于 32`() {
        val stream = PointerStream()
        repeat(200) { i ->
            val frame = stream.down("tap#$i", 10, 20)!!
            assertTrue("第 $i 次注入的指针编号越界：${frame.pointerIds[0]}", frame.pointerIds[0] in 0..31)
            stream.up("tap#$i")
        }
    }

    @Test
    fun `抬起后编号立即归还并复用`() {
        val stream = PointerStream()
        val first = stream.down("a", 1, 1)!!
        stream.up("a")
        val second = stream.down("b", 2, 2)!!

        assertEquals(first.pointerIds[0], second.pointerIds[0])
    }

    @Test
    fun `forget 归还编号`() {
        val stream = PointerStream()
        val a = stream.down("a", 1, 1)!!
        stream.down("b", 2, 2)
        assertTrue(stream.forget("a"))
        val c = stream.down("c", 3, 3)!!

        // 流里还留着 b，新触点排在 actionIndex 位置而不是 0。
        assertEquals(1, c.actionIndex)
        assertEquals(a.pointerIds[0], c.pointerIds[c.actionIndex])
    }

    @Test
    fun `32 个编号占满后拒绝新增触点`() {
        val stream = PointerStream()
        repeat(PointerStream.MAX_POINTER_IDS) { i -> assertNotNull(stream.down("f$i", 1, 1)) }

        assertNull(stream.down("overflow", 1, 1))
        assertEquals(PointerStream.MAX_POINTER_IDS, stream.size())
    }
}

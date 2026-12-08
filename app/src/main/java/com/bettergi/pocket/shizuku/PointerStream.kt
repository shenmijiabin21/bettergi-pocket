package com.bettergi.pocket.shizuku

/**
 * 触点状态机：把「按名称管理的触点」翻译成一次注入需要的全部信息。
 *
 * 纯逻辑，不依赖任何 Android 类，方便单测。规则与 AOSP `InputDispatcher` 的多触点一致性检查对齐：
 * - 每次注入都携带**当前全部触点**，顺序固定为按下顺序（LinkedHashMap）。
 * - 第一个触点用 [PointerEventKind.DOWN]，其后用 [PointerEventKind.POINTER_DOWN]。
 * - 抬起时事件里仍要包含被抬起的触点，`actionIndex` 指向它，发送后才从状态里移除。
 * - 最后一个触点抬起用 [PointerEventKind.UP] 结束整条流。
 */
class PointerStream {

    class Finger(val pointerId: Int, var x: Int, var y: Int)

    private val fingers = LinkedHashMap<String, Finger>()
    private var nextPointerId = 0

    val isEmpty: Boolean get() = fingers.isEmpty()

    fun size(): Int = fingers.size

    fun names(): List<String> = fingers.keys.toList()

    /** 按下或移动。坐标为负或名称为空时返回 null，不产生事件。 */
    fun down(name: String, x: Int, y: Int): PointerFrame? {
        if (name.isEmpty() || x < 0 || y < 0) return null
        val existing = fingers[name]
        if (existing != null) {
            existing.x = x
            existing.y = y
            return frame(PointerEventKind.MOVE, 0)
        }
        val first = fingers.isEmpty()
        fingers[name] = Finger(nextPointerId++, x, y)
        return frame(if (first) PointerEventKind.DOWN else PointerEventKind.POINTER_DOWN, fingers.size - 1)
    }

    /** 移动已按下的触点。触点不存在或坐标为负时返回 null。 */
    fun move(name: String, x: Int, y: Int): PointerFrame? {
        if (x < 0 || y < 0) return null
        val finger = fingers[name] ?: return null
        finger.x = x
        finger.y = y
        return frame(PointerEventKind.MOVE, 0)
    }

    /** 抬起触点。触点不存在时返回 null。 */
    fun up(name: String): PointerFrame? {
        val index = fingers.keys.indexOf(name)
        if (index < 0) return null
        val last = fingers.size == 1
        // 事件必须包含被抬起的触点，所以先取快照再移除。
        val snapshot = frame(if (last) PointerEventKind.UP else PointerEventKind.POINTER_UP, index)
        fingers.remove(name)
        return snapshot
    }

    /** 按后进先出抬起全部触点；没有触点时返回空列表。 */
    fun releaseAll(): List<PointerFrame> {
        val frames = ArrayList<PointerFrame>(fingers.size)
        while (fingers.isNotEmpty()) {
            val name = fingers.keys.last()
            up(name)?.let(frames::add)
        }
        return frames
    }

    /** 只清空状态，不产生事件。 */
    fun clear() {
        fingers.clear()
    }

    /** 丢弃单个触点，不产生事件。触点不存在时返回 false。 */
    fun forget(name: String): Boolean = fingers.remove(name) != null

    private fun frame(kind: PointerEventKind, actionIndex: Int): PointerFrame {
        val list = fingers.values.toList()
        return PointerFrame(
            kind = kind,
            actionIndex = actionIndex,
            pointerIds = IntArray(list.size) { list[it].pointerId },
            xs = FloatArray(list.size) { list[it].x.toFloat() },
            ys = FloatArray(list.size) { list[it].y.toFloat() },
        )
    }
}

enum class PointerEventKind { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP }

/** 一次注入的完整描述：动作、动作下标和当前全部触点。 */
class PointerFrame(
    val kind: PointerEventKind,
    val actionIndex: Int,
    val pointerIds: IntArray,
    val xs: FloatArray,
    val ys: FloatArray,
) {
    val pointerCount: Int get() = pointerIds.size

    /** 整条触点流的起点，需要重新记录 downTime。 */
    val startsStream: Boolean get() = kind == PointerEventKind.DOWN

    /** 整条触点流的终点，需要清空 downTime。 */
    val endsStream: Boolean get() = kind == PointerEventKind.UP

    override fun toString(): String =
        "PointerFrame($kind, index=$actionIndex, ids=${pointerIds.joinToString()}, " +
            "x=${xs.joinToString()}, y=${ys.joinToString()})"
}

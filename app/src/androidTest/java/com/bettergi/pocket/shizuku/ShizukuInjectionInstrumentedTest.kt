package com.bettergi.pocket.shizuku

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bettergi.pocket.pathing.input.ShizukuTouchClient
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 真机注入回归：需要 Shizuku 正在运行并已授权本应用。
 * 用开发者选项「显示点按操作反馈」肉眼确认落点，断言只保证注入被系统接受、抬手确实完成。
 */
@RunWith(AndroidJUnit4::class)
class ShizukuInjectionInstrumentedTest {

    private val client = ShizukuTouchClient()

    @Before
    fun connect() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ShizukuInputBackend.attach(context)
        ShizukuInputBackend.bind(context)
        val deadline = SystemClock.uptimeMillis() + CONNECT_TIMEOUT_MS
        while (!ShizukuInputBackend.isReady() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50L)
        }
        assertTrue("请先启动 Shizuku 并给本应用授权", ShizukuInputBackend.isReady())
    }

    @Test
    fun 摇杆视角点按可以同时存在() {
        assertTrue(client.padHold(200, 500))
        assertTrue(client.dragBegin(600, 500))
        repeat(20) { index ->
            assertTrue(client.tap(900, 500, 25L))
            assertTrue(client.dragStep(600 + index % 2 * 4, 500, 30L))
        }
        assertTrue(client.dragEnd())
        assertTrue(client.padRelease())
        assertTrue("测试结束必须实际抬手", client.releaseAllAndWait(3000L))
    }

    @Test
    fun 双指缩放后不残留触点() {
        assertTrue(client.pinch(1200, 800, 400, 800, 400L))
        assertTrue("缩放结束必须实际抬手", client.releaseAllAndWait(3000L))
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5000L
    }
}

package com.taotao.hotfix

import com.taotao.music.hotfix.PatchDispatcher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DispatcherSnapshotTest {
    @Test
    fun `revoking a dispatcher during support check does not interrupt the current invocation`() {
        checkConcurrentChange(null, expectedNext = 8)
    }

    @Test
    fun `replacing a dispatcher during support check uses one version for the entire invocation`() {
        val replacement = object : PatchDispatcher {
            override fun isSupport(methodKey: String) = true
            override fun dispatch(methodKey: String, receiver: Any?, args: Array<Any?>): Any = 72
        }
        checkConcurrentChange(replacement, expectedNext = 72)
    }

    private fun checkConcurrentChange(replacement: PatchDispatcher?, expectedNext: Int) {
        val target = instrumentedTarget()
        val receiver = target.getConstructor().newInstance()
        val method = target.getMethod("plus", Int::class.javaPrimitiveType)
        val field = target.getDeclaredField("\$\$patchDispatcher")
        assertEquals(8, method.invoke(receiver, 5))

        val checkingSupport = CountDownLatch(1)
        val continueDispatch = CountDownLatch(1)
        val original = object : PatchDispatcher {
            override fun isSupport(methodKey: String): Boolean {
                assertEquals("review/custom/DispatchTarget#plus(I)I", methodKey)
                checkingSupport.countDown()
                check(continueDispatch.await(5, TimeUnit.SECONDS)) { "并发测试等待超时" }
                return true
            }

            override fun dispatch(methodKey: String, receiver: Any?, args: Array<Any?>): Any {
                assertEquals(5, args.single())
                return 41
            }
        }
        field.set(null, original)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val invocation = executor.submit<Any> { method.invoke(receiver, 5) }
            assertTrue(checkingSupport.await(5, TimeUnit.SECONDS))
            // 当前调用已读过旧字段，加载器线程此刻替换/清除目标类的分发器。
            field.set(null, replacement)
            continueDispatch.countDown()
            assertEquals(41, invocation.get(5, TimeUnit.SECONDS))
            assertEquals(expectedNext, method.invoke(receiver, 5))
        } finally {
            continueDispatch.countDown()
            executor.shutdownNow()
        }
    }

    private fun instrumentedTarget(): Class<*> {
        val writer = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        val visitor = HotfixClassVisitor(writer, "review.custom.DispatchTarget")
        visitor.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "review/custom/DispatchTarget", null, "java/lang/Object", null)
        visitor.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        visitor.visitMethod(Opcodes.ACC_PUBLIC, "plus", "(I)I", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ILOAD, 1)
            visitInsn(Opcodes.ICONST_3)
            visitInsn(Opcodes.IADD)
            visitInsn(Opcodes.IRETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        visitor.visitEnd()
        val bytes = writer.toByteArray()
        return object : ClassLoader(PatchDispatcher::class.java.classLoader) {
            fun define(): Class<*> = defineClass(null, bytes, 0, bytes.size)
        }.define()
    }
}

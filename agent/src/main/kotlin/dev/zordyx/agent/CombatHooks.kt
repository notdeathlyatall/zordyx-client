package dev.zordyx.agent

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.lang.instrument.ClassFileTransformer
import java.lang.instrument.Instrumentation
import java.security.ProtectionDomain
import java.util.function.Function

/**
 * Bytecode hooks for combat modules. Uses only `java.base` types on the
 * instrumented side (a `Function` stored in a system property, or a
 * `Runnable`), so Fabric's KnotClassLoader does not need to see agent classes.
 *
 * - Attack hook: head of `MinecraftClient.doAttack()` (`net/minecraft/class_310`,
 *   `method_1536 ()Z`). The handler returns `true` when Silent Aim already
 *   performed the attack, which makes the method return `true` early.
 * - Input hook: before every `RETURN` of `Input.tick()`
 *   (`net/minecraft/class_744`, `method_3129 ()V`), used to slow movement
 *   after the input vector was computed for this tick.
 */
object CombatHooks {
    private const val ATTACK_PROP = "zordyx.attackHook"
    private const val ATTACK_INSTALLED = "zordyx.attackHookInstalled"
    private const val INPUT_PROP = "zordyx.inputHook"
    private const val INPUT_INSTALLED = "zordyx.inputHookInstalled"

    private const val MC_CLASS = "net/minecraft/class_310"
    private const val MC_ATTACK_METHOD = "method_1536"
    private const val MC_ATTACK_DESC = "()Z"
    private const val INPUT_INTERNAL = "net/minecraft/class_744"
    private const val INPUT_TICK_METHOD = "method_3129"
    private const val INPUT_TICK_DESC = "()V"

    /** Installs the `MinecraftClient.doAttack()` hook. Returns true on success. */
    fun installAttack(instrumentation: Instrumentation, loader: ClassLoader, handler: Function<Any?, Any?>): Boolean {
        System.getProperties()[ATTACK_PROP] = handler
        val target = findLoaded(instrumentation, MC_CLASS) ?: run {
            ZordyxAgent.log("Silent Aim hook skipped: MinecraftClient class is not loaded")
            return false
        }
        if (System.getProperty(ATTACK_INSTALLED) == "true") {
            ZordyxAgent.log("Silent Aim hook rebound to MinecraftClient.doAttack")
            return true
        }
        val ok = retransform(instrumentation, target, MC_CLASS, MC_ATTACK_METHOD, MC_ATTACK_DESC, loader) { buffer ->
            injectAttackHook(buffer, MC_ATTACK_METHOD, MC_ATTACK_DESC, ATTACK_PROP, loader)
        }
        if (ok) {
            System.setProperty(ATTACK_INSTALLED, "true")
            ZordyxAgent.log("Hooked MinecraftClient.doAttack for Silent Aim")
        }
        return ok
    }

    /** Installs the `Input.tick()` return hook. Returns true on success. */
    fun installInput(instrumentation: Instrumentation, loader: ClassLoader, handler: Runnable): Boolean {
        System.getProperties()[INPUT_PROP] = handler
        val target = findLoaded(instrumentation, INPUT_INTERNAL) ?: run {
            ZordyxAgent.log("Silent Aim movement hook skipped: Input class is not loaded")
            return false
        }
        if (System.getProperty(INPUT_INSTALLED) == "true") {
            ZordyxAgent.log("Silent Aim movement hook rebound to Input.tick")
            return true
        }
        val ok = retransform(instrumentation, target, INPUT_INTERNAL, INPUT_TICK_METHOD, INPUT_TICK_DESC, loader) { buffer ->
            injectInputHook(buffer, INPUT_TICK_METHOD, INPUT_TICK_DESC, INPUT_PROP, loader)
        }
        if (ok) {
            System.setProperty(INPUT_INSTALLED, "true")
            ZordyxAgent.log("Hooked Input.tick for Silent Aim movement")
        }
        return ok
    }

    fun clearCallbacks() {
        System.getProperties().remove(ATTACK_PROP)
        System.getProperties().remove(INPUT_PROP)
    }

    private fun findLoaded(instrumentation: Instrumentation, internalName: String): Class<*>? {
        val binaryName = internalName.replace('/', '.')
        for (loaded in instrumentation.allLoadedClasses) {
            if (loaded.name == binaryName) return loaded
        }
        return null
    }

    private fun retransform(
        instrumentation: Instrumentation,
        target: Class<*>,
        internalName: String,
        methodName: String,
        descriptor: String,
        loader: ClassLoader,
        transform: (ByteArray) -> ByteArray
    ): Boolean {
        val transformer = object : ClassFileTransformer {
            override fun transform(
                classLoader: ClassLoader?,
                className: String?,
                classBeingRedefined: Class<*>?,
                protectionDomain: ProtectionDomain?,
                classfileBuffer: ByteArray
            ): ByteArray? {
                if (className != internalName) return null
                return try {
                    transform(classfileBuffer)
                } catch (error: Throwable) {
                    ZordyxAgent.log("Combat hook transform failed for $internalName.$methodName: ${error.message}")
                    null
                }
            }
        }
        return try {
            instrumentation.addTransformer(transformer, true)
            try {
                instrumentation.retransformClasses(target)
            } finally {
                instrumentation.removeTransformer(transformer)
            }
            true
        } catch (error: Throwable) {
            ZordyxAgent.log("Combat hook install failed for $internalName.$methodName: ${error.message}")
            false
        }
    }

    /**
     * Testable transform: inserts the attack handler call at the head of the
     * matching boolean method. Returns the original bytes when the method is
     * not found.
     */
    fun injectAttackHook(
        classfileBuffer: ByteArray,
        methodName: String,
        descriptor: String,
        propertyName: String,
        loader: ClassLoader? = null
    ): ByteArray {
        val reader = ClassReader(classfileBuffer)
        val writer = LoaderClassWriter(reader, ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS, loader)
        var patched = false
        val visitor = object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(
                access: Int,
                name: String,
                desc: String,
                signature: String?,
                exceptions: Array<out String>?
            ): MethodVisitor {
                val mv = super.visitMethod(access, name, desc, signature, exceptions)
                if (name != methodName || desc != descriptor || (access and Opcodes.ACC_STATIC) != 0) return mv
                patched = true
                return object : MethodVisitor(Opcodes.ASM9, mv) {
                    override fun visitCode() {
                        super.visitCode()
                        val skip = Label()
                        // if (System.getProperties().get(prop) instanceof Function) { Object r = apply(this); if (r instanceof Boolean && (Boolean) r) return true; }
                        emitPropertyLookup(propertyName)
                        super.visitTypeInsn(Opcodes.INSTANCEOF, "java/util/function/Function")
                        super.visitJumpInsn(Opcodes.IFEQ, skip)
                        emitPropertyLookup(propertyName)
                        super.visitTypeInsn(Opcodes.CHECKCAST, "java/util/function/Function")
                        super.visitVarInsn(Opcodes.ALOAD, 0)
                        super.visitMethodInsn(
                            Opcodes.INVOKEINTERFACE,
                            "java/util/function/Function",
                            "apply",
                            "(Ljava/lang/Object;)Ljava/lang/Object;",
                            true
                        )
                        super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Boolean")
                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false)
                        super.visitJumpInsn(Opcodes.IFEQ, skip)
                        super.visitInsn(Opcodes.ICONST_1)
                        super.visitInsn(Opcodes.IRETURN)
                        super.visitLabel(skip)
                    }
                }
            }
        }
        reader.accept(visitor, 0)
        return if (patched) writer.toByteArray() else classfileBuffer
    }

    /**
     * Testable transform: inserts the input handler call before every RETURN
     * of the matching void method.
     */
    fun injectInputHook(
        classfileBuffer: ByteArray,
        methodName: String,
        descriptor: String,
        propertyName: String,
        loader: ClassLoader? = null
    ): ByteArray {
        val reader = ClassReader(classfileBuffer)
        val writer = LoaderClassWriter(reader, ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS, loader)
        var patched = false
        val visitor = object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(
                access: Int,
                name: String,
                desc: String,
                signature: String?,
                exceptions: Array<out String>?
            ): MethodVisitor {
                val mv = super.visitMethod(access, name, desc, signature, exceptions)
                if (name != methodName || desc != descriptor) return mv
                patched = true
                return object : MethodVisitor(Opcodes.ASM9, mv) {
                    override fun visitInsn(opcode: Int) {
                        if (opcode == Opcodes.RETURN) {
                            val skip = Label()
                            // if (System.getProperties().get(prop) instanceof Runnable) ((Runnable) ...).run();
                            emitPropertyLookup(propertyName)
                            super.visitTypeInsn(Opcodes.INSTANCEOF, "java/lang/Runnable")
                            super.visitJumpInsn(Opcodes.IFEQ, skip)
                            emitPropertyLookup(propertyName)
                            super.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Runnable")
                            super.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/lang/Runnable", "run", "()V", true)
                            super.visitLabel(skip)
                        }
                        super.visitInsn(opcode)
                    }
                }
            }
        }
        reader.accept(visitor, 0)
        return if (patched) writer.toByteArray() else classfileBuffer
    }

    private fun MethodVisitor.emitPropertyLookup(propertyName: String) {
        visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/System", "getProperties", "()Ljava/util/Properties;", false)
        visitLdcInsn(propertyName)
        visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/Properties", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", false)
    }

    private class LoaderClassWriter(
        reader: ClassReader,
        flags: Int,
        private val loader: ClassLoader?
    ) : ClassWriter(reader, flags) {
        override fun getCommonSuperClass(type1: String, type2: String): String {
            return try {
                val classLoader = loader ?: javaClass.classLoader
                val c1 = Class.forName(type1.replace('/', '.'), false, classLoader)
                val c2 = Class.forName(type2.replace('/', '.'), false, classLoader)
                when {
                    c1.isAssignableFrom(c2) -> type1
                    c2.isAssignableFrom(c1) -> type2
                    c1.isInterface || c2.isInterface -> "java/lang/Object"
                    else -> {
                        var c = c1
                        while (!c.isAssignableFrom(c2)) c = c.superclass ?: return "java/lang/Object"
                        c.name.replace('.', '/')
                    }
                }
            } catch (_: Throwable) {
                "java/lang/Object"
            }
        }
    }
}

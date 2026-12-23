package com.deskpet.bench

/**
 * sherpa-onnx 的 Android JNI 类只公开了基于 AssetManager 的构造函数，但原生库同时导出了
 * newFromFile(config) 符号。这里通过反射直接调用 newFromFile，使模型文件可以独立存放于
 * 设备存储（不打包进 APK），满足 Benchmark「模型文件独立存储」要求。
 */
object SherpaFile {
    private val unsafeClass: Class<*> = Class.forName("sun.misc.Unsafe")
    private val unsafeObj: Any
    private val allocMethod: java.lang.reflect.Method

    init {
        val f = unsafeClass.getDeclaredField("theUnsafe")
        f.isAccessible = true
        unsafeObj = f.get(null)!!
        allocMethod = unsafeClass.getMethod("allocateInstance", Class::class.java)
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> createFromFile(cls: Class<T>, config: Any): T {
        val inst = allocMethod.invoke(unsafeObj, cls)!!
        val m = cls.getDeclaredMethod("newFromFile", config.javaClass)
        m.isAccessible = true
        val ptr = m.invoke(inst, config) as Long
        if (ptr == 0L) throw IllegalArgumentException("failed to create native ${cls.simpleName} from file")
        val pf = cls.getDeclaredField("ptr")
        pf.isAccessible = true
        pf.setLong(inst, ptr)
        try {
            val cf = cls.getDeclaredField("config")
            cf.isAccessible = true
            cf.set(inst, config)
        } catch (_: Throwable) {
        }
        return inst as T
    }
}

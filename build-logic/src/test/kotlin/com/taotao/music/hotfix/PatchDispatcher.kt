package com.taotao.music.hotfix

/** 插桩字节码的运行时接口；测试工程不需要依赖 Android 模块。 */
interface PatchDispatcher {
    fun isSupport(methodKey: String): Boolean
    fun dispatch(methodKey: String, receiver: Any?, args: Array<Any?>): Any?
}

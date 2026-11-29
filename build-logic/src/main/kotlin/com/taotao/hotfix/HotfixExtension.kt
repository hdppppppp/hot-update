package com.taotao.hotfix

import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property

/** 插桩范围配置，在 `androidApp/build.gradle.kts` 里用 `hotfix { ... }` 调整。 */
interface HotfixExtension {
    /**
     * 要插桩的包前缀，斜杠形式（`com/taotao/music/data/`）。
     * 刻意不含 `ui/`：Compose 可组合函数不能在开头提前 return。
     * 插件自动保留这些包中的全部成员及方法/字段签名引用的类型名。
     * 补丁若访问范围外宿主类的字段/方法，宿主还需 keep 那些成员，防止反射名称被 R8 改写。
     */
    val includedPackages: ListProperty<String>

    /** 关掉插桩用于对比构建产物，排查是不是插桩引起的问题。 */
    val enabled: Property<Boolean>
}

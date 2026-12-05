package com.freedesk.tv

import dalvik.system.DexClassLoader

/** A fixed-profile compatibility restriction, not a sandbox for arbitrary same-UID code. */
internal class RestrictedSourceClassLoader(dex: String, optimized: String, parent: ClassLoader, denied: Set<String>) :
    DexClassLoader(dex, optimized, null, parent) {
    private val deniedNames = denied.toSet()
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (name in deniedNames) throw ClassNotFoundException("This class is excluded by the source execution profile: $name")
        return super.loadClass(name, resolve)
    }
}

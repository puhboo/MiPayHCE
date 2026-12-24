package com.puhboo.mipayhce.xposed.common.tsm.store

import android.content.Context

internal interface OrphanCardReconciler {
    fun attachContext(context: Context?, classLoader: ClassLoader, triggerReconcile: Boolean = false)
    fun scheduleReconcile(force: Boolean = false)
}

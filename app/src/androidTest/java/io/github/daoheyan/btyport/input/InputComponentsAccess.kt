package io.github.daoheyan.btyport.input

/** MainActivity keeps its input components private; device tests reach them through this. */
internal fun inputOf(activity: android.app.Activity): InputComponents =
    activity.javaClass.getDeclaredField("input").apply { isAccessible = true }.get(activity) as InputComponents

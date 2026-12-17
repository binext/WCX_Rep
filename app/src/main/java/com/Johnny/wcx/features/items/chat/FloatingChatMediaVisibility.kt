package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import com.Johnny.wcx.utils.HostInfo
import java.util.WeakHashMap

/** 两条悬浮栏随聊天媒体页的生命周期一起隐藏，聊天布局继续保留原占位。 */
internal object FloatingChatMediaVisibility : Application.ActivityLifecycleCallbacks {
    private val mediaPages = WeakHashMap<Activity, Unit>()
    private val bars = WeakHashMap<View, Boolean>()
    private var installed = false

    @Synchronized
    fun install() {
        if (installed) return
        HostInfo.application.registerActivityLifecycleCallbacks(this)
        installed = true
    }

    fun watch(view: View): Boolean {
        if (!bars.containsKey(view)) bars[view] = false
        update(view, bars.getValue(view))
        return mediaPages.isNotEmpty()
    }

    fun forget(view: View) {
        if (bars.remove(view) == true && view.visibility == View.INVISIBLE) {
            view.visibility = View.VISIBLE
        }
    }

    private fun update(view: View, suppressed: Boolean) {
        if (mediaPages.isNotEmpty()) {
            if (view.visibility == View.VISIBLE) {
                bars[view] = true
                view.visibility = View.INVISIBLE
            }
        } else if (suppressed) {
            bars[view] = false
            if (view.visibility == View.INVISIBLE) view.visibility = View.VISIBLE
        }
    }

    private fun enter(activity: Activity) {
        val name = activity.javaClass.name
        if (!name.startsWith("com.tencent.mm.ui.chatting.gallery.") &&
            name != "com.tencent.mm.ui.media.MediaGalleryContainerUI"
        ) return
        if (mediaPages.put(activity, Unit) == null) refresh()
    }

    private fun leave(activity: Activity) {
        if (mediaPages.remove(activity) != null) refresh()
    }

    private fun refresh() {
        bars.toList().forEach { (view, suppressed) -> update(view, suppressed) }
    }

    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) = enter(activity)
    override fun onActivityStarted(activity: Activity) = enter(activity)
    override fun onActivityStopped(activity: Activity) = leave(activity)
    override fun onActivityDestroyed(activity: Activity) = leave(activity)
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

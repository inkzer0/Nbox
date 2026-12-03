package info.nbox

import android.app.Application
import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes

class NboxApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        AppTerms.resources = resources
    }
}

private object AppTerms {
    @Volatile var resources: Resources? = null
}

internal fun term(@StringRes id: Int, vararg args: Any?): String {
    val resources = requireNotNull(AppTerms.resources)
    return if (args.isEmpty()) resources.getString(id) else resources.getString(id, *args)
}


internal fun storedLabel(@StringRes id: Int, fallback: String, vararg args: Any?): String =
    if (AppTerms.resources != null) term(id, *args) else fallback
